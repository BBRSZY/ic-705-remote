package com.ic705.app.edition

import com.ic705.app.AppChannelPrimaryDisplay
import com.ic705.app.RadioSessionCoordinator
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditionProfileTest {

    @Test
    fun bodycamProfileMatchesDsjHech1a1Constraints() {
        val profile = EditionProfileProvider.create()

        assertEquals("bodycam", profile.editionId)
        assertFalse(profile.showAppChannelSubline)
        assertEquals(2, profile.menuGridColumns)
        assertEquals(3, profile.menuGridRows)
        assertFalse(profile.layoutPolicy.twoRowSideBySideQuickModules)
        assertFalse(profile.layoutPolicy.compactCenteredMenuGrid)
        assertEquals(2, profile.layoutPolicy.txMeterMinCount)
        assertEquals(3, profile.layoutPolicy.txMeterMaxCount)
        assertFalse(profile.layoutPolicy.useTwoColumnTxMeterGrid)
        assertTrue(profile.layoutPolicy.defaultLowPerformanceMode)
        assertEquals(10, profile.layoutPolicy.defaultScopeFps)
        assertEquals(HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1, profile.pttKeyPolicy.hardwareKeyPolicy)
        assertTrue(profile.pttKeyPolicy.hardwareKeyPolicy.lockPrimaryPttKey)
        assertTrue(profile.pttKeyPolicy.hardwareKeyPolicy.vendorBroadcastEnabled)
        assertFalse(profile.pttKeyPolicy.supportsTouchPttToggleMode)
        assertTrue(profile.quickActionPolicy.showDeviceMicHint)
        assertNotNull(profile.quickActionPolicy.deviceMicHintResId)
        assertTrue(profile.pttKeyPolicy.formatMainHardwareStatus("未触发", false, false).contains("286"))
        assertEquals("按住发射 PTT", profile.pttKeyPolicy.formatTouchPttIdleText(true))
        assertTrue(profile.pttKeyPolicy.formatTouchPttTransmittingText(true, 180).contains("松开停止"))
    }

    @Test
    fun coordinatorSupportsPrimaryPttUnlockLearnAndLockProtection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = RadioSessionCoordinator(
            scope = scope,
            audioEngine = null,
            hardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1
        )
        var savedPrimary: PrimaryPttConfig? = null
        coordinator.onPrimaryPttChanged = { savedPrimary = it }

        // 锁定时禁止录键和清除
        assertFalse(coordinator.toggleLearnPrimaryPtt())
        assertFalse(coordinator.clearPrimaryPtt())

        // 解锁后录入 291
        coordinator.setPrimaryPttLocked(false)
        assertTrue(coordinator.toggleLearnPrimaryPtt())
        assertTrue(coordinator.uiState.value.learningPrimaryPtt)
        assertTrue(
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(291, "KEYCODE_PTT_ALT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )
        )
        assertEquals(291, coordinator.uiState.value.primaryPtt.keyCode)
        assertEquals(291, savedPrimary?.keyCode)
        assertFalse(coordinator.uiState.value.learningPrimaryPtt)
    }

    @Test
    fun bodycamSingleLineAppChannelSwitchesPrimaryAndHidesSubline() {
        val profile = EditionProfileProvider.create()
        assertFalse(profile.showAppChannelSubline)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = RadioSessionCoordinator(
            scope = scope,
            audioEngine = null,
            hardwareKeyPolicy = profile.pttKeyPolicy.hardwareKeyPolicy
        )

        assertEquals(AppChannelPrimaryDisplay.CHANNEL_NAME, coordinator.uiState.value.appChannelPrimaryDisplay)
        val (nameMain, nameBanner) = AppChannelPrimaryDisplay.formatMainDisplay(
            groupName = "本地中继",
            channelName = "白云",
            formattedFreq = "439.350.000 MHz",
            extraTag = " · DUP- TONE",
            mode = coordinator.uiState.value.appChannelPrimaryDisplay,
            showSubline = profile.showAppChannelSubline
        )
        assertEquals("白云", nameMain)
        assertEquals(null, nameBanner)

        coordinator.toggleAppChannelPrimaryDisplay()
        assertEquals(AppChannelPrimaryDisplay.FREQUENCY, coordinator.uiState.value.appChannelPrimaryDisplay)
        val (freqMain, freqBanner) = AppChannelPrimaryDisplay.formatMainDisplay(
            groupName = "本地中继",
            channelName = "白云",
            formattedFreq = "439.350.000 MHz",
            extraTag = " · DUP- TONE",
            mode = coordinator.uiState.value.appChannelPrimaryDisplay,
            showSubline = profile.showAppChannelSubline
        )
        assertEquals("439.350.000 MHz", freqMain)
        assertEquals(null, freqBanner)
    }
}
