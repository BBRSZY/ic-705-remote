package com.ic705.app

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Android 10+（API >= 29）媒体内录投影持有与 Android 14/15 合规前台服务：
 * 1. 先以 FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION 启动前台服务；
 * 2. 在 startForeground 完成后再调用 MediaProjectionManager.getMediaProjection(resultCode, data)；
 * 3. 注册 MediaProjection.Callback.onStop()，系统回收权限时立即释放资源并自动回退至麦克风模式。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaProjectionBridgeService : Service() {

    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannelIfNeeded()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("IC-705 应用音频桥接")
            .setContentText("正在持有媒体内录授权（仅在发射期间采集）")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            clearPendingConsent()
            onProjectionRevoked?.invoke("媒体内录前台服务启动失败：${t.message}")
            stopSelf()
            false
        }
        if (!started) return START_NOT_STICKY

        val consent = consumePendingConsent()
        if (consent == null) {
            if (activeProjection == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            return START_NOT_STICKY
        }

        val (resultCode, data) = consent
        try {
            releaseActiveProjectionOnly()
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, data)
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    releaseActiveProjectionOnly()
                    onProjectionRevoked?.invoke("媒体内录授权已被系统停止，已自动切回麦克风")
                    stopSelf()
                }
            }
            projection.registerCallback(cb, Handler(Looper.getMainLooper()))
            activeProjection = projection
            projectionCallback = cb
            currentProjection = projection
            onProjectionReady?.invoke()
        } catch (t: Throwable) {
            releaseActiveProjectionOnly()
            onProjectionRevoked?.invoke("获取媒体内录授权失败：${t.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseActiveProjectionOnly()
        super.onDestroy()
    }

    private fun releaseActiveProjectionOnly() {
        val proj = activeProjection
        val cb = projectionCallback
        activeProjection = null
        projectionCallback = null
        if (currentProjection === proj) {
            currentProjection = null
        }
        if (proj != null) {
            if (cb != null) {
                try {
                    proj.unregisterCallback(cb)
                } catch (_: Throwable) {}
            }
            try {
                proj.stop()
            } catch (_: Throwable) {}
        }
    }

    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "应用音频桥接",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "ic705_media_projection"
        private const val NOTIFICATION_ID = 706

        @Volatile
        var currentProjection: MediaProjection? = null
            private set

        @Volatile
        private var pendingResultCode: Int = Activity.RESULT_CANCELED

        @Volatile
        private var pendingData: Intent? = null

        var onProjectionReady: (() -> Unit)? = null
        var onProjectionRevoked: ((String) -> Unit)? = null

        fun startWithConsent(context: Context, resultCode: Int, data: Intent) {
            pendingResultCode = resultCode
            pendingData = data
            val intent = Intent(context.applicationContext, MediaProjectionBridgeService::class.java)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stopBridge(context: Context) {
            clearPendingConsent()
            currentProjection = null
            context.applicationContext.stopService(
                Intent(context.applicationContext, MediaProjectionBridgeService::class.java)
            )
        }

        private fun consumePendingConsent(): Pair<Int, Intent>? {
            val code = pendingResultCode
            val data = pendingData
            pendingResultCode = Activity.RESULT_CANCELED
            pendingData = null
            return if (code == Activity.RESULT_OK && data != null) code to data else null
        }

        private fun clearPendingConsent() {
            pendingResultCode = Activity.RESULT_CANCELED
            pendingData = null
        }
    }
}
