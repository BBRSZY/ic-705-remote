package com.ic705.hardware

import android.content.Intent
import android.os.Build
import android.view.KeyEvent

/**
 * 进程内实体按键事件桥：连接静态/动态广播接收器与会话协调器。
 */
object HardwarePttBridge {
    const val ACTION_VENDOR_KEY_EVENT = "android.intent.action.KEY_EVENT"
    const val EXTRA_VENDOR_KEY_EVENT = "android.intent.extra.KEY_EVENT"

    interface Listener {
        fun onVendorKeyEvent(event: PttKeyEvent)
    }

    @Volatile
    var listener: Listener? = null

    fun extractKeyEvent(intent: Intent?): KeyEvent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_VENDOR_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_VENDOR_KEY_EVENT)
        }
    }
}
