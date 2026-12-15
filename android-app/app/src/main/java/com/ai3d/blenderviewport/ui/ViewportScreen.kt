package com.ai3d.blenderviewport.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ai3d.blenderviewport.model.*

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewportScreen(
    hasLocalBlender: Boolean,
    byokConfig: ByokConfig,
    tunnelConfig: TunnelConfig,
    tunnelStatus: TunnelStatus,
    remoteBridgeUrl: String,
    remoteBridgeToken: String,
    isBusy: Boolean,
    lastStatusMessage: String,
    viewportTrigger: Int,
    renderTrigger: Int,
    onUpdateByok: (ByokConfig) -> Unit,
    onUpdateRemoteBridge: (url: String, token: String) -> Unit,
    onUpdateTunnelConfig: (TunnelConfig) -> Unit,
    onStartTunnel: () -> Unit,
    onStopTunnel: () -> Unit,
    onSendPrompt: (String) -> Unit,
    onRenderPreview: () -> Unit,
    onResetScene: () -> Unit
) {
    val context = LocalContext.current
    var promptText by remember { mutableStateOf("") }
    var showByokSheet by remember { mutableStateOf(false) }
    var showTunnelSheet by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(viewportTrigger) {
        if (viewportTrigger > 0) {
            val url = "http://127.0.0.1:${tunnelConfig.mcpPort}/scene.glb"
            webViewRef?.evaluateJavascript("window.loadSceneGlb('$url');", null)
        }
    }

    LaunchedEffect(renderTrigger) {
        if (renderTrigger > 0) {
            val url = "http://127.0.0.1:${tunnelConfig.mcpPort}/preview.png"
            webViewRef?.evaluateJavascript("window.showRenderPreview('$url');", null)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0D1017))) {
        // 1. Fullscreen Pure 3D Viewport (Three.js GLB + Render Overlay)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    loadUrl("file:///android_asset/viewport/index.html")
                    webViewRef = this
                }
            }
        )

        // 2. Top Minimal Floating Control Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Engine + Tunnel Pill
            Surface(
                onClick = { showTunnelSheet = true },
                shape = RoundedCornerShape(999.dp),
                color = Color(0xCC161B24),
                tonalElevation = 4.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .background(
                                color = if (tunnelStatus.running) Color(0xFF3FB950) else Color(0xFF8B949E),
                                shape = RoundedCornerShape(999.dp)
                            )
                    )
                    Text(
                        text = tunnelStatus.publicUrl?.removePrefix("https://") ?: when {
                            tunnelStatus.running -> "Tunnel connecting..."
                            hasLocalBlender -> "Headless Local · MCP"
                            remoteBridgeUrl.isNotBlank() -> "Remote Bridge · MCP"
                            else -> "MCP :${tunnelConfig.mcpPort}"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 180.dp)
                    )
                }
            }

            // Minimal viewport utilities + BYOK settings
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalIconButton(
                    onClick = { webViewRef?.evaluateJavascript("window.toggleWireframe();", null) },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0xCC161B24))
                ) {
                    Icon(Icons.Default.GridOn, contentDescription = "Wireframe", tint = Color.White)
                }
                FilledTonalIconButton(
                    onClick = { webViewRef?.evaluateJavascript("window.resetCamera();", null) },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0xCC161B24))
                ) {
                    Icon(Icons.Default.CenterFocusStrong, contentDescription = "Center Camera", tint = Color.White)
                }
                FilledTonalIconButton(
                    onClick = { showByokSheet = true },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0xCC161B24))
                ) {
                    Icon(Icons.Default.Key, contentDescription = "BYOK & Engine Settings", tint = Color.White)
                }
            }
        }

        // 3. Bottom Floating AI Prompt Bar
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (lastStatusMessage.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xCC161B24)
                ) {
                    Text(
                        text = lastStatusMessage,
                        color = Color(0xFFD2D8E0),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xEB181E29),
                tonalElevation = 8.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(onClick = onResetScene, enabled = !isBusy) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Reset Scene", tint = Color(0xFF9BA4B5))
                    }
                    IconButton(onClick = onRenderPreview, enabled = !isBusy) {
                        Icon(Icons.Default.PhotoCamera, contentDescription = "Render Preview", tint = Color(0xFF9BA4B5))
                    }
                    OutlinedTextField(
                        value = promptText,
                        onValueChange = { promptText = it },
                        placeholder = { Text("Describe 3D scene for AI...", color = Color(0xFF7D8590)) },
                        singleLine = false,
                        maxLines = 3,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp).padding(2.dp),
                            strokeWidth = 2.5.dp
                        )
                    } else {
                        IconButton(
                            onClick = {
                                val p = promptText.trim()
                                if (p.isNotEmpty()) {
                                    promptText = ""
                                    onSendPrompt(p)
                                }
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Generate", tint = Color(0xFF58A6FF))
                        }
                    }
                }
            }
        }
    }

    // Sheet 1: BYOK & Headless Engine Settings
    if (showByokSheet) {
        ModalBottomSheet(
            onDismissRequest = { showByokSheet = false },
            containerColor = Color(0xFF161B24),
            contentColor = Color.White
        ) {
            ByokSettingsSheet(
                byokConfig = byokConfig,
                hasLocalBlender = hasLocalBlender,
                remoteBridgeUrl = remoteBridgeUrl,
                remoteBridgeToken = remoteBridgeToken,
                onSave = { newByok, newUrl, newToken ->
                    onUpdateByok(newByok)
                    onUpdateRemoteBridge(newUrl, newToken)
                    showByokSheet = false
                }
            )
        }
    }

    // Sheet 2: MCP Server & Cloudflare Tunnel Settings
    if (showTunnelSheet) {
        ModalBottomSheet(
            onDismissRequest = { showTunnelSheet = false },
            containerColor = Color(0xFF161B24),
            contentColor = Color.White
        ) {
            TunnelSettingsSheet(
                context = context,
                tunnelConfig = tunnelConfig,
                tunnelStatus = tunnelStatus,
                onSaveAndStart = { cfg ->
                    onUpdateTunnelConfig(cfg)
                    onStartTunnel()
                },
                onStop = onStopTunnel
            )
        }
    }
}

