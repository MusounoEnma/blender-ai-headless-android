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
 * Launches `libcloudflared.so` (cloudflared-linux-arm64 packaged in jniLibs)
 * either as:
 *   1. Free Quick Tunnel (`*.trycloudflare.com`, zero domain required), or
 *   2. Named Tunnel with a free/custom domain via Cloudflare Zero Trust Tunnel Token.
 */
class CloudflareTunnelManager(private val context: Context) {

    private val _status = MutableStateFlow(TunnelStatus())
    val status: StateFlow<TunnelStatus> = _status

    private var process: Process? = null
    private var readerJob: Job? = null
    private val urlRegex = Regex("https://[a-zA-Z0-9.-]+\\.trycloudflare\\.com")

    private val cloudflaredBin: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun hasBinary(): Boolean = cloudflaredBin.exists() && cloudflaredBin.canExecute()

    fun start(scope: CoroutineScope, config: TunnelConfig) {
        stop()
        if (!hasBinary()) {
            _status.value = TunnelStatus(
                running = false,
                publicUrl = null,
                lastLog = "libcloudflared.so not bundled. Run blender-patch/fetch_cloudflared_android.sh before building APK."
            )
            return
        }

        val args = if (config.tunnelToken.isNotBlank()) {
            listOf(
                cloudflaredBin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "run",
                "--token",
                config.tunnelToken.trim()
            )
        } else {
            listOf(
                cloudflaredBin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--url",
                "http://127.0.0.1:${config.mcpPort}"
            )
        }

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(args).redirectErrorStream(true).start()
                process = proc

                val initialUrl = if (config.tunnelToken.isNotBlank() && config.customHostname.isNotBlank()) {
                    config.customHostname.trim().trimEnd('/')
                } else null

                _status.value = TunnelStatus(running = true, publicUrl = initialUrl, lastLog = "Starting cloudflared...")

                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val matched = urlRegex.find(line)?.value
                        val currentUrl = matched ?: _status.value.publicUrl
                        _status.value = TunnelStatus(
                            running = true,
                            publicUrl = currentUrl,
                            lastLog = line.take(180)
                        )
                    }
                }
                val code = proc.waitFor()
                _status.value = TunnelStatus(running = false, publicUrl = null, lastLog = "cloudflared exited ($code)")
            } catch (e: Exception) {
                _status.value = TunnelStatus(running = false, publicUrl = null, lastLog = "Tunnel error: ${e.message}")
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
