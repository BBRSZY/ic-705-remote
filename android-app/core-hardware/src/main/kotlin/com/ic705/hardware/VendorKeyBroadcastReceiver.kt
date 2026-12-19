package com.ic705.hardware

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent

/**
 * 接收 DSJ-HECH1A1 系统 `PhoneWindowManager.sendKeyBroadcast` 发出的 `android.intent.action.KEY_EVENT`。
 *
 * 亮屏与熄屏（Dozing）状态下均由系统 uid 1000 发出该广播，内含按下与松开成对 `KeyEvent`。
 */
class VendorKeyBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != HardwarePttBridge.ACTION_VENDOR_KEY_EVENT) return
        val keyEvent = HardwarePttBridge.extractKeyEvent(intent) ?: return
        if (keyEvent.action != KeyEvent.ACTION_DOWN && keyEvent.action != KeyEvent.ACTION_UP) {
            return
        }
        val mapped = PttKeyEvent(
            keyCode = keyEvent.keyCode,
            keyName = KeyEvent.keyCodeToString(keyEvent.keyCode),
            isDown = keyEvent.action == KeyEvent.ACTION_DOWN,
            repeatCount = keyEvent.repeatCount,
            path = PttKeyPath.BROADCAST
        )
        HardwarePttBridge.listener?.onVendorKeyEvent(mapped)
    }
}
