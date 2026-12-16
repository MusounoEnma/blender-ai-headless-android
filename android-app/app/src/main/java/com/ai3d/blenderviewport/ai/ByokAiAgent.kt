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
 * BYOK (Bring Your Own Key) conversational + 3D design agent.
 * Distinguishes normal conversation ("chat" mode) from explicit 3D scene edits ("design" mode)
 * so casual greetings/questions respond naturally without triggering headless Blender.
 */
class ByokAiAgent(private val engine: BlenderEngine) {

    private val historyLock = Any()
    private val history = mutableListOf<Pair<String, String>>() // ("user" | "assistant", text)

    fun clearHistory() {
        synchronized(historyLock) { history.clear() }
    }

    private val systemPrompt = """
        You are a helpful AI 3D Assistant inside a mobile Headless Blender Viewport app.
        The user chats with you in a right-hand panel next to a 3D viewport.

        Respond strictly with a single valid JSON object (no markdown fences) matching:
        {
          "mode": "chat",
          "reply": "friendly natural-language response in the user's language",
          "bpy_script": ""
        }
        or when building/editing the 3D scene:
        {
          "mode": "design",
          "reply": "short clear description in the user's language of what you built or changed",
          "bpy_script": "valid Blender 5.x Python script using bpy/bmesh/mathutils"
        }

        Rules:
        1. CONVERSATION VS DESIGN:
           - If the user is only greeting ("halo", "hai", "hello", "apa kabar"), chatting casually, thanking you, asking a general question, or brainstorming/discussing without requesting immediate 3D modeling or scene changes, you MUST return "mode": "chat" and "bpy_script": "".
           - Only return "mode": "design" with a non-empty "bpy_script" when the user asks to create, modify, color, light, animate, clear, or generate 3D objects in the scene.
        2. DESIGN SCRIPT RULES (when mode == "design"):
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
                error = "API key masih kosong. Tap ikon Kunci untuk memasukkan BYOK API Key."
            )
        }

        val cachedSummary = engine.readCachedSceneSummary()
        val userPayload = """
            Current 3D scene summary (for context only if designing):
            ${cachedSummary.take(2500)}

            User message:
            $prompt
        """.trimIndent()

        val recentTurns = synchronized(historyLock) { history.toList() }

        val rawModelText = try {
            when (config.provider) {
                AiProvider.GEMINI -> callGemini(config, recentTurns, userPayload)
                AiProvider.ANTHROPIC -> callAnthropic(config, recentTurns, userPayload)
                AiProvider.OPENAI, AiProvider.OPENAI_COMPATIBLE ->
                    callOpenAiCompatible(config, recentTurns, userPayload)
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
        val mode = parsed?.optString("mode", "")?.lowercase()?.trim() ?: ""
        val reply = parsed?.optString("reply", "")?.takeIf { it.isNotBlank() }
            ?: parsed?.optString("summary", "")?.takeIf { it.isNotBlank() }
            ?: rawModelText.trim().take(1000)
        val script = parsed?.optString("bpy_script", "")?.trim() ?: ""

        val isChatOnly = mode == "chat" || script.isBlank() || script == "# no-op"
        if (isChatOnly) {
            if (reply.isBlank()) {
                return@withContext AgentStepLog(
                    assistantMessage = "",
                    executedScript = null,
                    glbUpdated = false,
                    error = "Model mengembalikan respons kosong."
                )
            }
            recordTurn(prompt, reply)
            return@withContext AgentStepLog(
                assistantMessage = reply,
                executedScript = null,
                glbUpdated = false,
                error = null
            )
        }

        val exec = engine.executeBpyScript(script, exportGlb = true)
        if (exec.success) {
            recordTurn(prompt, "$reply\n[Executed 3D scene update]")
        }
        AgentStepLog(
            assistantMessage = reply.ifBlank { "Scene 3D berhasil diperbarui." },
            executedScript = script,
            glbUpdated = exec.glbUpdated,
            error = if (exec.success) null else exec.stderr.ifBlank { "Blender exited with error" }
        )
    }

    private fun recordTurn(userMsg: String, assistantMsg: String) {
        synchronized(historyLock) {
            history.add("user" to userMsg)
            history.add("assistant" to assistantMsg)
            while (history.size > 16) {
                history.removeAt(0)
            }
        }
    }

    private fun callGemini(
        config: ByokConfig,
        turns: List<Pair<String, String>>,
        currentUserText: String
    ): String {
        val base = config.baseUrl.trimEnd('/')
        val url = "$base/models/${config.model}:generateContent?key=${config.apiKey.trim()}"
        val contents = JSONArray()
        for ((role, text) in turns) {
            val geminiRole = if (role == "assistant") "model" else "user"
            contents.put(
                JSONObject()
                    .put("role", geminiRole)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", currentUserText)))
        )

        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", contents)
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

    private fun callOpenAiCompatible(
        config: ByokConfig,
        turns: List<Pair<String, String>>,
        currentUserText: String
    ): String {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
        for ((role, text) in turns) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        messages.put(JSONObject().put("role", "user").put("content", currentUserText))

        val body = JSONObject().apply {
            put("model", config.model)
            put("messages", messages)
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

    private fun callAnthropic(
        config: ByokConfig,
        turns: List<Pair<String, String>>,
        currentUserText: String
    ): String {
        val url = "${config.baseUrl.trimEnd('/')}/messages"
        val messages = JSONArray()
        for ((role, text) in turns) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        messages.put(JSONObject().put("role", "user").put("content", currentUserText))

        val body = JSONObject().apply {
            put("model", config.model)
            put("max_tokens", 4096)
            put("system", systemPrompt)
            put("messages", messages)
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
