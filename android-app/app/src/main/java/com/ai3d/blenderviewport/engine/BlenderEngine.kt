package com.ai3d.blenderviewport.engine

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.ai3d.blenderviewport.model.BlenderExecResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Executes headless Blender (`libblender_cli.so` packaged in jniLibs) OR delegates
 * to a configured remote headless Blender MCP bridge (LAN / Cloudflare Tunnel)
 * if the on-device NDK binary has not been bundled yet.
 */
class BlenderEngine(private val context: Context) {

    private val mutex = Mutex()

    val workspaceDir: File = File(context.filesDir, "blender_workspace").apply { mkdirs() }
    val runtimeDir: File = File(context.filesDir, "blender_runtime").apply { mkdirs() }
    val blendFile: File = File(workspaceDir, "scene.blend")
    val glbFile: File = File(workspaceDir, "viewport.glb")
    val renderFile: File = File(workspaceDir, "preview.png")
    val viewportPngFile: File = File(workspaceDir, "viewport_screenshot.png")

    @Volatile
    var remoteBridgeUrl: String = ""

    @Volatile
    var remoteBridgeToken: String = ""

    @Volatile
    var viewportCapturer: (suspend (angle: String) -> ByteArray?)? = null

    suspend fun captureViewportScreenshot(angle: String = "three_quarter"): ByteArray? =
        withContext(Dispatchers.IO) {
            val bytes = viewportCapturer?.invoke(angle)
            if (bytes != null && bytes.isNotEmpty()) {
                runCatching { viewportPngFile.writeBytes(bytes) }
                bytes
            } else null
        }

    private val nativeBinary: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libblender_cli.so")

    fun hasLocalNativeBinary(): Boolean = nativeBinary.exists() && nativeBinary.canExecute()

    fun readCachedSceneSummary(): String {
        val summaryFile = File(workspaceDir, "scene_summary.json")
        return if (summaryFile.exists()) summaryFile.readText()
        else """{"object_count":0,"objects":[]}"""
    }

    @Volatile
    private var cachedSkillMd: String? = null

