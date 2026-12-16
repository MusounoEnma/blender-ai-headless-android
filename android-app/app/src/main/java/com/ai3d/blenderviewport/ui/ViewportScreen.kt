package com.ai3d.blenderviewport.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import com.ai3d.blenderviewport.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONTokener

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewportScreen(
    hasLocalBlender: Boolean,
    hasStoragePermissions: Boolean,
    byokConfig: ByokConfig,
    tunnelConfig: TunnelConfig,
    tunnelStatus: TunnelStatus,
    remoteBridgeUrl: String,
    remoteBridgeToken: String,
    isBusy: Boolean,
    lastStatusMessage: String,
    viewportTrigger: Int,
    renderTrigger: Int,
    isChatOpen: Boolean,
    visualCheckEnabled: Boolean,
    chatMessages: List<ChatMessage>,
    onSetChatOpen: (Boolean) -> Unit,
    onToggleVisualCheck: () -> Unit,
    onRegisterCapturer: ((suspend (String) -> ByteArray?)?) -> Unit,
    onRequestPermissions: () -> Unit,
    onUpdateByok: (ByokConfig) -> Unit,
    onUpdateRemoteBridge: (url: String, token: String) -> Unit,
    onUpdateTunnelConfig: (TunnelConfig) -> Unit,
    onStartTunnel: () -> Unit,
    onStopTunnel: () -> Unit,
    onSendPrompt: (String) -> Unit,
    onRenderPreview: () -> Unit,
    onResetScene: () -> Unit,
    onExportDownloads: () -> Unit
) {
    val context = LocalContext.current
    var promptText by remember { mutableStateOf("") }
    var showByokSheet by remember { mutableStateOf(false) }
    var showTunnelSheet by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val aiConnected = byokConfig.apiKey.isNotBlank() || remoteBridgeUrl.isNotBlank() || tunnelStatus.running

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

    DisposableEffect(webViewRef) {
        val wv = webViewRef
        if (wv == null) {
            onRegisterCapturer(null)
        } else {
            onRegisterCapturer { angle ->
                withContext(Dispatchers.Main) {
                    repeat(25) {
                        val loadingDef = CompletableDeferred<Boolean>()
                        wv.evaluateJavascript("Boolean(window.isViewportLoading && window.isViewportLoading());") { res ->
                            loadingDef.complete(res == "true")
                        }
                        if (!loadingDef.await()) return@repeat
                        delay(100)
                    }
                    val safeAngle = angle.replace("'", "")
                    val def = CompletableDeferred<String?>()
                    wv.evaluateJavascript("window.captureViewportPng('$safeAngle');") { res ->
                        def.complete(res)
                    }
                    val raw = def.await() ?: return@withContext null
                    val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
                        runCatching { JSONTokener(raw).nextValue()?.toString() ?: "" }.getOrDefault("")
                    } else raw
                    val b64 = unquoted.substringAfter("base64,", "")
                    if (b64.isBlank()) null else android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                }
            }
        }
        onDispose { onRegisterCapturer(null) }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0D1017))) {
        // 1. Fullscreen Pure 3D Viewport (Offline-ready Three.js via WebViewAssetLoader)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val assetLoader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
                    .build()

                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(AndroidColor.parseColor("#0D1017"))
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        settings.isAlgorithmicDarkeningAllowed = false
                    }
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
                    }
                    loadUrl("https://appassets.androidplatform.net/assets/viewport/index.html")
                    webViewRef = this
                }
            }
        )

        // Invisible right-edge swipe zone to slide open AI Chat Panel from the right
        if (!isChatOpen) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(26.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { _, dragAmount ->
                            if (dragAmount < -18f) onSetChatOpen(true)
                        }
                    }
            )
        }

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
                                shape = CircleShape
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
                        modifier = Modifier.widthIn(max = 155.dp)
                    )
                }
            }

            // Viewport utilities + BYOK + Slide-Right AI Chat Toggle
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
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
                    onClick = onExportDownloads,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0xCC161B24))
                ) {
                    Icon(Icons.Default.Download, contentDescription = "Export to Downloads", tint = Color.White)
                }
                FilledTonalIconButton(
                    onClick = { showByokSheet = true },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0xCC161B24))
                ) {
                    Icon(Icons.Default.Key, contentDescription = "BYOK & Engine Settings", tint = Color.White)
                }
                FilledTonalIconButton(
                    onClick = { onSetChatOpen(!isChatOpen) },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = if (aiConnected) Color(0xE61F6FEB) else Color(0xCC161B24)
                    )
                ) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = "AI Chat Panel", tint = Color.White)
                }
            }
        }

        // 3. Compact Bottom Viewport Bar (opens Slide-Right AI Panel)
        if (!isChatOpen) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (lastStatusMessage.isNotBlank()) {
                    Surface(
                        onClick = { onSetChatOpen(true) },
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xD9161B24)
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
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xEB181E29),
                    tonalElevation = 8.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IconButton(onClick = onResetScene, enabled = !isBusy) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Reset Scene", tint = Color(0xFF9BA4B5))
                        }
                        IconButton(onClick = onRenderPreview, enabled = !isBusy) {
                            Icon(Icons.Default.PhotoCamera, contentDescription = "Render Preview", tint = Color(0xFF9BA4B5))
                        }
                        Surface(
                            onClick = { onSetChatOpen(true) },
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xFF0D1117),
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (isBusy) "AI sedang memproses..." else "Slide kanan / tap untuk Chat AI...",
                                    color = Color(0xFF8B949E),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        Icons.Default.ChevronRight,
                                        contentDescription = "Open AI Panel",
                                        tint = Color(0xFF58A6FF)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Slide-Right AI Chat & Generation Drawer Panel
        AnimatedVisibility(
            visible = isChatOpen,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSetChatOpen(false) }
            )
        }

        AnimatedVisibility(
            visible = isChatOpen,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            AiSlideRightPanel(
                context = context,
                byokConfig = byokConfig,
                hasLocalBlender = hasLocalBlender,
                remoteBridgeUrl = remoteBridgeUrl,
                tunnelStatus = tunnelStatus,
                isBusy = isBusy,
                visualCheckEnabled = visualCheckEnabled,
                promptText = promptText,
                chatMessages = chatMessages,
                onPromptChange = { promptText = it },
                onClose = { onSetChatOpen(false) },
                onOpenByokSettings = { showByokSheet = true },
                onToggleVisualCheck = onToggleVisualCheck,
                onRenderPreview = onRenderPreview,
                onResetScene = onResetScene,
                onExportDownloads = onExportDownloads,
                onSendPrompt = {
                    val p = promptText.trim()
                    if (p.isNotEmpty()) {
                        promptText = ""
                        onSendPrompt(p)
                    }
                }
            )
        }
    }

    // Sheet 1: BYOK & Headless Engine & Storage Permissions
    if (showByokSheet) {
        ModalBottomSheet(
            onDismissRequest = { showByokSheet = false },
            containerColor = Color(0xFF161B24),
            contentColor = Color.White
        ) {
            ByokSettingsSheet(
                byokConfig = byokConfig,
                hasLocalBlender = hasLocalBlender,
                hasStoragePermissions = hasStoragePermissions,
                remoteBridgeUrl = remoteBridgeUrl,
                remoteBridgeToken = remoteBridgeToken,
                onRequestPermissions = onRequestPermissions,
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
private fun AiSlideRightPanel(
    context: Context,
    byokConfig: ByokConfig,
    hasLocalBlender: Boolean,
    remoteBridgeUrl: String,
    tunnelStatus: TunnelStatus,
    isBusy: Boolean,
    visualCheckEnabled: Boolean,
    promptText: String,
    chatMessages: List<ChatMessage>,
    onPromptChange: (String) -> Unit,
    onClose: () -> Unit,
    onOpenByokSettings: () -> Unit,
    onToggleVisualCheck: () -> Unit,
    onRenderPreview: () -> Unit,
    onResetScene: () -> Unit,
    onExportDownloads: () -> Unit,
    onSendPrompt: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(chatMessages.size, isBusy) {
        if (chatMessages.isNotEmpty()) {
            listState.animateScrollToItem(chatMessages.lastIndex)
        }
    }

    Surface(
        color = Color(0xF5121722),
        tonalElevation = 12.dp,
        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
        modifier = Modifier
            .fillMaxHeight()
            .fillMaxWidth(0.88f)
            .widthIn(max = 460.dp)
            .pointerInput(Unit) {
                detectHorizontalDragGestures { _, dragAmount ->
                    if (dragAmount > 26f) onClose()
                }
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "AI Blender Panel",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    val connLabel = when {
                        byokConfig.apiKey.isNotBlank() ->
                            "Terhubung: ${byokConfig.provider.displayName} · ${byokConfig.model}"
                        tunnelStatus.running ->
                            "MCP Tunnel aktif (${tunnelStatus.publicUrl?.removePrefix("https://") ?: "connecting"})"
                        remoteBridgeUrl.isNotBlank() ->
                            "Terhubung: Remote Bridge MCP"
                        else -> "Belum ada API key — tap Kunci untuk atur"
                    }
                    Text(
                        text = connLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (byokConfig.apiKey.isNotBlank() || tunnelStatus.running) Color(0xFF3FB950) else Color(0xFFF0B429),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (hasLocalBlender) "Engine: Headless Local arm64" else "Engine: Remote Bridge",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF8B949E)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = onOpenByokSettings) {
                        Icon(Icons.Default.Key, contentDescription = "BYOK Settings", tint = Color(0xFFD2D8E0))
                    }
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Tutup Panel", tint = Color.White)
                    }
                }
            }

            HorizontalDivider(color = Color(0xFF232B38))

            // Quick toolbar inside panel
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = visualCheckEnabled,
                    onClick = onToggleVisualCheck,
                    label = { Text("Visual Check", style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = { Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = onRenderPreview,
                    enabled = !isBusy,
                    label = { Text("Render", style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = { Icon(Icons.Default.PhotoCamera, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = onResetScene,
                    enabled = !isBusy,
                    label = { Text("Reset", style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = onExportDownloads,
                    enabled = !isBusy,
                    label = { Text("Simpan", style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = { Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
            }

            // Chat & Generation Stream
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                items(chatMessages, key = { it.id }) { msg ->
                    ChatMessageCard(context = context, msg = msg)
                }

                if (isBusy) {
                    item(key = "busy_indicator") {
                        Surface(
                            color = Color(0xFF1B2332),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text(
                                    text = "AI sedang memproses pesan...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF79C0FF)
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = Color(0xFF232B38))

            // Prompt composer inside right panel
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = promptText,
                    onValueChange = onPromptChange,
                    placeholder = { Text("Chat AI atau minta desain 3D...", color = Color(0xFF7D8590)) },
                    singleLine = false,
                    maxLines = 4,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF388BFD),
                        unfocusedBorderColor = Color(0xFF2D333B)
                    ),
                    modifier = Modifier.weight(1f)
                )
                FilledIconButton(
                    onClick = onSendPrompt,
                    enabled = !isBusy && promptText.isNotBlank(),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF1F6FEB))
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Kirim", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun ChatMessageCard(context: Context, msg: ChatMessage) {
    var showScript by remember { mutableStateOf(false) }

    val (containerColor, titleColor) = when (msg.role) {
        ChatRole.USER -> Color(0xFF1B3554) to Color(0xFF93C5FD)
        ChatRole.ASSISTANT -> Color(0xFF1B2332) to Color(0xFF3FB950)
        ChatRole.MCP -> Color(0xFF1E2926) to Color(0xFF56D364)
        ChatRole.ERROR -> Color(0xFF341A1E) to Color(0xFFFF7B72)
        ChatRole.SYSTEM -> Color(0xFF171C26) to Color(0xFF8B949E)
    }

    val horizontalAlign = if (msg.role == ChatRole.USER) Alignment.End else Alignment.Start

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = horizontalAlign
    ) {
        Surface(
            color = containerColor,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(if (msg.role == ChatRole.USER) 0.88f else 1f)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = msg.title,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("AI Panel Log", msg.text))
                        },
                        modifier = Modifier.size(22.dp)
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = Color(0xFF8B949E),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                Text(
                    text = msg.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFE6EDF3)
                )

                if (msg.glbUpdated) {
                    Text(
                        text = "✓ Viewport 3D diperbarui (.glb)",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF56D364)
                    )
                }

                if (!msg.script.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showScript = !showScript }
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Default.Code,
                                contentDescription = null,
                                tint = Color(0xFF79C0FF),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (showScript) "Sembunyikan script bpy" else "Lihat script bpy",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF79C0FF)
                            )
                        }
                        Icon(
                            if (showScript) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = Color(0xFF79C0FF),
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    if (showScript) {
                        Surface(
                            color = Color(0xFF0D1117),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = msg.script,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFC9D1D9),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ByokSettingsSheet(
    byokConfig: ByokConfig,
    hasLocalBlender: Boolean,
    hasStoragePermissions: Boolean,
    remoteBridgeUrl: String,
    remoteBridgeToken: String,
    onRequestPermissions: () -> Unit,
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
        Text("BYOK AI, Engine & Storage", style = MaterialTheme.typography.titleMedium)
        Text(
            text = if (hasLocalBlender) "Local NDK Headless Blender: Ready" else "Local libblender_cli.so not bundled yet (use Remote Bridge URL or build with NDK).",
            style = MaterialTheme.typography.bodySmall,
            color = if (hasLocalBlender) Color(0xFF3FB950) else Color(0xFFF0B429)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (hasStoragePermissions) "Izin Storage & Notifikasi: Aktif" else "Izin Storage/Notifikasi belum diberikan",
                style = MaterialTheme.typography.bodySmall,
                color = if (hasStoragePermissions) Color(0xFF3FB950) else Color(0xFFF0B429),
                modifier = Modifier.weight(1f)
            )
            if (!hasStoragePermissions) {
                OutlinedButton(onClick = onRequestPermissions) {
                    Text("Izinkan")
                }
            }
        }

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

        if (!tunnelStatus.publicUrl.isNullOrBlank()) {
            Surface(
                color = Color(0xFF132A1F),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Public Tunnel URL Aktif",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF3FB950)
                        )
                        Text(
                            text = tunnelStatus.publicUrl,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    }
                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Public Tunnel URL", tunnelStatus.publicUrl))
                        }
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy Public URL", tint = Color(0xFF3FB950))
                    }
                }
            }
        }

        Surface(
            color = Color(0xFF0D1117),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = tunnelStatus.lastLog,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF8B949E),
                modifier = Modifier.padding(10.dp),
                maxLines = 8,
                overflow = TextOverflow.Ellipsis
            )
        }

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

        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MCP Config", mcpConfigJson))
                }
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Copy MCP JSON")
            }
            TextButton(
                onClick = {
                    val skillText = runCatching {
                        context.assets.open("mcp/SKILL.md").bufferedReader().use { it.readText() }
                    }.getOrDefault("")
                    if (skillText.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Blender SKILL.md", skillText))
                    }
                }
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Copy SKILL.md")
            }
        }
    }
}
