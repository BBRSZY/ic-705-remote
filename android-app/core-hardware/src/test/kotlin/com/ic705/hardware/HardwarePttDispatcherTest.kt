package com.ic705.hardware

import com.ic705.protocol.state.PttSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwarePttDispatcherTest {

    @Test
    fun primaryPttIsLockedToKeycodePttAndDeduplicatesPaths() {
        var now = 1_000L
        val dispatcher = HardwarePttDispatcher(clock = { now })

        val down = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
        )
        assertTrue(down is PttDispatchOutcome.TriggerPressed)
        assertEquals(PttSource.BROADCAST, (down as PttDispatchOutcome.TriggerPressed).source)
        assertTrue(dispatcher.isHardwarePressed)

        // 前台重复按下 + 长按 repeat 均应消费去重，不得二次起发
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 2, path = PttKeyPath.FOREGROUND_KEY)
            )
        )

        val up = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(up is PttDispatchOutcome.TriggerReleased)
        assertFalse(dispatcher.isHardwarePressed)
    }

    @Test
    fun slotLearningRejectsPrimaryPttSystemKeysAndDuplicateSlotKeys() {
        val dispatcher = HardwarePttDispatcher()
        dispatcher.startLearningSlot(1)

        // 拒绝主 PTT 键 286 / KEYCODE_PTT
        val pttRejected = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(pttRejected is PttDispatchOutcome.SlotLearnRejected)
        assertEquals(1, dispatcher.learningSlot)

        // 拒绝系统键 BACK / POWER
        val sysRejected = dispatcher.onKeyEvent(
            PttKeyEvent(4, "KEYCODE_BACK", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(sysRejected is PttDispatchOutcome.SlotLearnRejected)

        // 成功录下侧键 212 (CAMERA) 到通道 1
        val learned1 = dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned1 is PttDispatchOutcome.SlotLearned)
        assertNull(dispatcher.learningSlot)

        // 通道 2 试图录同一个 212 必须被拒绝防冲突
        dispatcher.startLearningSlot(2)
        val dupRejected = dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(dupRejected is PttDispatchOutcome.SlotLearnRejected)

        // 清空通道 1 后，通道 2 即可绑定 212
        dispatcher.clearSlot(1)
        val learned2 = dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned2 is PttDispatchOutcome.SlotLearned)
    }

    @Test
    fun singleTapActionIgnoresRepeatsAndDeduplicatesDualPaths() {
        var now = 1_000L
        val dispatcher = HardwarePttDispatcher(clock = { now })
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(1, keyCode = 156, keyName = "KEYCODE_DVR", action = CustomKeyAction.TOGGLE_NR))
        )

        val first = dispatcher.onKeyEvent(
            PttKeyEvent(156, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
        )
        assertTrue(first is PttDispatchOutcome.CustomActionTriggered)
        assertEquals(CustomKeyAction.TOGGLE_NR, (first as PttDispatchOutcome.CustomActionTriggered).action)

        // 另一路径到达与长按 repeat 都必须忽略执行但消费事件
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(156, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(156, "KEYCODE_DVR", isDown = true, repeatCount = 1, path = PttKeyPath.FOREGROUND_KEY)
            )
        )

        // 松开释放
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(156, "KEYCODE_DVR", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
    }

    @Test
    fun freqStepHoldRepeatIsThrottledViaBothRepeatCountAndTicker() {
        var now = 1_000L
        val dispatcher = HardwarePttDispatcher(clock = { now }, repeatIntervalMs = 200L, holdStartDelayMs = 350L)
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(2, keyCode = 212, keyName = "KEYCODE_CAMERA", action = CustomKeyAction.FREQ_UP))
        )

        // 首次按下立即触发
        val down = dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY),
            now
        )
        assertTrue(down is PttDispatchOutcome.CustomActionTriggered)
        assertFalse((down as PttDispatchOutcome.CustomActionTriggered).isRepeat)

        // 100ms 时的系统 repeatCount=1 未满 200ms 节流间隔 -> 拦截
        now = 1_100L
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 1, path = PttKeyPath.FOREGROUND_KEY),
                now
            )
        )

        // 250ms 时满 200ms -> 放行一次连发
        now = 1_250L
        val rep1 = dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 2, path = PttKeyPath.FOREGROUND_KEY),
            now
        )
        assertTrue(rep1 is PttDispatchOutcome.CustomActionTriggered)
        assertTrue((rep1 as PttDispatchOutcome.CustomActionTriggered).isRepeat)

        // 仅发单次 DOWN/UP 的厂商键，在按住超过 holdStartDelay + interval 后由 tickRepeats 产出连发
        now = 1_460L
        val tickRep = dispatcher.tickRepeats(now)
        assertEquals(1, tickRep.size)
        assertEquals(CustomKeyAction.FREQ_UP, tickRep[0].action)

        // 松开后停止连发
        dispatcher.onKeyEvent(
            PttKeyEvent(212, "KEYCODE_CAMERA", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY),
            now
        )
        now = 2_000L
        assertTrue(dispatcher.tickRepeats(now).isEmpty())
    }

    @Test
    fun restoreSlotsSanitizesPrimaryPttKeyConflict() {
        val dispatcher = HardwarePttDispatcher()
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(1, keyCode = 286, keyName = "KEYCODE_PTT", action = CustomKeyAction.FREQ_UP))
        )
        val slot1 = dispatcher.getSlotConfigs().first { it.slotIndex == 1 }
        assertNull(slot1.keyCode)
    }

    @Test
    fun genericPolicyIgnoresVendorBroadcastAndDoesNotLock286() {
        val dispatcher = HardwarePttDispatcher(keyPolicy = HardwareKeyPolicy.GENERIC_ANDROID)

        // 通用版禁用厂商广播：收到 BROADCAST 路径事件直接忽略
        val bcOutcome = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
        )
        assertEquals(PttDispatchOutcome.Ignored, bcOutcome)

        // 通用版不锁定 286 作为主 PTT：前台 286 不触发主 PTT，且允许录入自定义槽位
        val fgOutcome = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertEquals(PttDispatchOutcome.Ignored, fgOutcome)

        dispatcher.startLearningSlot(1)
        val learned = dispatcher.onKeyEvent(
            PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned is PttDispatchOutcome.SlotLearned)
    }

    @Test
    fun customPttHoldActionDispatchesPressAndRelease() {
        val dispatcher = HardwarePttDispatcher(keyPolicy = HardwareKeyPolicy.GENERIC_ANDROID)
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(1, keyCode = 24, keyName = "KEYCODE_VOLUME_UP", action = CustomKeyAction.PTT_HOLD))
        )

        val press = dispatcher.onKeyEvent(
            PttKeyEvent(24, "KEYCODE_VOLUME_UP", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(press is PttDispatchOutcome.TriggerPressed)
        assertEquals(PttSource.HARDWARE_KEY, (press as PttDispatchOutcome.TriggerPressed).source)
        assertTrue(dispatcher.isHardwarePressed)

        // 按住重复不二次触发
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(24, "KEYCODE_VOLUME_UP", isDown = true, repeatCount = 1, path = PttKeyPath.FOREGROUND_KEY)
            )
        )

        val release = dispatcher.onKeyEvent(
            PttKeyEvent(24, "KEYCODE_VOLUME_UP", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(release is PttDispatchOutcome.TriggerReleased)
        assertFalse(dispatcher.isHardwarePressed)
    }

    @Test
    fun customPttToggleActionLatchesOnPressAndReleasesOnSecondPress() {
        val dispatcher = HardwarePttDispatcher(keyPolicy = HardwareKeyPolicy.GENERIC_ANDROID)
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(2, keyCode = 79, keyName = "KEYCODE_HEADSETHOOK", action = CustomKeyAction.PTT_TOGGLE))
        )

        // 第一次按下锁定发射
        val firstDown = dispatcher.onKeyEvent(
            PttKeyEvent(79, "KEYCODE_HEADSETHOOK", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(firstDown is PttDispatchOutcome.TriggerPressed)
        assertTrue(dispatcher.isHardwarePressed)

        // 第一次松开保持锁定发射
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(79, "KEYCODE_HEADSETHOOK", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertTrue(dispatcher.isHardwarePressed)

        // 第二次按下释放停发
        val secondDown = dispatcher.onKeyEvent(
            PttKeyEvent(79, "KEYCODE_HEADSETHOOK", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(secondDown is PttDispatchOutcome.TriggerReleased)
        assertFalse(dispatcher.isHardwarePressed)

        // 第二次松开静默消费
        assertEquals(
            PttDispatchOutcome.ConsumedNoAction,
            dispatcher.onKeyEvent(
                PttKeyEvent(79, "KEYCODE_HEADSETHOOK", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )

        // 再次锁定后 resetPressedState 应安全复位
        assertTrue(
            dispatcher.onKeyEvent(
                PttKeyEvent(79, "KEYCODE_HEADSETHOOK", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            ) is PttDispatchOutcome.TriggerPressed
        )
        assertTrue(dispatcher.isHardwarePressed)
        dispatcher.resetPressedState()
        assertFalse(dispatcher.isHardwarePressed)
    }

    @Test
    fun memoryChannelUpAndDownActionsBindAndDispatchCleanly() {
        val dispatcher = HardwarePttDispatcher(keyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1)
        dispatcher.startLearningSlot(1)
        val learned1 = dispatcher.onKeyEvent(
            PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned1 is PttDispatchOutcome.SlotLearned)
        dispatcher.setSlotAction(1, CustomKeyAction.MEMORY_CH_UP)

        dispatcher.startLearningSlot(2)
        val learned2 = dispatcher.onKeyEvent(
            PttKeyEvent(27, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned2 is PttDispatchOutcome.SlotLearned)
        dispatcher.setSlotAction(2, CustomKeyAction.MEMORY_CH_DOWN)

        val upOutcome = dispatcher.onKeyEvent(
            PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(upOutcome is PttDispatchOutcome.CustomActionTriggered)
        assertEquals(CustomKeyAction.MEMORY_CH_UP, (upOutcome as PttDispatchOutcome.CustomActionTriggered).action)

        val downOutcome = dispatcher.onKeyEvent(
            PttKeyEvent(27, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(downOutcome is PttDispatchOutcome.CustomActionTriggered)
        assertEquals(CustomKeyAction.MEMORY_CH_DOWN, (downOutcome as PttDispatchOutcome.CustomActionTriggered).action)

        dispatcher.startLearningSlot(3)
        assertTrue(
            dispatcher.onKeyEvent(
                PttKeyEvent(89, "KEYCODE_MEDIA_REWIND", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            ) is PttDispatchOutcome.SlotLearned
        )
        dispatcher.setSlotAction(3, CustomKeyAction.TOGGLE_VFO_MEMORY)
        val toggleOutcome = dispatcher.onKeyEvent(
            PttKeyEvent(89, "KEYCODE_MEDIA_REWIND", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
        )
        assertTrue(toggleOutcome is PttDispatchOutcome.CustomActionTriggered)
        dispatcher.startLearningSlot(4)
        assertTrue(
            dispatcher.onKeyEvent(
                PttKeyEvent(131, "KEYCODE_F1", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            ) is PttDispatchOutcome.SlotLearned
        )
        dispatcher.setSlotAction(4, CustomKeyAction.TOGGLE_RX_MUTE)
        val slot4Outcome = dispatcher.onKeyEvent(
            PttKeyEvent(131, "KEYCODE_F1", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(slot4Outcome is PttDispatchOutcome.CustomActionTriggered)
        assertEquals(4, (slot4Outcome as PttDispatchOutcome.CustomActionTriggered).slotIndex)
        assertEquals(CustomKeyAction.TOGGLE_RX_MUTE, slot4Outcome.action)
    }

    @Test
    fun primaryPttSupportsDynamicLearningLockingClearingAndConflictResolution() {
        val dispatcher = HardwarePttDispatcher(keyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1)
        // 默认 286 且已锁定：锁定时禁止启动录键或清除
        assertEquals(286, dispatcher.getPrimaryPttConfig().keyCode)
        assertTrue(dispatcher.getPrimaryPttConfig().locked)
        assertFalse(dispatcher.startLearningPrimaryPtt())
        assertNull(dispatcher.clearPrimaryPtt())

        // 通道 4 先绑定 290
        dispatcher.restoreSlots(
            listOf(CustomSlotConfig(4, keyCode = 290, keyName = "KEYCODE_CUSTOM_PTT", action = CustomKeyAction.TOGGLE_NR))
        )

        // 解锁后允许重新检测绑定主 PTT 为 290，并自动清除通道 4 冲突键
        dispatcher.setPrimaryPttLocked(false)
        assertTrue(dispatcher.startLearningPrimaryPtt())
        assertTrue(dispatcher.learningPrimaryPtt)

        val learned = dispatcher.onKeyEvent(
            PttKeyEvent(290, "KEYCODE_CUSTOM_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(learned is PttDispatchOutcome.PrimaryPttLearned)
        val pttLearned = learned as PttDispatchOutcome.PrimaryPttLearned
        assertEquals(290, pttLearned.config.keyCode)
        assertEquals(listOf(4), pttLearned.clearedSlotIndices)
        assertFalse(dispatcher.learningPrimaryPtt)
        assertNull(dispatcher.getSlotConfigs().first { it.slotIndex == 4 }.keyCode)

        // 新绑定的 290 驱动主 PTT，旧 286 不再误触发主 PTT
        assertEquals(
            PttDispatchOutcome.Ignored,
            dispatcher.onKeyEvent(
                PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        val down290 = dispatcher.onKeyEvent(
            PttKeyEvent(290, "KEYCODE_CUSTOM_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(down290 is PttDispatchOutcome.TriggerPressed)
        val up290 = dispatcher.onKeyEvent(
            PttKeyEvent(290, "KEYCODE_CUSTOM_PTT", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(up290 is PttDispatchOutcome.TriggerReleased)

        // 重新锁定后，通道 1 试图抢占 290 必须被拒绝
        dispatcher.setPrimaryPttLocked(true)
        dispatcher.startLearningSlot(1)
        val hijacked = dispatcher.onKeyEvent(
            PttKeyEvent(290, "KEYCODE_CUSTOM_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(hijacked is PttDispatchOutcome.SlotLearnRejected)

        // 解锁并清除主 PTT 后，290 可自由录入通道 1
        dispatcher.setPrimaryPttLocked(false)
        val cleared = dispatcher.clearPrimaryPtt()
        assertEquals(null, cleared?.keyCode)
        val slot1Learned = dispatcher.onKeyEvent(
            PttKeyEvent(290, "KEYCODE_CUSTOM_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
        )
        assertTrue(slot1Learned is PttDispatchOutcome.SlotLearned)
    }

    @Test
    fun allCustomKeyActionsExceptNoneAppearExactlyOnceInCategoryMapping() {
        val allMapped = CustomKeyActionCategory.entries.flatMap { it.actions }
        val expected = CustomKeyAction.entries.filter { it != CustomKeyAction.NONE }

        assertFalse("NONE 不应出现在子菜单分类中", CustomKeyAction.NONE in allMapped)
        assertEquals("分类总数应与非 NONE 枚举数严格一致（无遗漏、无重复）", expected.size, allMapped.size)
        assertEquals(expected.toSet(), allMapped.toSet())
        for (action in expected) {
            assertEquals("枚举 $action 必须恰好出现一次", 1, allMapped.count { it == action })
        }

        // 校验 T1-T6 语音发射枚举与序列化往返
        for (slotIdx in 1..6) {
            val action = CustomKeyAction.fromTxAudioSlotIndex(slotIdx)
            assertEquals("tx_audio_slot_$slotIdx", action?.id)
            assertEquals(slotIdx, action?.txAudioSlotIndexOrNull())
            assertEquals(action, CustomKeyAction.fromId("tx_audio_slot_$slotIdx"))
        }
    }
}
