package com.ai3d.blenderviewport

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.ai3d.blenderviewport.ai.ByokAiAgent
import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.mcp.McpForegroundService
import com.ai3d.blenderviewport.model.*
import com.ai3d.blenderviewport.ui.ViewportScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val serviceState = mutableStateOf<McpForegroundService?>(null)
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as McpForegroundService.LocalBinder).service()
            serviceState.value = svc
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceState.value = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val intent = Intent(this, McpForegroundService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)

        val prefs = getSharedPreferences("blender_ai_prefs", Context.MODE_PRIVATE)

        setContent {
            val svc = serviceState.value
            val fallbackEngine = remember { BlenderEngine(applicationContext) }
            val activeEngine = svc?.engine ?: fallbackEngine
            val aiAgent = remember(activeEngine) { ByokAiAgent(activeEngine) }

            var byokConfig by remember {
                val provName = prefs.getString("provider", AiProvider.GEMINI.name) ?: AiProvider.GEMINI.name
                val prov = runCatching { AiProvider.valueOf(provName) }.getOrDefault(AiProvider.GEMINI)
                mutableStateOf(
                    ByokConfig(
                        provider = prov,
                        apiKey = prefs.getString("api_key", "") ?: "",
                        baseUrl = prefs.getString("base_url", prov.defaultBaseUrl) ?: prov.defaultBaseUrl,
                        model = prefs.getString("model", prov.defaultModel) ?: prov.defaultModel
                    )
                )
            }

            var tunnelConfig by remember {
                mutableStateOf(
                    TunnelConfig(
                        mcpPort = prefs.getInt("mcp_port", 8765),
                        mcpBearerToken = prefs.getString("mcp_token", "blender-ai-secret") ?: "blender-ai-secret",
                        tunnelToken = prefs.getString("cf_token", "") ?: "",
                        customHostname = prefs.getString("cf_host", "") ?: ""
                    )
                )
            }

            var remoteBridgeUrl by remember { mutableStateOf(prefs.getString("remote_url", "") ?: "") }
            var remoteBridgeToken by remember { mutableStateOf(prefs.getString("remote_token", "") ?: "") }

            LaunchedEffect(activeEngine, remoteBridgeUrl, remoteBridgeToken) {
                activeEngine.remoteBridgeUrl = remoteBridgeUrl
                activeEngine.remoteBridgeToken = remoteBridgeToken
            }

            val tunnelStatus by (svc?.tunnelManager?.status?.collectAsState()
                ?: remember { mutableStateOf(TunnelStatus()) })

            var isBusy by remember { mutableStateOf(false) }
            var lastStatus by remember { mutableStateOf("") }
            var viewportTrigger by remember { mutableIntStateOf(0) }
            var renderTrigger by remember { mutableIntStateOf(0) }

            // Start MCP server automatically once foreground service binds
            LaunchedEffect(svc) {
                if (svc != null) {
                    svc.startMcpAndOptionalTunnel(tunnelConfig, startTunnel = false)
                    svc.viewportEvents.collect { (glbUpdated, renderPath) ->
                        if (glbUpdated) viewportTrigger++
                        if (renderPath != null) renderTrigger++
                    }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                ViewportScreen(
                    hasLocalBlender = activeEngine.hasLocalNativeBinary(),
                    byokConfig = byokConfig,
                    tunnelConfig = tunnelConfig,
                    tunnelStatus = tunnelStatus,
                    remoteBridgeUrl = remoteBridgeUrl,
                    remoteBridgeToken = remoteBridgeToken,
                    isBusy = isBusy,
                    lastStatusMessage = lastStatus,
                    viewportTrigger = viewportTrigger,
                    renderTrigger = renderTrigger,
                    onUpdateByok = { cfg ->
                        byokConfig = cfg
                        prefs.edit()
                            .putString("provider", cfg.provider.name)
                            .putString("api_key", cfg.apiKey)
                            .putString("base_url", cfg.baseUrl)
                            .putString("model", cfg.model)
                            .apply()
                    },
                    onUpdateRemoteBridge = { url, tok ->
                        remoteBridgeUrl = url
                        remoteBridgeToken = tok
                        activeEngine.remoteBridgeUrl = url
                        activeEngine.remoteBridgeToken = tok
                        prefs.edit()
                            .putString("remote_url", url)
                            .putString("remote_token", tok)
                            .apply()
                    },
                    onUpdateTunnelConfig = { cfg ->
                        tunnelConfig = cfg
                        prefs.edit()
                            .putInt("mcp_port", cfg.mcpPort)
                            .putString("mcp_token", cfg.mcpBearerToken)
                            .putString("cf_token", cfg.tunnelToken)
                            .putString("cf_host", cfg.customHostname)
                            .apply()
                    },
                    onStartTunnel = {
                        svc?.startMcpAndOptionalTunnel(tunnelConfig, startTunnel = true)
                    },
                    onStopTunnel = {
                        svc?.stopTunnelOnly()
                    },
                    onSendPrompt = { prompt ->
                        lifecycleScope.launch {
                            isBusy = true
                            lastStatus = "AI generating bpy script..."
                            val res = aiAgent.runPrompt(prompt, byokConfig)
                            isBusy = false
                            if (res.error != null) {
                                lastStatus = "Error: ${res.error}"
                            } else {
                                lastStatus = res.assistantMessage
                                if (res.glbUpdated) viewportTrigger++
                            }
                        }
                    },
                    onRenderPreview = {
                        lifecycleScope.launch {
                            isBusy = true
                            lastStatus = "Rendering headless preview..."
                            val res = activeEngine.renderPreview(samples = 16)
                            isBusy = false
                            if (res.success && res.renderPath != null) {
                                lastStatus = "Render preview complete."
                                renderTrigger++
                            } else {
                                lastStatus = "Render failed: ${res.stderr}"
                            }
                        }
                    },
                    onResetScene = {
                        lifecycleScope.launch {
                            isBusy = true
                            val res = activeEngine.resetScene()
                            isBusy = false
                            if (res.success) {
                                lastStatus = "Scene reset."
                                if (res.glbUpdated) viewportTrigger++
                            } else {
                                lastStatus = "Reset error: ${res.stderr}"
                            }
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}
