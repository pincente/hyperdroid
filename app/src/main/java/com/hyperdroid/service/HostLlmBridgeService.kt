package com.hyperdroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.hyperdroid.MainActivity
import com.hyperdroid.data.PreferencesManager
import com.hyperdroid.llm.HostLlmBridgeServer
import com.hyperdroid.vm.VMEngine
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class HostLlmBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.hyperdroid.action.START_HOST_LLM_BRIDGE"
        const val ACTION_STOP = "com.hyperdroid.action.STOP_HOST_LLM_BRIDGE"

        private const val CHANNEL_ID = "host_llm_bridge"
        private const val NOTIFICATION_ID = 1102
    }

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var bridgeServer: HostLlmBridgeServer
    @Inject lateinit var bridgeServiceManager: HostLlmBridgeServiceManager
    @Inject lateinit var vmEngine: VMEngine

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
            }
            else -> {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Starting host bridge...", "Initializing")
                )
                startBridge()
            }
        }
        return START_STICKY
    }

    private fun startBridge() {
        serviceScope.launch {
            val config = preferencesManager.getHostLlmBridgeConfig()
            if (!config.enabled) {
                stopBridge()
                return@launch
            }

            val result = bridgeServer.start(config)
            if (result.isFailure) {
                bridgeServiceManager.setRunning(false)
                val message = result.exceptionOrNull()?.message ?: "Bridge failed to start"
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Host bridge error", message)
                )
                stopSelf()
                return@launch
            }

            bridgeServiceManager.setRunning(true)
            val hostIp = vmEngine.getHostAvfIp() ?: "unavailable"
            val title = "Host LLM bridge active"
            val text = "$hostIp:${config.port} -> ${config.upstreamUrl}"
            startForeground(NOTIFICATION_ID, buildNotification(title, text))
        }
    }

    private fun stopBridge() {
        bridgeServer.stop()
        bridgeServiceManager.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Host LLM Bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Routes VM inference requests to host-side llama-server"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HostLlmBridgeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    override fun onDestroy() {
        bridgeServiceManager.setRunning(false)
        bridgeServer.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
