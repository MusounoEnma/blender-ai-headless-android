package com.ai3d.blenderviewport

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ai3d.blenderviewport.ai.ByokAiAgent
import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.mcp.McpForegroundService
import com.ai3d.blenderviewport.model.*
import com.ai3d.blenderviewport.ui.ViewportScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val serviceState = mutableStateOf<McpForegroundService?>(null)
    private val permissionsGrantedState = mutableStateOf(false)
    private var bound = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionsGrantedState.value = hasRequiredPermissions()
        }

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

    private fun requiredPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }.toTypedArray()

    private fun hasRequiredPermissions(): Boolean = requiredPermissions().all { perm ->
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAppPermissions() {
        val missing = requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            permissionsGrantedState.value = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        permissionsGrantedState.value = hasRequiredPermissions()
        requestAppPermissions()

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
            val hasStoragePermissions by permissionsGrantedState

            var isBusy by remember { mutableStateOf(false) }
            var lastStatus by remember { mutableStateOf("") }
            var viewportTrigger by remember { mutableIntStateOf(0) }
            var renderTrigger by remember { mutableIntStateOf(0) }
            var isChatOpen by remember { mutableStateOf(false) }
            var visualCheckEnabled by remember {
                mutableStateOf(prefs.getBoolean("visual_check", true))
            }
            var capturerRef by remember {
                mutableStateOf<(suspend (String) -> ByteArray?)?>(null)
            }
            LaunchedEffect(activeEngine, capturerRef) {
                activeEngine.viewportCapturer = capturerRef
            }
            val chatMessages = remember {
                mutableStateListOf(
                    ChatMessage(
                        role = ChatRole.SYSTEM,
                        title = "Headless AI Viewport Siap",
                        text = "Slide dari tepi kanan atau tekan tombol Chat AI untuk melihat respons AI, script bpy, dan event MCP secara live."
                    )
                )
            }

            // Start MCP server automatically once foreground service binds and stream external MCP events into chat
            LaunchedEffect(svc) {
                if (svc != null) {
                    svc.startMcpAndOptionalTunnel(tunnelConfig, startTunnel = false)
                    svc.viewportEvents.collect { evt ->
                        if (evt.glbUpdated) viewportTrigger++
                        if (evt.renderPath != null) renderTrigger++
                        if (evt.toolName != "get_scene_info" || !evt.success) {
                            chatMessages.add(
                                ChatMessage(
                                    role = if (evt.success) ChatRole.MCP else ChatRole.ERROR,
                                    title = if (evt.success) "MCP · ${evt.toolName}" else "MCP Error · ${evt.toolName}",
                                    text = if (evt.success) evt.summary else evt.stderr.ifBlank { evt.summary },
                                    script = evt.script,
                                    glbUpdated = evt.glbUpdated
                                )
                            )
                        }
                    }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                ViewportScreen(
                    hasLocalBlender = activeEngine.hasLocalNativeBinary(),
                    hasStoragePermissions = hasStoragePermissions,
                    byokConfig = byokConfig,
                    tunnelConfig = tunnelConfig,
                    tunnelStatus = tunnelStatus,
                    remoteBridgeUrl = remoteBridgeUrl,
                    remoteBridgeToken = remoteBridgeToken,
                    isBusy = isBusy,
                    lastStatusMessage = lastStatus,
                    viewportTrigger = viewportTrigger,
                    renderTrigger = renderTrigger,
                    isChatOpen = isChatOpen,
                    visualCheckEnabled = visualCheckEnabled,
                    chatMessages = chatMessages,
                    onSetChatOpen = { isChatOpen = it },
                    onToggleVisualCheck = {
                        visualCheckEnabled = !visualCheckEnabled
                        prefs.edit().putBoolean("visual_check", visualCheckEnabled).apply()
                    },
                    onRegisterCapturer = { cap ->
                        capturerRef = cap
                        activeEngine.viewportCapturer = cap
                    },
                    onRequestPermissions = { requestAppPermissions() },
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
                        isChatOpen = true
                        chatMessages.add(
                            ChatMessage(
                                role = ChatRole.USER,
                                title = "Kamu",
                                text = prompt
                            )
                        )
                        lifecycleScope.launch {
                            isBusy = true
                            lastStatus = "AI sedang memproses..."
                            val res = aiAgent.runPrompt(
                                prompt = prompt,
                                config = byokConfig,
                                visualCheckEnabled = visualCheckEnabled,
                                onGlbReadyForScreenshot = { viewportTrigger++ }
                            )
                            isBusy = false
                            if (res.error != null) {
                                lastStatus = "Gagal menjalankan Blender. Buka panel AI untuk detail."
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.ERROR,
                                        title = "Blender / AI Error",
                                        text = res.error,
                                        script = res.executedScript
                                    )
                                )
                            } else {
                                lastStatus = res.assistantMessage
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.ASSISTANT,
                                        title = "${byokConfig.provider.displayName} (${byokConfig.model})",
                                        text = res.assistantMessage,
                                        script = res.executedScript,
                                        glbUpdated = res.glbUpdated
                                    )
                                )
                                if (res.glbUpdated) viewportTrigger++
                            }
                        }
                    },
                    onRenderPreview = {
                        lifecycleScope.launch {
                            isBusy = true
                            lastStatus = "Merender preview headless..."
                            val res = activeEngine.renderPreview(samples = 16)
                            isBusy = false
                            if (res.success && res.renderPath != null) {
                                lastStatus = "Render preview selesai."
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.SYSTEM,
                                        title = "Render Preview",
                                        text = "Render PNG headless selesai ditampilkan."
                                    )
                                )
                                renderTrigger++
                            } else {
                                lastStatus = "Render gagal. Cek panel AI."
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.ERROR,
                                        title = "Render Error",
                                        text = res.stderr.ifBlank { "Render preview failed" }
                                    )
                                )
                            }
                        }
                    },
                    onResetScene = {
                        lifecycleScope.launch {
                            isBusy = true
                            val res = activeEngine.resetScene()
                            isBusy = false
                            if (res.success) {
                                lastStatus = "Scene di-reset."
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.SYSTEM,
                                        title = "Scene Reset",
                                        text = "Scene Blender dikembalikan ke studio kosong dengan Sun & Camera.",
                                        glbUpdated = res.glbUpdated
                                    )
                                )
                                if (res.glbUpdated) viewportTrigger++
                            } else {
                                lastStatus = "Reset gagal. Cek panel AI."
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.ERROR,
                                        title = "Reset Error",
                                        text = res.stderr.ifBlank { "Reset scene failed" }
                                    )
                                )
                            }
                        }
                    },
                    onExportDownloads = {
                        lifecycleScope.launch {
                            val result = activeEngine.exportOutputsToDownloads()
                            result.onSuccess { paths ->
                                val msg = "Tersimpan ke Downloads:\n" + paths.joinToString("\n")
                                lastStatus = "Diekspor ke Downloads/BlenderAI"
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.SYSTEM,
                                        title = "Export Storage Berhasil",
                                        text = msg
                                    )
                                )
                            }.onFailure { err ->
                                lastStatus = err.message ?: "Export gagal"
                                chatMessages.add(
                                    ChatMessage(
                                        role = ChatRole.ERROR,
                                        title = "Export Gagal",
                                        text = err.message ?: "Tidak ada file untuk diekspor."
                                    )
                                )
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
