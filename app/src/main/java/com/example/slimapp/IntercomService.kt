package com.example.slimapp

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder

/** 前台服务：让界面退到后台后仍能接收消息和语音。 */
class IntercomService : Service() {

    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            ChatHub.release()
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        acquireLocks()
        ChatHub.get(this).start()
        return START_STICKY
    }

    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wanted = if (Build.VERSION.SDK_INT >= 30 && micGranted) {
            playback or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            playback
        }
        // 系统在后台重启服务时不允许带麦克风类型，退回仅播放
        runCatching { startForeground(NOTIFICATION_ID, notification, wanted) }
            .onFailure { runCatching { startForeground(NOTIFICATION_ID, notification, playback) } }
    }

    private fun acquireLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PlainChat:wifi")
                    .apply { setReferenceCounted(false) }
            }
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("PlainChat:multicast").apply { setReferenceCounted(false) }
            }
            wifiLock?.acquire()
            multicastLock?.acquire()
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "局域网聊天与对讲", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exit = PendingIntent.getService(
            this, 1,
            Intent(this, IntercomService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        @Suppress("DEPRECATION")
        return builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText("局域网聊天与对讲运行中")
            .setSmallIcon(R.mipmap.ic_app_icon)
            .setContentIntent(open)
            .addAction(0, "退出", exit)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        runCatching { wifiLock?.release() }
        runCatching { multicastLock?.release() }
        super.onDestroy()
    }

    companion object {
        const val ACTION_EXIT = "com.example.slimapp.EXIT"
        private const val CHANNEL_ID = "plainchat_intercom"
        private const val NOTIFICATION_ID = 1001
    }
}
