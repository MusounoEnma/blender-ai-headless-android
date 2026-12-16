package com.ai3d.blenderviewport.tunnel

import android.content.Context
import com.ai3d.blenderviewport.model.TunnelConfig
import com.ai3d.blenderviewport.model.TunnelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Launches `libcloudflared.so` (Android PIE cloudflared-arm64 with 1.1.1.1/8.8.8.8 DNS fallback)
 * either as:
 *   1. Free Quick Tunnel (`*.trycloudflare.com`, zero domain/token required), or
 *   2. Named Tunnel with a free/custom domain via Cloudflare Zero Trust Tunnel Token.
 */
class CloudflareTunnelManager(private val context: Context) {

    private val _status = MutableStateFlow(TunnelStatus())
    val status: StateFlow<TunnelStatus> = _status

    private var process: Process? = null
    private var readerJob: Job? = null
    private val urlRegex = Regex("""https://[a-zA-Z0-9-]+\.trycloudflare\.com""")

    private val cloudflaredBin: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun hasBinary(): Boolean = cloudflaredBin.exists() && cloudflaredBin.canExecute()

    /**
     * Users frequently paste the full CLI command from Cloudflare dashboard
     * (e.g. `cloudflared.exe service install eyJh...` or `cloudflared tunnel run --token eyJh...`).
     * Normalize down to just the raw JWT token.
     */
    private fun normalizeTunnelToken(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val afterToken = if (trimmed.contains("--token")) {
            trimmed.substringAfterLast("--token").trim()
        } else if (trimmed.contains("install")) {
            trimmed.substringAfterLast("install").trim()
        } else {
            trimmed
        }
        return afterToken.split(Regex("\\s+")).firstOrNull()?.trim().orEmpty()
    }

    fun start(scope: CoroutineScope, config: TunnelConfig) {
        stop()
        if (!hasBinary()) {
            _status.value = TunnelStatus(
                running = false,
                publicUrl = null,
                lastLog = "libcloudflared.so tidak ditemukan di nativeLibraryDir."
            )
            return
        }

        val cleanToken = normalizeTunnelToken(config.tunnelToken)
        val args = if (cleanToken.isNotBlank()) {
            listOf(
                cloudflaredBin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol",
                "http2",
                "run",
                "--token",
                cleanToken
            )
        } else {
            listOf(
                cloudflaredBin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol",
                "http2",
                "--url",
                "http://127.0.0.1:${config.mcpPort}"
            )
        }

        val cfHome = File(context.filesDir, "cloudflared_home").apply { mkdirs() }

        readerJob = scope.launch(Dispatchers.IO) {
            val recentLogs = ArrayDeque<String>()
            fun pushLog(line: String) {
                val clean = line.trim()
                if (clean.isEmpty()) return
                if (recentLogs.size >= 12) recentLogs.removeFirst()
                recentLogs.addLast(clean.take(180))
            }

            try {
                val pb = ProcessBuilder(args).apply {
                    directory(cfHome)
                    redirectErrorStream(true)
                    environment()["HOME"] = cfHome.absolutePath
                    environment()["TMPDIR"] = context.cacheDir.absolutePath
                    environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                }

                val proc = pb.start()
                process = proc

                val customUrl = if (cleanToken.isNotBlank() && config.customHostname.isNotBlank()) {
                    val host = config.customHostname.trim().trimEnd('/')
                    if (host.startsWith("http://") || host.startsWith("https://")) host else "https://$host"
                } else null

                pushLog(
                    if (cleanToken.isNotBlank()) "Menghubungkan Named Tunnel (HTTP/2)..."
                    else "Memulai Quick Tunnel gratis (http://127.0.0.1:${config.mcpPort})..."
                )
                _status.value = TunnelStatus(
                    running = true,
                    publicUrl = customUrl,
                    lastLog = recentLogs.joinToString("\n")
                )

                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        pushLog(line)
                        val matched = urlRegex.find(line)?.value
                        val currentUrl = matched ?: _status.value.publicUrl
                        _status.value = TunnelStatus(
                            running = true,
                            publicUrl = currentUrl,
                            lastLog = recentLogs.joinToString("\n")
                        )
                    }
                }
                val code = proc.waitFor()
                pushLog("cloudflared berhenti (exit $code)")
                _status.value = TunnelStatus(
                    running = false,
                    publicUrl = null,
                    lastLog = recentLogs.joinToString("\n")
                )
            } catch (e: Exception) {
                pushLog("Tunnel error: ${e.message ?: e.javaClass.simpleName}")
                _status.value = TunnelStatus(
                    running = false,
                    publicUrl = null,
                    lastLog = recentLogs.joinToString("\n")
                )
            }
        }
    }

    fun stop() {
        readerJob?.cancel()
        readerJob = null
        process?.destroy()
        process = null
        _status.value = TunnelStatus(running = false, publicUrl = null, lastLog = "Tunnel stopped")
    }
}
