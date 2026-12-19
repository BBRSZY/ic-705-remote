package com.ic705.app.edition

import com.ic705.app.RadioSessionCoordinator
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BodycamR2GlobalKeyTest {

    private fun buildInputEvent64(type: Int, code: Int, value: Int): ByteArray =
        ByteBuffer.allocate(LinuxInputEventParser.INPUT_EVENT_BYTES_64)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putLong(0, 12345L)
                putLong(8, 67890L)
                putShort(16, type.toShort())
                putShort(18, code.toShort())
                putInt(20, value)
            }
            .array()

    @Test
    fun parserHandles64BitInputEventsAndFiltersNoise() {
        val down = LinuxInputEventParser.parse64BitEvent(buildInputEvent64(1, 248, 1))
        assertNotNull(down)
        assertEquals(248, down!!.code)
        assertTrue(down.isDown)

        val up = LinuxInputEventParser.parse64BitEvent(buildInputEvent64(1, 156, 0))
        assertNotNull(up)
        assertEquals(156, up!!.code)
        assertFalse(up.isDown)

        assertNull(LinuxInputEventParser.parse64BitEvent(buildInputEvent64(1, 156, 2)))
        assertNull(LinuxInputEventParser.parse64BitEvent(buildInputEvent64(0, 0, 0)))
        assertNull(LinuxInputEventParser.parse64BitEvent(buildInputEvent64(4, 4, 5)))
        assertNull(LinuxInputEventParser.parse64BitEvent(ByteArray(12)))
    }

    @Test
    fun recordFnAndComboSlotsSupportKey130SosAndDeduplication() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = RadioSessionCoordinator(
            scope = scope,
            audioEngine = null,
            hardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1
        )
        val logs = mutableListOf<String>()
        scope.launch { coordinator.logs.collect { logs += it } }

        var now = 1_000L
        val learnedMaps = mutableListOf<LearnedKernelMapping>()
        lateinit var ctrl: BodycamGlobalKeyController
        ctrl = BodycamGlobalKeyController(
            coordinator = coordinator,
            dispatchMain = { it() },
            clockMs = { now },
            suBinary = "nonexistent_su_for_test",
            onKernelMappingLearned = { learnedMaps += it }
        )
        coordinator.onHardwareKeyIntercept = { ctrl.interceptAndroidKeyEvent(it) }
        ctrl.restore(
            enabled = true,
            fnConfig = BodycamFnKeyConfig(),
            slots = listOf(BodycamComboSlotConfig(1, action = CustomKeyAction.TOGGLE_PREAMP))
        )

        // 1. 录 Fn 键：禁止录入主 PTT(286) 与系统电源键(26)
        assertTrue(ctrl.toggleLearnFnKey())
        assertTrue(ctrl.uiState.value.learningFnKey)
        assertFalse(
            ctrl.interceptAndroidKeyEvent(
                PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            )
        )
        assertTrue(ctrl.interceptAndroidKeyEvent(PttKeyEvent(26, "KEYCODE_POWER", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)))
        assertTrue(ctrl.uiState.value.learningFnKey)

        // 2. 录制侧键 KEYCODE_MEDIA_RECORD(130) 作为 Fn 键，同时验证动态内核关联 (event1, 167 -> 130)
        now = 1_100L
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = true))
        assertTrue(ctrl.toggleLearnFnKey())
        now = 1_200L
        assertTrue(
            ctrl.interceptAndroidKeyEvent(
                PttKeyEvent(130, "KEYCODE_MEDIA_RECORD", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            )
        )
        assertFalse(ctrl.uiState.value.learningFnKey)
        assertEquals(130, ctrl.uiState.value.fnKey.keyCode)
        assertEquals("KEYCODE_MEDIA_RECORD", ctrl.uiState.value.fnKey.keyName)
        assertTrue(learnedMaps.any { it.linuxCode == 167 && it.androidKeyCode == 130 })

        // 3. 录组合 1 目标键：不能录当前 Fn(130)，成功录为 SOS(9001)
        assertTrue(ctrl.toggleLearnComboSlot(1))
        assertTrue(
            ctrl.interceptAndroidKeyEvent(
                PttKeyEvent(130, "KEYCODE_MEDIA_RECORD", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            )
        )
        assertEquals(1, ctrl.uiState.value.learningComboSlot)
        ctrl.onKernelInputEvent(
            BodycamPhysicalKey.EVENT_MATRIX_KEYPAD,
            KernelKeyEvent(1, BodycamPhysicalKey.SOS.linuxCode, isDown = true)
        )
        assertNull(ctrl.uiState.value.learningComboSlot)
        assertEquals(BodycamPhysicalKey.SOS.androidKeyCode, ctrl.uiState.value.comboSlots[0].keyCode)

        // 4. 组合触发验证：按住 Fn(130) + SOS -> 触发组合 1 (TOGGLE_PREAMP)
        coordinator.restoreCustomSlots(
            listOf(CustomSlotConfig(1, 130, "KEYCODE_MEDIA_RECORD", CustomKeyAction.CYCLE_MODE))
        )
        now = 2_000L
        logs.clear()
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = true))
        ctrl.onKernelInputEvent(
            BodycamPhysicalKey.EVENT_MATRIX_KEYPAD,
            KernelKeyEvent(1, BodycamPhysicalKey.SOS.linuxCode, isDown = true)
        )
        assertTrue(logs.any { it.contains("[R2组合键]") && it.contains("PRE") })
        assertFalse(logs.any { it.contains("[通道1]") })
        ctrl.onKernelInputEvent(
            BodycamPhysicalKey.EVENT_MATRIX_KEYPAD,
            KernelKeyEvent(1, BodycamPhysicalKey.SOS.linuxCode, isDown = false)
        )
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = false))

        // 5. 单独短按 Fn(130)（不按 SOS），松开时补发通道 1 的 CYCLE_MODE
        now = 3_000L
        logs.clear()
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = true))
        assertFalse(logs.any { it.contains("[通道1]") })
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = false))
        assertTrue(logs.any { it.contains("[通道1]") && it.contains("130") && it.contains("模式") })

        // 6. 100ms 跨路径防重：刚才 167 内核刚处理完松开，50ms 后 Android 广播又送来 130 UP，必须被拦截
        now = 3_050L
        assertTrue(
            ctrl.interceptAndroidKeyEvent(
                PttKeyEvent(130, "KEYCODE_MEDIA_RECORD", isDown = false, repeatCount = 0, path = PttKeyPath.BROADCAST)
            )
        )

        // 7. 真实接线防递归验证：经过 coordinator.onHardwareKeyEvent 走 Android 路径单按 Fn(130) 并松开，绝不发生无限递归
        now = 4_000L
        logs.clear()
        assertTrue(
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(130, "KEYCODE_MEDIA_RECORD", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertTrue(
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(130, "KEYCODE_MEDIA_RECORD", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertTrue(logs.any { it.contains("[通道1]") && it.contains("130") && it.contains("模式") })

        // 8. 三路并发去重验证：按住 Fn(130) 后，SOS(284) 依次从 内核 + 前台 + 厂商广播 在 80ms 内到达，只能触发 1 次 [R2组合键]
        now = 5_000L
        logs.clear()
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, 167, isDown = true))
        now = 5_020L
        ctrl.onKernelInputEvent(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, KernelKeyEvent(1, BodycamPhysicalKey.SOS.linuxCode, isDown = true))
        now = 5_050L
        assertTrue(
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(BodycamPhysicalKey.SOS.androidKeyCode, "KEYCODE_SOS", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        now = 5_080L
        assertTrue(
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(BodycamPhysicalKey.SOS.androidKeyCode, "KEYCODE_SOS", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            )
        )
        assertEquals(1, logs.count { it.contains("[R2组合键]") })

        ctrl.stopReaders()
        scope.cancel()
    }
}