    fun readSkillMarkdown(): String {
        cachedSkillMd?.let { return it }
        val loaded = runCatching {
            context.assets.open("mcp/SKILL.md").bufferedReader().use { it.readText() }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: """
            # Headless Blender 5.3 AI Viewport — Skill Manual
            - Environment: Headless Blender 5.3 (-b) exporting viewport.glb to a Three.js WebGL viewport.
            - Tools: get_blender_skill, get_scene_info, execute_bpy_script(script, export_glb=true), reset_scene, render_preview.
            - Rules: Never call UI/window operators. Use Principled BSDF (Base Color, Metallic, Roughness, Emission Color, Emission Strength). Center geometry near origin with lighting.
            """.trimIndent()
        cachedSkillMd = loaded
        return loaded
    }

    fun readSkillTopic(topicOrUri: String): String? {
        val assetPath = when (topicOrUri.trim().lowercase()) {
            "", "main", "skill.md", "blender://skill/skill.md" -> return readSkillMarkdown()
            "blender-5x-api", "5x-api", "blender://skill/blender-5x-api" -> "mcp/blender-5x-api.md"
            "modeling-recipes", "modeling", "blender://skill/modeling-recipes" -> "mcp/modeling-recipes.md"
            "materials-pbr", "materials", "pbr", "blender://skill/materials-pbr" -> "mcp/materials-pbr.md"
            else -> return null
        }
        return runCatching {
            context.assets.open(assetPath).bufferedReader().use { it.readText() }
        }.getOrNull()
    }

    fun ensureRuntimeExtracted() {
        runCatching {
            val helperOut = File(workspaceDir, "ai_helpers.py")
            context.assets.open("mcp/ai_helpers.py").use { inp ->
                helperOut.outputStream().use { out -> inp.copyTo(out) }
            }
        }
        val versionMarker = File(runtimeDir, "5.3/python/lib/python3.13/encodings")
        val marker = File(runtimeDir, ".extracted_ok")
        if (!marker.exists() || !versionMarker.isDirectory) {
            val assetList = context.assets.list("")?.toSet() ?: emptySet()
            if ("blender_runtime.zip" !in assetList) return

            context.assets.open("blender_runtime.zip").use { raw ->
                ZipInputStream(raw).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val out = File(runtimeDir, entry.name)
                        if (!out.canonicalPath.startsWith(runtimeDir.canonicalPath)) {
                            throw SecurityException("Invalid zip entry: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { zis.copyTo(it) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            marker.writeText("ok")
        }

        val pyBinDir = resolveRuntimeVersionDir()?.let { File(it, "python/bin") }
        pyBinDir?.listFiles()?.forEach { f ->
            if (f.isFile) f.setExecutable(true)
        }
    }

    private fun resolveRuntimeVersionDir(): File? {
        val v53 = File(runtimeDir, "5.3")
        if (File(v53, "python").isDirectory) return v53
        return runtimeDir.listFiles()?.firstOrNull {
            it.isDirectory && File(it, "python").isDirectory
        }
    }

    suspend fun executeBpyScript(script: String, exportGlb: Boolean = true): BlenderExecResult =
        mutex.withLock {
            if (!hasLocalNativeBinary() && remoteBridgeUrl.isNotBlank()) {
                return@withLock callRemoteBridgeTool(
                    "execute_bpy_script",
                    JSONObject().apply {
                        put("script", script)
                        put("export_glb", exportGlb)
                    }
                )
            }
            if (!hasLocalNativeBinary()) {
                return@withLock BlenderExecResult(
                    success = false,
                    stdout = "",
                    stderr = "Local libblender_cli.so not bundled yet. Cross-compile with blender-patch/build_headless_android.sh or configure Remote Bridge URL in Settings."
                )
            }
            runLocalHeadless(wrapScript(script, exportGlb = exportGlb, renderPreview = false))
        }

    suspend fun getSceneInfo(): BlenderExecResult = mutex.withLock {
        if (!hasLocalNativeBinary() && remoteBridgeUrl.isNotBlank()) {
            return@withLock callRemoteBridgeTool("get_scene_info", JSONObject())
        }
        if (!hasLocalNativeBinary()) {
            return@withLock BlenderExecResult(false, "", "No local binary or remote bridge configured.")
        }
        runLocalHeadless(wrapScript("# inspect only", exportGlb = false, renderPreview = false))
    }

    suspend fun renderPreview(samples: Int = 16): BlenderExecResult = mutex.withLock {
        if (!hasLocalNativeBinary() && remoteBridgeUrl.isNotBlank()) {
            return@withLock callRemoteBridgeTool(
                "render_preview",
                JSONObject().put("samples", samples)
            )
        }
        if (!hasLocalNativeBinary()) {
            return@withLock BlenderExecResult(false, "", "No local binary or remote bridge configured.")
        }
        runLocalHeadless(
            wrapScript(
                "bpy.context.scene.cycles.samples = $samples",
                exportGlb = false,
                renderPreview = true
            )
        )
    }

    suspend fun resetScene(): BlenderExecResult = mutex.withLock {
        if (!hasLocalNativeBinary() && remoteBridgeUrl.isNotBlank()) {
            return@withLock callRemoteBridgeTool("reset_scene", JSONObject())
        }
        blendFile.delete()
        if (!hasLocalNativeBinary()) {
            return@withLock BlenderExecResult(false, "", "No local binary or remote bridge configured.")
        }
        runLocalHeadless(
            wrapScript(
                """
                bpy.ops.wm.read_factory_settings(use_empty=True)
                bpy.ops.object.light_add(type='SUN', location=(4, 4, 8))
                bpy.ops.object.camera_add(location=(5, -5, 3.5))
                cam = bpy.context.active_object
                bpy.context.scene.camera = cam
                """.trimIndent(),
                exportGlb = true,
                renderPreview = false
            )
        )
    }

    private suspend fun runLocalHeadless(wrappedPy: String): BlenderExecResult =
        withContext(Dispatchers.IO) {
            ensureRuntimeExtracted()
            val scriptFile = File(workspaceDir, "run_step.py")
            val summaryFile = File(workspaceDir, "scene_summary.json")
            scriptFile.writeText(wrappedPy)

            val args = mutableListOf(nativeBinary.absolutePath, "-b")
            if (blendFile.exists()) {
                args.add(blendFile.absolutePath)
            }
            args.addAll(listOf("--python-exit-code", "1", "--python", scriptFile.absolutePath))

            val userCfg = File(workspaceDir, "config").apply { mkdirs() }
            val versionDir = resolveRuntimeVersionDir() ?: runtimeDir
            val pb = ProcessBuilder(args).apply {
                directory(workspaceDir)
                environment()["HOME"] = workspaceDir.absolutePath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                environment()["BLENDER_USER_CONFIG"] = userCfg.absolutePath
                if (versionDir.exists()) {
                    environment()["BLENDER_SYSTEM_RESOURCES"] = versionDir.absolutePath
                }
            }

            try {
                val proc = pb.start()
                val stdout = proc.inputStream.bufferedReader().readText()
                val stderr = proc.errorStream.bufferedReader().readText()
                val exitCode = proc.waitFor()

                val summary = if (summaryFile.exists()) summaryFile.readText() else "{}"
                val combinedErr = listOf(stderr.trim(), stdout.trim())
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
                BlenderExecResult(
                    success = exitCode == 0,
                    stdout = stdout,
                    stderr = if (exitCode == 0) stderr else combinedErr.ifBlank { "Blender exited with code $exitCode" },
                    sceneSummaryJson = summary,
                    glbUpdated = glbFile.exists(),
                    renderPath = if (renderFile.exists()) renderFile.absolutePath else null
                )
            } catch (e: Exception) {
                BlenderExecResult(
                    success = false,
                    stdout = "",
                    stderr = "Exec error (${nativeBinary.absolutePath}): ${e.message ?: e.javaClass.simpleName}"
                )
            }
        }

    suspend fun exportOutputsToDownloads(): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = listOf(
                glbFile to "model/gltf-binary",
                renderFile to "image/png",
                viewportPngFile to "image/png",
                blendFile to "application/octet-stream"
            ).filter { (file, _) -> file.exists() && file.length() > 0L }

            if (candidates.isEmpty()) {
                error("Belum ada scene/render yang dihasilkan untuk diekspor.")
            }

            val savedNames = mutableListOf<String>()
            val stamp = System.currentTimeMillis() / 1000L

            for ((file, mime) in candidates) {
                val ext = file.extension
                val base = file.nameWithoutExtension
                val outName = "blender_${base}_$stamp.$ext"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, outName)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BlenderAI")
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("Gagal membuat entry Downloads untuk $outName")
                    resolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { inp -> inp.copyTo(out) }
                    } ?: error("Gagal menulis ke Downloads untuk $outName")
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "BlenderAI"
                    ).apply { mkdirs() }
                    file.copyTo(File(dir, outName), overwrite = true)
                }
                savedNames += "Downloads/BlenderAI/$outName"
            }
            savedNames
        }
    }

    private fun wrapScript(userScript: String, exportGlb: Boolean, renderPreview: Boolean): String {
        val escapedBlend = blendFile.absolutePath.replace("\\", "\\\\")
        val escapedGlb = glbFile.absolutePath.replace("\\", "\\\\")
        val escapedRender = renderFile.absolutePath.replace("\\", "\\\\")
        val escapedSummary = File(workspaceDir, "scene_summary.json").absolutePath.replace("\\", "\\\\")
        val escapedWs = workspaceDir.absolutePath.replace("\\", "\\\\")

        val header = """
            import bpy, json, sys
            if "$escapedWs" not in sys.path:
                sys.path.insert(0, "$escapedWs")

            # --- AI / User Script ---
        """.trimIndent()

        val body = userScript.replace("\r\n", "\n").trim()

        val footer = """
            # ------------------------

            bpy.ops.wm.save_as_mainfile(filepath="$escapedBlend")

            if ${if (exportGlb) "True" else "False"}:
                bpy.ops.export_scene.gltf(
                    filepath="$escapedGlb",
                    export_format='GLB',
                    export_apply=True,
                    export_lights=True
                )

            if ${if (renderPreview) "True" else "False"}:
                scene = bpy.context.scene
                try:
                    scene.render.engine = 'CYCLES'
                    scene.cycles.device = 'CPU'
                    scene.cycles.use_denoising = False
                except Exception:
                    scene.render.engine = 'BLENDER_WORKBENCH'
                scene.render.use_compositing = False
                scene.render.filepath = "$escapedRender"
                scene.render.resolution_x = 768
                scene.render.resolution_y = 512
                bpy.ops.render.render(write_still=True)

            qa_info = {}
            try:
                import ai_helpers as _ai_qa
                qa_info = _ai_qa.qa_report()
            except Exception:
                pass

            summary = {
                "objects": [
                    {
                        "name": o.name,
                        "type": o.type,
                        "location": [round(v, 3) for v in o.location],
                        "dimensions": [round(v, 3) for v in o.dimensions],
                    }
                    for o in bpy.context.scene.objects
                ],
                "object_count": len(bpy.context.scene.objects),
                "total_triangles": qa_info.get("total_triangles", 0),
                "qa_warnings": qa_info.get("warnings", []),
            }
            with open("$escapedSummary", "w") as f:
                json.dump(summary, f)
        """.trimIndent()

        return "$header\n$body\n$footer\n"
    }

    private suspend fun callRemoteBridgeTool(toolName: String, args: JSONObject): BlenderExecResult =
        withContext(Dispatchers.IO) {
            val base = remoteBridgeUrl.trimEnd('/')
            val rpc = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", System.currentTimeMillis())
                put("method", "tools/call")
                put("params", JSONObject().apply {
                    put("name", toolName)
                    put("arguments", args)
                })
            }
            val conn = (URL("$base/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 120000
                setRequestProperty("Content-Type", "application/json")
                if (remoteBridgeToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $remoteBridgeToken")
                }
            }
            conn.outputStream.use { it.write(rpc.toString().toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                return@withContext BlenderExecResult(false, "", "Remote MCP HTTP $code: $body")
            }

            // Sync viewport.glb or preview.png from remote bridge so WebView can display it locally
            var glbOk = false
            if (toolName == "execute_bpy_script" || toolName == "reset_scene") {
                glbOk = downloadRemoteAsset("$base/scene.glb", glbFile)
            }
            if (toolName == "render_preview") {
                downloadRemoteAsset("$base/preview.png", renderFile)
            }

            BlenderExecResult(
                success = true,
                stdout = body,
                stderr = "",
                sceneSummaryJson = body,
                glbUpdated = glbOk,
                renderPath = if (toolName == "render_preview" && renderFile.exists()) renderFile.absolutePath else null
            )
        }

    private fun downloadRemoteAsset(urlStr: String, target: File): Boolean {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
            }
            if (conn.responseCode == 200) {
                conn.inputStream.use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }
}
