package com.ic705.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ic705.hardware.HardwarePttBridge
import com.ic705.hardware.KeepAliveWakeLock
import com.ic705.hardware.VendorKeyBroadcastReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 前台保活服务：在电台连接期间保持进程与射频/音频链路活跃。
 *
 * 兼容 Android 7.1.2 (API 25) 至 Android 14+：
 *  - 使用 NotificationCompat.Builder 统一处理 API 25 无渠道与 API 26+ 通知渠道；
 *  - 若 startForeground 失败，绝不静默假装成功，而是通过 [startupError] 通知界面
 *    明确提示用户“后台保活启动失败，切后台可能断联”并停止本服务；
 *  - 阶段 5 接管：CPU/Wi-Fi 唤醒锁、厂商 PTT 广播动态注册。
 */
class LinkKeepAliveService : Service() {

    private var wakeLock: KeepAliveWakeLock? = null
    private var vendorKeyReceiver: VendorKeyBroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        _startupError.value = null
        createChannelIfNeeded()

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.keepalive_title))
            .setContentText(getString(R.string.keepalive_text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val startedOk = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                val types = if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                startForeground(NOTIFICATION_ID, notification, types)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            reportStartupFailure(e)
            false
        } catch (e: IllegalStateException) {
            reportStartupFailure(e)
            false
        }

        if (!startedOk) {
            return START_NOT_STICKY
        }

        ensureHardwareMonitors()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从后台最近任务划掉 App 时，先同步触发链路注销（发送 TOKEN_REMOVE + DISCONNECT），再清理锁与接收器
        onTaskRemovedCallback?.invoke()
        cleanupHardwareMonitors()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        cleanupHardwareMonitors()
        super.onDestroy()
    }

    private fun ensureHardwareMonitors() {
        val lock = wakeLock ?: KeepAliveWakeLock(this).also { wakeLock = it }
        lock.acquire()
        _wakeLockHeld.value = lock.isHeld

        if (vendorKeyReceiver == null) {
            val receiver = VendorKeyBroadcastReceiver()
            val filter = IntentFilter(HardwarePttBridge.ACTION_VENDOR_KEY_EVENT)
            try {
                ContextCompat.registerReceiver(
                    this,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                vendorKeyReceiver = receiver
            } catch (t: Throwable) {
                Log.w(TAG, "动态注册 PTT 广播失败: ${t.message}")
            }
        }
    }

    private fun cleanupHardwareMonitors() {
        wakeLock?.release()
        _wakeLockHeld.value = false

        vendorKeyReceiver?.let { receiver ->
            try {
                unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // 未注册或已注销
            }
        }
        vendorKeyReceiver = null
    }

    private fun reportStartupFailure(e: Exception) {
        val msg = "后台保活启动失败（${e.javaClass.simpleName}），切后台可能断联"
        Log.e(TAG, "$msg: ${e.message}", e)
        _startupError.value = msg
        cleanupHardwareMonitors()
        stopSelf()
    }

    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.keepalive_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "LinkKeepAliveService"
        private const val CHANNEL_ID = "link_keepalive"
        private const val NOTIFICATION_ID = 1001

        private val _startupError = MutableStateFlow<String?>(null)
        val startupError: StateFlow<String?> = _startupError.asStateFlow()

        private val _wakeLockHeld = MutableStateFlow(false)
        val wakeLockHeld: StateFlow<Boolean> = _wakeLockHeld.asStateFlow()

        @Volatile
        var onTaskRemovedCallback: (() -> Unit)? = null

        fun reportClientSideFailure(reason: String) {
            _startupError.value = "后台保活启动失败（$reason），切后台可能断联"
        }

        fun clearError() {
            _startupError.value = null
        }
    }
}
