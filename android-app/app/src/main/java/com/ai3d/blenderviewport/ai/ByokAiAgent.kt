package com.ai3d.blenderviewport.ai

import android.util.Base64
import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.model.AiProvider
import com.ai3d.blenderviewport.model.ByokConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * BYOK (Bring Your Own Key) conversational + 3D design agent with optional
 * multimodal Visual Self-Check using live WebGL viewport screenshots.
 */
class ByokAiAgent(private val engine: BlenderEngine) {

    private val historyLock = Any()
    private val history = mutableListOf<Pair<String, String>>()

    fun clearHistory() {
        synchronized(historyLock) { history.clear() }
    }

    private fun buildSystemPrompt(): String = """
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
        2. FOLLOW THIS OFFICIAL SKILL MANUAL FOR ALL BLENDER OPERATIONS:
        ${engine.readSkillMarkdown()}
    """.trimIndent()

    suspend fun runPrompt(
        prompt: String,
        config: ByokConfig,
        visualCheckEnabled: Boolean = false,
        onGlbReadyForScreenshot: (() -> Unit)? = null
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
            callProvider(config, buildSystemPrompt(), recentTurns, userPayload, imagePngBytes = null)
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
        var script = parsed?.optString("bpy_script", "")?.trim() ?: ""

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

        var exec = engine.executeBpyScript(script, exportGlb = true)
        if (!exec.success) {
            return@withContext AgentStepLog(
                assistantMessage = reply.ifBlank { "Gagal mengeksekusi Blender." },
                executedScript = script,
                glbUpdated = exec.glbUpdated,
                error = exec.stderr.ifBlank { "Blender exited with error" }
            )
        }

        var finalReply = reply.ifBlank { "Scene 3D berhasil diperbarui." }

        // Optional multimodal Visual Self-Check: let the vision LLM inspect its own WebGL render
        if (visualCheckEnabled && exec.glbUpdated) {
            onGlbReadyForScreenshot?.invoke()
            delay(450L)
            val screenshotBytes = engine.captureViewportScreenshot("three_quarter")
            if (screenshotBytes != null && screenshotBytes.isNotEmpty()) {
                val reviewPrompt = """
                    You just built this 3D scene for user request: "$prompt".
                    Inspect the attached live viewport screenshot carefully for:
                    1. Overlapping/clipping meshes (e.g. hair/caps cutting through face/eyes)
                    2. Missing features, broken proportions, or off-center framing
                    3. Overexposed blown-out brightness

                    Respond strictly in JSON (no markdown fences):
                    - If acceptable: {"mode":"ok","reply":"short visual check note in the user's language"}
                    - If flawed: {"mode":"fix","reply":"short fix explanation","bpy_script":"complete fixed Blender 5.x Python script"}
                """.trimIndent()

                runCatching {
                    val reviewRaw = callProvider(
                        config = config,
                        sysPrompt = buildSystemPrompt(),
                        turns = emptyList(),
                        currentUserText = reviewPrompt,
                        imagePngBytes = screenshotBytes
                    )
                    val revJson = extractJson(reviewRaw)
                    val revMode = revJson?.optString("mode", "")?.lowercase()?.trim() ?: ""
                    val revReply = revJson?.optString("reply", "")?.trim().orEmpty()
                    val fixScript = revJson?.optString("bpy_script", "")?.trim().orEmpty()
                    if (revMode == "fix" && fixScript.isNotBlank()) {
                        val fixExec = engine.executeBpyScript(fixScript, exportGlb = true)
                        if (fixExec.success) {
                            exec = fixExec
                            script = fixScript
                            finalReply = if (revReply.isNotBlank()) "$finalReply\n\nVisual Self-Fix: $revReply" else finalReply
                        }
                    } else if (revReply.isNotBlank()) {
                        finalReply = "$finalReply\n\nVisual Check: $revReply"
                    }
                }
            }
        }

        recordTurn(prompt, "$finalReply\n[Executed 3D scene update]")
        AgentStepLog(
            assistantMessage = finalReply,
            executedScript = script,
            glbUpdated = exec.glbUpdated,
            error = null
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

    private fun callProvider(
        config: ByokConfig,
        sysPrompt: String,
        turns: List<Pair<String, String>>,
        currentUserText: String,
        imagePngBytes: ByteArray?
    ): String = when (config.provider) {
        AiProvider.GEMINI -> callGemini(config, sysPrompt, turns, currentUserText, imagePngBytes)
        AiProvider.ANTHROPIC -> callAnthropic(config, sysPrompt, turns, currentUserText, imagePngBytes)
        AiProvider.OPENAI, AiProvider.OPENAI_COMPATIBLE ->
            callOpenAiCompatible(config, sysPrompt, turns, currentUserText, imagePngBytes)
    }

    private fun callGemini(
        config: ByokConfig,
        sysPrompt: String,
        turns: List<Pair<String, String>>,
        currentUserText: String,
        imagePngBytes: ByteArray?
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
        val userParts = JSONArray().put(JSONObject().put("text", currentUserText))
        if (imagePngBytes != null) {
            val b64 = Base64.encodeToString(imagePngBytes, Base64.NO_WRAP)
            userParts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/png").put("data", b64)
                )
            )
        }
        contents.put(JSONObject().put("role", "user").put("parts", userParts))

        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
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
        sysPrompt: String,
        turns: List<Pair<String, String>>,
        currentUserText: String,
        imagePngBytes: ByteArray?
    ): String {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sysPrompt))
        for ((role, text) in turns) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        if (imagePngBytes != null) {
            val b64 = Base64.encodeToString(imagePngBytes, Base64.NO_WRAP)
            val contentArr = JSONArray()
                .put(JSONObject().put("type", "text").put("text", currentUserText))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/png;base64,$b64"))
                )
            messages.put(JSONObject().put("role", "user").put("content", contentArr))
        } else {
            messages.put(JSONObject().put("role", "user").put("content", currentUserText))
        }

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
        sysPrompt: String,
        turns: List<Pair<String, String>>,
        currentUserText: String,
        imagePngBytes: ByteArray?
    ): String {
        val url = "${config.baseUrl.trimEnd('/')}/messages"
        val messages = JSONArray()
        for ((role, text) in turns) {
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        if (imagePngBytes != null) {
            val b64 = Base64.encodeToString(imagePngBytes, Base64.NO_WRAP)
            val contentArr = JSONArray()
                .put(
                    JSONObject()
                        .put("type", "image")
                        .put(
                            "source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", "image/png")
                                .put("data", b64)
                        )
                )
                .put(JSONObject().put("type", "text").put("text", currentUserText))
            messages.put(JSONObject().put("role", "user").put("content", contentArr))
        } else {
            messages.put(JSONObject().put("role", "user").put("content", currentUserText))
        }

        val body = JSONObject().apply {
            put("model", config.model)
            put("max_tokens", 4096)
            put("system", sysPrompt)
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
