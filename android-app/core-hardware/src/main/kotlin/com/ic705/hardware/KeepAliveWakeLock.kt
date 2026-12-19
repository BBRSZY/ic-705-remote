package com.ic705.hardware

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * 熄屏保活唤醒锁与 Wi-Fi 性能锁管理：
 * - `PowerManager.PARTIAL_WAKE_LOCK` 保持 CPU 与射频音频线程在熄屏下不休眠；
 * - `WifiManager.WifiLock` 防止熄屏后无线网卡进入深度省电导致 UDP 心跳与语音丢包。
 */
class KeepAliveWakeLock(context: Context) {
    private val appContext = context.applicationContext
    private val lockGuard = Any()

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    val isHeld: Boolean
        get() = synchronized(lockGuard) {
            cpuWakeLock?.isHeld == true
        }

    fun acquire() {
        synchronized<Unit>(lockGuard) {
            try {
                if (cpuWakeLock == null) {
                    val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    cpuWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (cpuWakeLock?.isHeld == false) {
                    cpuWakeLock?.acquire()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "获取 PARTIAL_WAKE_LOCK 失败: ${t.message}")
            }

            try {
                if (wifiLock == null) {
                    val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, WIFI_LOCK_TAG)?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "获取 WifiLock 失败: ${t.message}")
            }
        }
    }

    fun release() {
        synchronized<Unit>(lockGuard) {
            try {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "释放 WifiLock 失败: ${t.message}")
            }
            wifiLock = null

            try {
                if (cpuWakeLock?.isHeld == true) {
                    cpuWakeLock?.release()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "释放 PARTIAL_WAKE_LOCK 失败: ${t.message}")
            }
            cpuWakeLock = null
        }
    }

    companion object {
        private const val TAG = "KeepAliveWakeLock"
        const val WAKE_LOCK_TAG = "ic705:link_keepalive"
        const val WIFI_LOCK_TAG = "ic705:wifi_keepalive"
    }
}
