package com.ic705.app.edition

import com.ic705.app.AppChannelPrimaryDisplay
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.MemoryChannelInfo
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditionProfileTest {

    @Test
    fun genericProfileDecouplesBodycamSpecifics() {
        val profile = EditionProfileProvider.create()

        assertEquals("generic", profile.editionId)
        assertTrue(profile.showAppChannelSubline)
        assertEquals(3, profile.menuGridColumns)
        assertEquals(3, profile.menuGridRows)
        assertTrue(profile.layoutPolicy.defaultModuleVisibility.showMeters)
        assertTrue(profile.layoutPolicy.twoRowSideBySideQuickModules)
        assertFalse(profile.layoutPolicy.compactCenteredMenuGrid)
        assertEquals(1, profile.layoutPolicy.txMeterMinCount)
        assertEquals(6, profile.layoutPolicy.txMeterMaxCount)
        assertTrue(profile.layoutPolicy.useTwoColumnTxMeterGrid)
        assertFalse(profile.supportsBluetoothVoice)
        assertFalse(profile.supportsBluetoothLocalFileTx)
        assertFalse(profile.layoutPolicy.defaultLowPerformanceMode)
        assertEquals(20, profile.layoutPolicy.defaultScopeFps)
        assertEquals(HardwareKeyPolicy.GENERIC_ANDROID, profile.pttKeyPolicy.hardwareKeyPolicy)
        assertNull(profile.pttKeyPolicy.hardwareKeyPolicy.primaryPttKeyCode)
        assertTrue(profile.pttKeyPolicy.hardwareKeyPolicy.lockPrimaryPttKey)
        assertFalse(profile.pttKeyPolicy.hardwareKeyPolicy.vendorBroadcastEnabled)
        assertTrue(profile.pttKeyPolicy.supportsTouchPttToggleMode)
        assertFalse(profile.quickActionPolicy.showDeviceMicHint)
        assertNull(profile.quickActionPolicy.deviceMicHintResId)
        assertFalse(profile.pttKeyPolicy.formatMainHardwareStatus("未触发", false, false).contains("286"))
        assertFalse(profile.quickActionPolicy.micProbeFailureDetail.contains("DSJ-HECH1A1"))
    }

    @Test
    fun genericProfileFormatsTouchPttTextsForHoldAndToggleModes() {
        val pttPolicy = EditionProfileProvider.create().pttKeyPolicy

        assertEquals("按住发射 PTT", pttPolicy.formatTouchPttIdleText(toggleMode = false))
        assertEquals("点按锁定发射 PTT", pttPolicy.formatTouchPttIdleText(toggleMode = true))
        assertEquals(
            "发射中（松开停止） TOT 120s",
            pttPolicy.formatTouchPttTransmittingText(toggleMode = false, totRemainingSec = 120)
        )
        assertEquals(
            "发射中（再按停止） TOT 95s",
            pttPolicy.formatTouchPttTransmittingText(toggleMode = true, totRemainingSec = 95)
        )
    }

    @Test
    fun windowInsetsPaddingDoesNotAccumulateOnRepeatedCallbacks() {
        val base = ViewPadding(left = 8, top = 4, right = 8, bottom = 6)

        val first = GenericWindowInsetsHelper.computeSafePadding(
            base = base,
            insetLeft = 0,
            insetTop = 96,
            insetRight = 0,
            insetBottom = 48
        )
        val second = GenericWindowInsetsHelper.computeSafePadding(
            base = base,
            insetLeft = 0,
            insetTop = 96,
            insetRight = 0,
            insetBottom = 48
        )
        val negativeClamped = GenericWindowInsetsHelper.computeSafePadding(
            base = base,
            insetLeft = -10,
            insetTop = 0,
            insetRight = -5,
            insetBottom = 24
        )

        assertEquals(ViewPadding(8, 100, 8, 54), first)
        assertEquals(first, second)
        assertEquals(ViewPadding(8, 4, 8, 30), negativeClamped)
    }

    @Test
    fun systemBarAppearanceMatchesLightAndDarkThemes() {
        val darkAppearance = GenericWindowInsetsHelper.resolveSystemBarAppearance(isLightTheme = false)
        assertFalse(darkAppearance.lightStatusBars)
        assertFalse(darkAppearance.lightNavigationBars)

        val lightAppearance = GenericWindowInsetsHelper.resolveSystemBarAppearance(isLightTheme = true)
        assertTrue(lightAppearance.lightStatusBars)
        assertTrue(lightAppearance.lightNavigationBars)
    }

    @Test
    fun compactMenuRowHeightAndSinglePageIndicatorsFollowGenericSpec() {
        assertFalse(com.ic705.app.IcomMenuCatalog.shouldShowPageIndicators(totalPages = 1))
        assertTrue(com.ic705.app.IcomMenuCatalog.shouldShowPageIndicators(totalPages = 2))

        // 1080x2400 (density ~2.625): availW=1017px, availH=1780px, 3x3, gap=26px
        val rowH = com.ic705.app.IcomMenuCatalog.computeCompactRowHeightPx(
            availableWidthPx = 1017,
            availableHeightPx = 1780,
            columns = 3,
            rows = 3,
            gapPx = 26
        )
        // tileW = (1017 - 52) / 3 = 321, desiredRowH = (321 * 1.08) = 346
        assertEquals(346, rowH)

        // 分屏/矮屏下应夹紧在容器可用总高度内不溢出
        val clampedRowH = com.ic705.app.IcomMenuCatalog.computeCompactRowHeightPx(
            availableWidthPx = 1017,
            availableHeightPx = 700,
            columns = 3,
            rows = 3,
            gapPx = 26
        )
        assertEquals((700 - 52) / 3, clampedRowH)
    }

    @Test
    fun audioRouteParsesKnownIdsAndFallsBackToDefault() {
        assertEquals(AudioOutputRoute.DEFAULT, AudioOutputRoute.fromId("default"))
        assertEquals(AudioOutputRoute.SPEAKER, AudioOutputRoute.fromId("speaker"))
        assertEquals(AudioOutputRoute.EARPIECE, AudioOutputRoute.fromId("earpiece"))
        assertEquals(AudioOutputRoute.DEFAULT, AudioOutputRoute.fromId(null))
        assertEquals(AudioOutputRoute.DEFAULT, AudioOutputRoute.fromId("unknown_route"))
    }

    @Test
    fun pttPresetReplacesTargetSlotAndClearsDuplicateKeyOnOtherSlots() {
        val existing = listOf(
            CustomSlotConfig(1, keyCode = 25, keyName = "KEYCODE_VOLUME_DOWN", action = CustomKeyAction.FREQ_DOWN),
            CustomSlotConfig(2, keyCode = 79, keyName = "KEYCODE_HEADSETHOOK", action = CustomKeyAction.TOGGLE_NR),
            CustomSlotConfig(3, keyCode = 24, keyName = "KEYCODE_VOLUME_UP", action = CustomKeyAction.FREQ_UP),
            CustomSlotConfig(4, keyCode = 131, keyName = "KEYCODE_F1", action = CustomKeyAction.TOGGLE_VFO_MEMORY)
        )

        val updated = GenericPttPresetHelper.applyPresetToSlot(
            existingSlots = existing,
            slotIndex = 1,
            preset = GenericPttPreset.HEADSET_HOOK_TOGGLE
        )

        assertEquals(4, updated.size)
        assertEquals(79, updated[0].keyCode)
        assertEquals("KEYCODE_HEADSETHOOK", updated[0].keyName)
        assertEquals(CustomKeyAction.PTT_TOGGLE, updated[0].action)
        assertNull(updated[1].keyCode)
        assertNull(updated[1].keyName)
        assertEquals(CustomKeyAction.TOGGLE_NR, updated[1].action)
        assertEquals(24, updated[2].keyCode)
        assertEquals(131, updated[3].keyCode)
        assertEquals(CustomKeyAction.TOGGLE_VFO_MEMORY, updated[3].action)
    }

    @Test
    fun genericCoordinatorSupportsOneToSixTxMeters() {
        val profile = EditionProfileProvider.create()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined
        )
        val coordinator = com.ic705.app.RadioSessionCoordinator(
            scope = scope,
            audioEngine = null,
            hardwareKeyPolicy = profile.pttKeyPolicy.hardwareKeyPolicy,
            txMeterMinCount = profile.layoutPolicy.txMeterMinCount,
            txMeterMaxCount = profile.layoutPolicy.txMeterMaxCount
        )

        val allSix = listOf(
            com.ic705.protocol.meter.MeterId.POWER,
            com.ic705.protocol.meter.MeterId.SWR,
            com.ic705.protocol.meter.MeterId.ALC,
            com.ic705.protocol.meter.MeterId.COMP,
            com.ic705.protocol.meter.MeterId.VD,
            com.ic705.protocol.meter.MeterId.ID
        )
        coordinator.setTxMeterConfig(6, allSix)
        assertEquals(6, coordinator.uiState.value.txMeterCount)
        assertEquals(allSix, coordinator.uiState.value.txMeterIds)

        coordinator.setTxMeterConfig(5, allSix)
        assertEquals(5, coordinator.uiState.value.txMeterCount)
        assertEquals(5, coordinator.uiState.value.txMeterIds.size)

        coordinator.setTxMeterConfig(4, allSix)
        assertEquals(4, coordinator.uiState.value.txMeterCount)
        assertEquals(4, coordinator.uiState.value.txMeterIds.size)

        coordinator.setTxMeterConfig(1, listOf(com.ic705.protocol.meter.MeterId.ALC))
        assertEquals(1, coordinator.uiState.value.txMeterCount)
        assertEquals(listOf(com.ic705.protocol.meter.MeterId.ALC), coordinator.uiState.value.txMeterIds)

        // 越界请求自动夹逼到 1..6
        coordinator.setTxMeterConfig(9, listOf(com.ic705.protocol.meter.MeterId.POWER))
        assertEquals(6, coordinator.uiState.value.txMeterCount)
        assertEquals(6, coordinator.uiState.value.txMeterIds.size)
    }

    @Test
    fun genericKeepsDualLineAppChannelDisplay() {
        val profile = EditionProfileProvider.create()
        assertTrue(profile.showAppChannelSubline)

        val (nameMain, nameBanner) = AppChannelPrimaryDisplay.formatMainDisplay(
            groupName = "本地中继",
            channelName = "白云",
            formattedFreq = "439.350.000 MHz",
            extraTag = " · DUP- TONE",
            mode = AppChannelPrimaryDisplay.CHANNEL_NAME,
            showSubline = profile.showAppChannelSubline
        )
        assertEquals("白云", nameMain)
        assertEquals("本地中继 · 439.350.000 MHz · DUP- TONE", nameBanner)

        val (freqMain, freqBanner) = AppChannelPrimaryDisplay.formatMainDisplay(
            groupName = "本地中继",
            channelName = "白云",
            formattedFreq = "439.350.000 MHz",
            extraTag = " · DUP- TONE",
            mode = AppChannelPrimaryDisplay.FREQUENCY,
            showSubline = profile.showAppChannelSubline
        )
        assertEquals("439.350.000 MHz", freqMain)
        assertEquals("本地中继 · 白云 · DUP- TONE", freqBanner)
    }
}