@Composable
private fun ByokSettingsSheet(
    byokConfig: ByokConfig,
    hasLocalBlender: Boolean,
    remoteBridgeUrl: String,
    remoteBridgeToken: String,
    onSave: (ByokConfig, String, String) -> Unit
) {
    var provider by remember { mutableStateOf(byokConfig.provider) }
    var apiKey by remember { mutableStateOf(byokConfig.apiKey) }
    var baseUrl by remember { mutableStateOf(byokConfig.baseUrl) }
    var model by remember { mutableStateOf(byokConfig.model) }
    var bridgeUrl by remember { mutableStateOf(remoteBridgeUrl) }
    var bridgeToken by remember { mutableStateOf(remoteBridgeToken) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("BYOK AI & Headless Engine", style = MaterialTheme.typography.titleMedium)
        Text(
            text = if (hasLocalBlender) "Local NDK Headless Blender: Ready" else "Local libblender_cli.so not bundled yet (use Remote Bridge URL or build with NDK).",
            style = MaterialTheme.typography.bodySmall,
            color = if (hasLocalBlender) Color(0xFF3FB950) else Color(0xFFF0B429)
        )

        // Provider chips
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AiProvider.entries.forEach { p ->
                FilterChip(
                    selected = provider == p,
                    onClick = {
                        provider = p
                        baseUrl = p.defaultBaseUrl
                        model = p.defaultModel
                    },
                    label = { Text(p.name.take(10), maxLines = 1) }
                )
            }
        }

        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("API Key (BYOK)") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("Base URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("Model ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        HorizontalDivider(color = Color(0xFF2D333B))
        Text("Optional Remote Blender Bridge (PC / Termux / Tunnel)", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = bridgeUrl,
            onValueChange = { bridgeUrl = it },
            label = { Text("Remote Bridge URL (e.g. https://xxx.trycloudflare.com)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = bridgeToken,
            onValueChange = { bridgeToken = it },
            label = { Text("Remote Bridge Bearer Token") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = {
                onSave(ByokConfig(provider, apiKey, baseUrl, model), bridgeUrl.trim(), bridgeToken.trim())
            },
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)
        ) {
            Text("Save Settings")
        }
    }
}

@Composable
private fun TunnelSettingsSheet(
    context: Context,
    tunnelConfig: TunnelConfig,
    tunnelStatus: TunnelStatus,
    onSaveAndStart: (TunnelConfig) -> Unit,
    onStop: () -> Unit
) {
    var portStr by remember { mutableStateOf(tunnelConfig.mcpPort.toString()) }
    var bearer by remember { mutableStateOf(tunnelConfig.mcpBearerToken) }
    var cfToken by remember { mutableStateOf(tunnelConfig.tunnelToken) }
    var customHost by remember { mutableStateOf(tunnelConfig.customHostname) }

    val activeUrl = tunnelStatus.publicUrl ?: "http://127.0.0.1:${portStr.toIntOrNull() ?: 8765}"
    val mcpConfigJson = """
        {
          "mcpServers": {
            "blender-android": {
              "url": "$activeUrl/mcp",
              "headers": {
                "Authorization": "Bearer $bearer"
              }
            }
          }
        }
    """.trimIndent()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("MCP Server & Cloudflare Tunnel", style = MaterialTheme.typography.titleMedium)
        Text(
            text = tunnelStatus.lastLog,
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF8B949E)
        )

        OutlinedTextField(
            value = portStr,
            onValueChange = { portStr = it },
            label = { Text("Local MCP Port") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = bearer,
            onValueChange = { bearer = it },
            label = { Text("MCP Bearer Token") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = cfToken,
            onValueChange = { cfToken = it },
            label = { Text("Cloudflare Tunnel Token (blank = free Quick Tunnel)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = customHost,
            onValueChange = { customHost = it },
            label = { Text("Free/Custom Domain URL (optional, e.g. https://mcp.domain.eu.org)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onSaveAndStart(
                        TunnelConfig(
                            mcpPort = portStr.toIntOrNull() ?: 8765,
                            mcpBearerToken = bearer,
                            tunnelToken = cfToken,
                            customHostname = customHost
                        )
                    )
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (tunnelStatus.running) "Restart Tunnel" else "Start Tunnel")
            }
            OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f)) {
                Text("Stop Tunnel")
            }
        }

        Surface(
            color = Color(0xFF0D1117),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = mcpConfigJson,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF79C0FF),
                modifier = Modifier.padding(12.dp)
            )
        }

        TextButton(
            onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MCP Config", mcpConfigJson))
            },
            modifier = Modifier.padding(bottom = 24.dp)
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Copy MCP Client JSON")
        }
    }
}
