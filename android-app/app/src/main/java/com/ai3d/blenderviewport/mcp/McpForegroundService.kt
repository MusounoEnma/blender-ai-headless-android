package com.ai3d.blenderviewport.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ai3d.blenderviewport.engine.BlenderEngine
import com.ai3d.blenderviewport.model.McpExecutionEvent
import com.ai3d.blenderviewport.model.TunnelConfig
import com.ai3d.blenderviewport.tunnel.CloudflareTunnelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Keeps the local MCP HTTP server and Cloudflare Tunnel running reliably in the background
 * so external AI clients can control headless Blender even while the app is backgrounded.
 */
class McpForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): McpForegroundService = this@McpForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    lateinit var engine: BlenderEngine
        private set
    lateinit var mcpServer: McpServer
        private set
    lateinit var tunnelManager: CloudflareTunnelManager
        private set

    private val _viewportEvents = MutableSharedFlow<McpExecutionEvent>(extraBufferCapacity = 16)
    val viewportEvents: SharedFlow<McpExecutionEvent> = _viewportEvents

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        engine = BlenderEngine(applicationContext)
        mcpServer = McpServer(engine) { event ->
            _viewportEvents.tryEmit(event)
        }
        tunnelManager = CloudflareTunnelManager(applicationContext)
        startForeground(NOTIFICATION_ID, buildNotification("MCP Server ready on :8765"))
    }

    fun startMcpAndOptionalTunnel(config: TunnelConfig, startTunnel: Boolean) {
        mcpServer.start(serviceScope, config.mcpPort, config.mcpBearerToken)
        if (startTunnel) {
            tunnelManager.start(serviceScope, config)
            updateNotification("MCP :${config.mcpPort} + Cloudflare Tunnel active")
        } else {
            tunnelManager.stop()
            updateNotification("MCP Server active on 127.0.0.1:${config.mcpPort}")
        }
    }

    fun stopTunnelOnly() {
        tunnelManager.stop()
        updateNotification("MCP Server active (Tunnel stopped)")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        tunnelManager.stop()
        mcpServer.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Blender MCP & Tunnel",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Blender AI Viewport")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "blender_mcp_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
