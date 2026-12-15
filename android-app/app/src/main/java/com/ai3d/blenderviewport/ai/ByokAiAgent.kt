package com.ai3d.blenderviewport.ai

import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.model.AiProvider
import com.ai3d.blenderviewport.model.ByokConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AgentStepLog(
    val assistantMessage: String,
    val executedScript: String?,
    val glbUpdated: Boolean,
    val error: String? = null
)

/**
 * BYOK (Bring Your Own Key) LLM agent that translates natural language prompts
 * into headless Blender `bpy` scripts and executes them against [BlenderEngine].
 * Supports Gemini, OpenAI, Anthropic, and custom OpenAI-compatible endpoints.
 */
class ByokAiAgent(private val engine: BlenderEngine) {

    private val systemPrompt = """
        You are an expert Blender 5.x Python (`bpy`, `bmesh`, `mathutils`) 3D scene generator running inside a headless Blender engine.
        The user only sees a 3D viewport — there are no Blender UI buttons.
        Respond strictly with a JSON object (no markdown fences) matching:
        {
          "summary": "short 1-sentence description of what you built or changed",
          "bpy_script": "valid Python script importing bpy/bmesh/mathutils that modifies the current scene"
        }
        Rules:
        - Never call UI/window operators (`bpy.ops.wm.window_*` or `bpy.context.area`).
        - Keep geometry clean, well-lit, and centered near origin so it frames nicely in the viewport.
        - Use Principled BSDF materials (`bsdf.inputs['Base Color']`, `'Metallic'`, `'Roughness'`, `'Emission Color'`, `'Emission Strength'`).
        - If the user asks to start fresh, clear mesh/light objects before creating new ones.
    """.trimIndent()

    suspend fun runPrompt(
        prompt: String,
        config: ByokConfig
    ): AgentStepLog = withContext(Dispatchers.IO) {
        if (config.apiKey.isBlank()) {
            return@withContext AgentStepLog(
                assistantMessage = "",
                executedScript = null,
                glbUpdated = false,
                error = "API key is empty. Open BYOK Settings to enter your key."
            )
        }

        val sceneInfo = engine.getSceneInfo()
        val userPayload = """
            Current scene summary:
            ${sceneInfo.sceneSummaryJson.take(2500)}

            User request:
            $prompt
        """.trimIndent()

        val rawModelText = try {
            when (config.provider) {
                AiProvider.GEMINI -> callGemini(config, userPayload)
                AiProvider.ANTHROPIC -> callAnthropic(config, userPayload)
                AiProvider.OPENAI, AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatible(config, userPayload)
            }
        } catch (e: Exception) {
            return@withContext AgentStepLog(
                assistantMessage = "",
                executedScript = null,
                glbUpdated = false,
                error = "LLM request failed: ${e.message}"
            )
        }

        val parsed = extractJson(rawModelText)
        val summary = parsed?.optString("summary", "Executed Blender update.") ?: "Executed script."
        val script = parsed?.optString("bpy_script", "") ?: ""

        if (script.isBlank()) {
            return@withContext AgentStepLog(
                assistantMessage = rawModelText.take(400),
                executedScript = null,
                glbUpdated = false,
                error = "Model did not return a valid bpy_script JSON field."
            )
        }

        val exec = engine.executeBpyScript(script, exportGlb = true)
        AgentStepLog(
            assistantMessage = summary,
            executedScript = script,
            glbUpdated = exec.glbUpdated,
            error = if (exec.success) null else exec.stderr.ifBlank { "Blender exited with error" }
        )
    }

    private fun callGemini(config: ByokConfig, userText: String): String {
        val base = config.baseUrl.trimEnd('/')
        val url = "$base/models/${config.model}:generateContent?key=${config.apiKey.trim()}"
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText)))))
            put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        }
        val resp = JSONObject(postJson(url, body.toString(), emptyMap()))
        return resp.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }

    private fun callOpenAiCompatible(config: ByokConfig, userText: String): String {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val body = JSONObject().apply {
            put("model", config.model)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", systemPrompt))
                .put(JSONObject().put("role", "user").put("content", userText))
            )
            put("response_format", JSONObject().put("type", "json_object"))
        }
        val resp = JSONObject(
            postJson(url, body.toString(), mapOf("Authorization" to "Bearer ${config.apiKey.trim()}"))
        )
        return resp.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
    }

    private fun callAnthropic(config: ByokConfig, userText: String): String {
        val url = "${config.baseUrl.trimEnd('/')}/messages"
        val body = JSONObject().apply {
            put("model", config.model)
            put("max_tokens", 4096)
            put("system", systemPrompt)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userText)))
        }
        val resp = JSONObject(
            postJson(
                url,
                body.toString(),
                mapOf(
                    "x-api-key" to config.apiKey.trim(),
                    "anthropic-version" to "2023-06-01"
                )
            )
        )
        return resp.getJSONArray("content").getJSONObject(0).getString("text")
    }

    private fun postJson(urlStr: String, payload: String, extraHeaders: Map<String, String>): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20000
            readTimeout = 90000
            setRequestProperty("Content-Type", "application/json")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) {
            throw IllegalStateException("HTTP $code: ${text.take(400)}")
        }
        return text
    }

    private fun extractJson(raw: String): JSONObject? {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) {
                try { JSONObject(trimmed.substring(start, end + 1)) } catch (_: Exception) { null }
            } else null
        }
    }
}
