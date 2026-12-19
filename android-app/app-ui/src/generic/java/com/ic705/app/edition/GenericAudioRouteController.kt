package com.ic705.app.edition

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * 通用版音频输出路由选项。
 */
enum class AudioOutputRoute(val id: String, val label: String) {
    DEFAULT("default", "系统默认"),
    SPEAKER("speaker", "外放"),
    EARPIECE("earpiece", "听筒");

    companion object {
        fun fromId(id: String?): AudioOutputRoute =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/**
 * 阶段 7B/7C 通用版音频输出路由控制器（收敛在 src/generic/，不修改 core-audio）。
 */
object GenericAudioRouteController {

    private const val PREFS_NAME = "ic705_generic_edition_prefs"
    private const val KEY_AUDIO_ROUTE = "audio_output_route"

    fun loadSavedRoute(context: Context): AudioOutputRoute {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AudioOutputRoute.fromId(prefs.getString(KEY_AUDIO_ROUTE, AudioOutputRoute.DEFAULT.id))
    }

    fun saveRoute(context: Context, route: AudioOutputRoute) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_AUDIO_ROUTE, route.id).apply()
    }

    /**
     * 将选定输出路由应用到系统 [AudioManager]，返回可读的状态摘要用于日志记录。
     */
    fun applyRoute(context: Context, route: AudioOutputRoute): String {
        val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "音频服务不可用，保持${route.label}"

        return try {
            when (route) {
                AudioOutputRoute.DEFAULT -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        audioManager.clearCommunicationDevice()
                    }
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                    audioManager.mode = AudioManager.MODE_NORMAL
                    "音频输出已恢复系统默认"
                }

                AudioOutputRoute.SPEAKER -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        val speaker = audioManager.availableCommunicationDevices
                            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        if (speaker != null) {
                            audioManager.setCommunicationDevice(speaker)
                        } else {
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = true
                        }
                    } else {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = true
                    }
                    "音频输出已切换至外放扬声器"
                }

                AudioOutputRoute.EARPIECE -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        val earpiece = audioManager.availableCommunicationDevices
                            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                        if (earpiece != null) {
                            audioManager.setCommunicationDevice(earpiece)
                        } else {
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = false
                        }
                    } else {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = false
                    }
                    "音频输出已切换至听筒"
                }
            }
        } catch (e: SecurityException) {
            "音频路由切换被系统拒绝：${e.message}"
        } catch (e: IllegalArgumentException) {
            "音频路由设备不支持（${route.label}）：${e.message}"
        }
    }
}
