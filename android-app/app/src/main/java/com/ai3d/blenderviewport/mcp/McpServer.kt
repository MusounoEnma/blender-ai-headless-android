package com.ai3d.blenderviewport.mcp

import android.util.Base64
import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.model.McpExecutionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Lightweight embedded HTTP + MCP (JSON-RPC 2.0) server on 127.0.0.1:<port>.
 * Exposed externally via Cloudflare Tunnel (`cloudflared`) with Bearer auth.
 */
class McpServer(
    private val engine: BlenderEngine,
    private val onViewportUpdated: (McpExecutionEvent) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var activePort: Int = -1

    @Volatile
    var isListening: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var bearerToken: String = "blender-ai-secret"

    fun start(scope: CoroutineScope, port: Int, token: String) {
        bearerToken = token
        val alreadyRunning =
            isListening &&
                activePort == port &&
                acceptJob?.isActive == true &&
                serverSocket?.isClosed == false
        if (alreadyRunning) {
            return
        }

        stop()
        activePort = port
        acceptJob = scope.launch(Dispatchers.IO) {
            var boundSocket: ServerSocket? = null
            var lastBindErr: Exception? = null
            for (attempt in 1..6) {
                try {
                    val ss = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("127.0.0.1", port), 32)
                    }
                    boundSocket = ss
                    break
                } catch (e: Exception) {
                    lastBindErr = e
                    delay(200L)
                }
            }

            val ss = boundSocket
            if (ss == null) {
                isListening = false
                lastError = "MCP bind 127.0.0.1:$port gagal: ${lastBindErr?.message ?: "unknown"}"
                return@launch
            }

            serverSocket = ss
            isListening = true
            lastError = null
            try {
                while (isActive && !ss.isClosed) {
                    try {
                        val client = ss.accept()
                        launch(Dispatchers.IO) { handleClient(client) }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            } finally {
                isListening = false
            }
        }
    }

    fun stop() {
        isListening = false
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        activePort = -1
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val headerBuf = ByteArrayOutputStream()
            var prev4 = 0
            while (true) {
                val b = input.read()
                if (b == -1) return
                headerBuf.write(b)
                prev4 = (prev4 shl 8) or (b and 0xFF)
                if (prev4 == 0x0D0A0D0A) break
                if (headerBuf.size() > 32768) return
            }

            val headerLines = headerBuf.toString("UTF-8").split("\r\n")
            val requestLine = headerLines.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            for (line in headerLines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }

            if (method == "OPTIONS") {
                writeResponse(out, 204, "text/plain", ByteArray(0))
                return
            }

            if (rawPath == "/health" && method == "GET") {
                val json = JSONObject()
                    .put("status", "ok")
                    .put("engine", "blender-headless")
                    .put("local_binary", engine.hasLocalNativeBinary())
                    .toString()
                writeResponse(out, 200, "application/json", json.toByteArray())
                return
            }

            if (rawPath == "/scene.glb" && method == "GET") {
                serveFile(out, engine.glbFile, "model/gltf-binary")
                return
            }

            if (rawPath == "/preview.png" && method == "GET") {
                serveFile(out, engine.renderFile, "image/png")
                return
            }

            if (rawPath == "/viewport.png" && method == "GET") {
                val query = parts[1].substringAfter("?", "")
                val angle = query.split("&")
                    .firstOrNull { it.startsWith("angle=") }
                    ?.substringAfter("angle=")
                    ?.takeIf { it in setOf("front", "three_quarter", "side", "top", "current") }
                    ?: "current"
                val fresh = engine.captureViewportScreenshot(angle)
                if (fresh != null) {
                    writeResponse(out, 200, "image/png", fresh)
                } else {
                    serveFile(out, engine.viewportPngFile, "image/png")
                }
                return
            }

            if (rawPath == "/mcp" && method == "POST") {
                if (bearerToken.isNotBlank()) {
                    val auth = headers["authorization"] ?: ""
                    if (auth != "Bearer $bearerToken") {
                        writeResponse(
                            out,
                            401,
                            "application/json",
                            """{"error":"Unauthorized: valid Bearer token required"}""".toByteArray()
                        )
                        return
                    }
                }
                val respJson = processMcpJsonRpc(String(bodyBytes, Charsets.UTF_8))
                writeResponse(out, 200, "application/json", respJson.toByteArray())
                return
            }

            writeResponse(out, 404, "application/json", """{"error":"Not found"}""".toByteArray())
        }
    }

    private suspend fun processMcpJsonRpc(rawBody: String): String {
        val req = try {
            JSONObject(rawBody)
        } catch (e: Exception) {
            return rpcError(JSONObject.NULL, -32700, "Parse error: ${e.message}")
        }
        val id = req.opt("id") ?: JSONObject.NULL
        val method = req.optString("method", "")
        val params = req.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> {
                val res = JSONObject().apply {
                    put("protocolVersion", "2024-11-05")
                    put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject())
                            .put("resources", JSONObject())
                            .put("prompts", JSONObject())
                    )
                    put("serverInfo", JSONObject().put("name", "blender-android-headless").put("version", "0.1.0"))
                    put(
                        "instructions",
                        "Headless Blender 5.3 AI Viewport MCP Server. Call `get_blender_skill` or read `blender://skill/SKILL.md` first for Blender 5.x bpy rules, Principled BSDF input names, and glTF viewport framing."
                    )
                }
                rpcResult(id, res)
            }
            "notifications/initialized" -> rpcResult(id, JSONObject())
            "tools/list" -> rpcResult(id, JSONObject().put("tools", buildToolDefinitions()))
            "resources/list" -> {
                val arr = JSONArray()
                    .put(
                        JSONObject()
                            .put("uri", "blender://skill/SKILL.md")
                            .put("name", "Headless Blender AI Skill Manual")
                            .put("description", "Operations manual, ai_helpers API, and Blender 5.3 headless scripting rules.")
                            .put("mimeType", "text/markdown")
                    )
                    .put(
                        JSONObject()
                            .put("uri", "blender://skill/blender-5x-api")
                            .put("name", "Blender 5.x API Migration Rules")
                            .put("description", "Removed/deprecated 4.x/5.x bpy APIs distilled from EL4CTEO/blender-skills.")
                            .put("mimeType", "text/markdown")
                    )
                    .put(
                        JSONObject()
                            .put("uri", "blender://skill/modeling-recipes")
                            .put("name", "Sculpt & Procedural Modeling Recipes")
                            .put("description", "Loop-cut, taper, lathe, curve sweep & mirror recipes from capybala-bpy-skill.")
                            .put("mimeType", "text/markdown")
                    )
                    .put(
                        JSONObject()
                            .put("uri", "blender://skill/materials-pbr")
                            .put("name", "PBR Material Presets & Lighting")
                            .put("description", "Physical IOR/roughness constants and Three.js lighting calibration.")
                            .put("mimeType", "text/markdown")
                    )
                rpcResult(id, JSONObject().put("resources", arr))
            }
            "resources/read" -> {
                val uri = params.optString("uri", "")
                val doc = engine.readSkillTopic(uri)
                    ?: return rpcError(id, -32602, "Unknown resource URI: $uri")
                val contentArr = JSONArray().put(
                    JSONObject()
                        .put("uri", uri)
                        .put("mimeType", "text/markdown")
                        .put("text", doc)
                )
                rpcResult(id, JSONObject().put("contents", contentArr))
            }
            "prompts/list" -> {
                val arr = JSONArray().put(
                    JSONObject()
                        .put("name", "headless_blender_skill")
                        .put("description", "Load full Headless Blender 5.3 AI Viewport SKILL.md instructions.")
                        .put("arguments", JSONArray())
                )
                rpcResult(id, JSONObject().put("prompts", arr))
            }
            "prompts/get" -> {
                val promptName = params.optString("name", "")
                if (promptName != "headless_blender_skill") {
                    return rpcError(id, -32602, "Unknown prompt: $promptName")
                }
                val msgs = JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            JSONObject()
                                .put("type", "text")
                                .put("text", engine.readSkillMarkdown())
                        )
                )
                rpcResult(
                    id,
                    JSONObject()
                        .put("description", "Headless Blender 5.3 AI Viewport SKILL.md")
                        .put("messages", msgs)
                )
            }
            "tools/call" -> {
                val name = params.optString("name", "")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                if (name == "get_blender_skill") {
                    val topic = args.optString("topic", "main")
                    val doc = engine.readSkillTopic(topic)
                        ?: return rpcError(id, -32602, "Unknown skill topic: $topic")
                    val contentArr = JSONArray().put(
                        JSONObject().put("type", "text").put("text", doc)
                    )
                    return rpcResult(
                        id,
                        JSONObject()
                            .put("content", contentArr)
                            .put("isError", false)
                    )
                }

                if (name == "capture_viewport_screenshot") {
                    val angle = args.optString("angle", "three_quarter")
                        .takeIf { it in setOf("front", "three_quarter", "side", "top", "current") }
                        ?: "three_quarter"
                    val pngBytes = engine.captureViewportScreenshot(angle)
                    if (pngBytes == null || pngBytes.isEmpty()) {
                        val errArr = JSONArray().put(
                            JSONObject().put(
                                "type",
                                "text"
                            ).put(
                                "text",
                                JSONObject()
                                    .put("success", false)
                                    .put("error", "Viewport WebView not active on foreground screen. Bring the app to foreground and retry.")
                                    .toString()
                            )
                        )
                        return rpcResult(
                            id,
                            JSONObject().put("content", errArr).put("isError", true)
                        )
                    }
                    onViewportUpdated(
                        McpExecutionEvent(
                            toolName = name,
                            summary = "MCP mengambil screenshot viewport ($angle, ${pngBytes.size / 1024} KB)",
                            success = true
                        )
                    )
                    val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
                    val contentArr = JSONArray()
                        .put(
                            JSONObject()
                                .put("type", "image")
                                .put("data", b64)
                                .put("mimeType", "image/png")
                        )
                        .put(
                            JSONObject()
                                .put("type", "text")
                                .put(
                                    "text",
                                    JSONObject()
                                        .put("success", true)
                                        .put("angle", angle)
                                        .put("bytes", pngBytes.size)
                                        .put("url", "/viewport.png")
                                        .toString()
                                )
                        )
                    return rpcResult(
                        id,
                        JSONObject().put("content", contentArr).put("isError", false)
                    )
                }

                var executedScript: String? = null
                val exec = when (name) {
                    "execute_bpy_script" -> {
                        val script = args.optString("script", "")
                        val exportGlb = args.optBoolean("export_glb", true)
                        executedScript = script
                        engine.executeBpyScript(script, exportGlb)
                    }
                    "get_scene_info" -> engine.getSceneInfo()
                    "render_preview" -> engine.renderPreview(args.optInt("samples", 16))
                    "reset_scene" -> engine.resetScene()
                    else -> return rpcError(id, -32601, "Unknown tool: $name")
                }

                onViewportUpdated(
                    McpExecutionEvent(
                        toolName = name,
                        summary = if (exec.success) {
                            when (name) {
                                "execute_bpy_script" -> "MCP mengeksekusi script bpy (${exec.sceneSummaryJson.take(160)})"
                                "render_preview" -> "MCP selesai merender preview PNG"
                                "reset_scene" -> "MCP me-reset scene studio"
                                else -> "MCP tool $name selesai"
                            }
                        } else {
                            "MCP tool $name gagal"
                        },
                        script = executedScript,
                        success = exec.success,
                        stderr = exec.stderr,
                        glbUpdated = exec.success && exec.glbUpdated,
                        renderPath = if (exec.success) exec.renderPath else null
                    )
                )

                val textPayload = JSONObject().apply {
                    put("success", exec.success)
                    put("stdout", exec.stdout.takeLast(3000))
                    put("stderr", exec.stderr.takeLast(3000))
                    put("scene_summary", exec.sceneSummaryJson)
                }.toString()

                val contentArr = JSONArray().put(
                    JSONObject().put("type", "text").put("text", textPayload)
                )
                rpcResult(
                    id,
                    JSONObject()
                        .put("content", contentArr)
                        .put("isError", !exec.success)
                )
            }
            else -> rpcError(id, -32601, "Method not found: $method")
        }
    }

    private fun buildToolDefinitions(): JSONArray = JSONArray().apply {
        put(toolSchema(
            "get_blender_skill",
            "Read SKILL.md manual or specialist Blender 5.3 guides (`main`, `blender-5x-api`, `modeling-recipes`, `materials-pbr`).",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put(
                        "topic",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("main").put("blender-5x-api").put("modeling-recipes").put("materials-pbr"))
                            .put("default", "main")
                    )
                )
        ))
        put(toolSchema(
            "capture_viewport_screenshot",
            "Capture a PNG screenshot of the live Three.js 3D viewport on the phone screen for visual inspection (geometry, proportions, clipping, lighting).",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put(
                        "angle",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("three_quarter").put("front").put("side").put("top").put("current"))
                            .put("default", "three_quarter")
                            .put("description", "Camera angle to frame the 3D scene before capturing.")
                    )
                )
        ))
        put(toolSchema(
            "execute_bpy_script",
            "Execute Python (bpy) code inside headless Blender to build or modify the 3D scene and update the Android viewport.",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("script", JSONObject().put("type", "string").put("description", "Python code using bpy/bmesh/mathutils."))
                    .put("export_glb", JSONObject().put("type", "boolean").put("default", true))
                )
                .put("required", JSONArray().put("script"))
        ))
        put(toolSchema(
            "get_scene_info",
            "Inspect current objects, positions, and dimensions in the Blender scene.",
            JSONObject().put("type", "object").put("properties", JSONObject())
        ))
        put(toolSchema(
            "render_preview",
            "Render a still PNG preview from the active camera using headless Blender.",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("samples", JSONObject().put("type", "integer").put("default", 16))
                )
        ))
        put(toolSchema(
            "reset_scene",
            "Clear the Blender scene back to a default empty studio with sun light and camera.",
            JSONObject().put("type", "object").put("properties", JSONObject())
        ))
    }

    private fun toolSchema(name: String, description: String, inputSchema: JSONObject): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", inputSchema)

    private fun rpcResult(id: Any, result: JSONObject): String =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

    private fun rpcError(id: Any, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    private fun serveFile(out: java.io.OutputStream, file: File, mime: String) {
        if (!file.exists()) {
            writeResponse(out, 404, "application/json", """{"error":"File not generated yet"}""".toByteArray())
            return
        }
        writeResponse(out, 200, mime, file.readBytes())
    }

    private fun writeResponse(out: java.io.OutputStream, status: Int, mime: String, body: ByteArray) {
        val statusText = when (status) {
            200 -> "OK"
            204 -> "No Content"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type, Authorization\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
