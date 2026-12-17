package com.rayneo.sonicbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * On-demand foreground service that hosts the WSS bridge only while audio is playing
 * or a glasses client is connected, then automatically stops itself after 60s idle.
 */
class MediaBridgeService : Service() {
    private val serverListener: (ServerRuntimeInfo) -> Unit = { info ->
        if (info.running) {
            val status = when {
                info.clientCount > 0 -> "已连接眼镜 ${info.clientCount} 台 · 端口 ${info.port}"
                info.idleCountdownActive -> "无播放且无连接 · 60 秒后自动休眠"
                else -> "按需运行中 · 端口 ${info.port}"
            }
            updateNotification(status)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("正在按需启动 WSS 桥接..."))
        BridgeState.addServerListener(serverListener)

        OnDemandBridgeController.startServerInternal(applicationContext) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_NOT_STICKY ensures Android does NOT restart the service when idle/killed.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BridgeState.removeServerListener(serverListener)
        OnDemandBridgeController.stopServer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Sonic Bridge On-Demand",
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Sonic Bridge（按需运行）")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(content))
    }

    companion object {
        private const val CHANNEL_ID = "sonic_bridge_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, MediaBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MediaBridgeService::class.java))
        }
    }
}
