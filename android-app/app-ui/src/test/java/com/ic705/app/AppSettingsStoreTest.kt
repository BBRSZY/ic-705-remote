package com.ic705.app

import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.transport.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsStoreTest {

    private class InMemoryStorage : KeyValueStorage {
        private val map = mutableMapOf<String, Any>()

        override fun getString(key: String, defaultValue: String?): String? =
            (map[key] as? String) ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }

        override fun getInt(key: String, defaultValue: Int): Int =
            (map[key] as? Int) ?: defaultValue

        override fun putInt(key: String, value: Int) {
            map[key] = value
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun moduleVisibilityPersistsAcrossStoreReinstantiation() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        // 默认隐藏多用表，保留频谱、功能电平与主界面 PTT 触摸发射
        assertEquals(MainModuleVisibility(false, true, true, true), store1.loadModuleVisibility())

        // 关闭多用表、频谱与主界面 PTT 触摸发射，仅保留功能与电平
        val updated = MainModuleVisibility(
            showMeters = false,
            showScope = false,
            showFunctionsAndLevels = true,
            showTouchPtt = false
        )
        store1.saveModuleVisibility(updated)

        // 模拟强杀重启后新建 store 读取
        val store2 = AppSettingsStore(backing)
        val restored = store2.loadModuleVisibility()
        assertFalse(restored.showMeters)
        assertFalse(restored.showScope)
        assertTrue(restored.showFunctionsAndLevels)
        assertFalse(restored.showTouchPtt)
    }

    @Test
    fun wifiCivLastConnectionAndSlotsPersistCleanly() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        val emptyDefaults = store1.loadWifiPrefs()
        assertEquals("", emptyDefaults.host)
        assertEquals("", emptyDefaults.user)
        assertEquals("", emptyDefaults.password)
        assertEquals("", WifiConnectionPreset.LAN_DEFAULT.host)
        assertEquals("192.168.59.1", WifiConnectionPreset.IC705_AP.host)

        store1.saveWifiPrefs(
            WifiConnectionPrefs(
                host = "192.168.59.1",
                port = 50001,
                user = "ic705",
                password = "secret",
                civAddressHex = "b4"
            )
        )
        store1.saveLastConnection(
            LastConnectionPrefs(
                kind = TransportKind.BLUETOOTH_SPP,
                btAddress = "00:11:22:33:44:55",
                btName = "ICOM BT"
            )
        )
        store1.saveCustomSlots(
            listOf(
                CustomSlotConfig(1, 173, "KEYCODE_DVR", CustomKeyAction.FREQ_UP),
                CustomSlotConfig(2, 27, "KEYCODE_CAMERA", CustomKeyAction.FREQ_DOWN),
                CustomSlotConfig(3, 89, "KEYCODE_MEDIA_REWIND", CustomKeyAction.TOGGLE_NR)
            )
        )

        val store2 = AppSettingsStore(backing)
        val wifi = store2.loadWifiPrefs()
        assertEquals("192.168.59.1", wifi.host)
        assertEquals("B4", wifi.civAddressHex)
        assertEquals(0xB4, wifi.parsedCivAddressOrNull())
        assertNull(wifi.copy(civAddressHex = "ZZ").parsedCivAddressOrNull())

        val last = store2.loadLastConnection()
        assertEquals(TransportKind.BLUETOOTH_SPP, last.kind)
        assertEquals("00:11:22:33:44:55", last.btAddress)

        val slots = store2.loadCustomSlots()
        assertEquals(173, slots[0].keyCode)
        assertEquals(CustomKeyAction.TOGGLE_NR, slots[2].action)
    }

    @Test
    fun touchPttToggleModeAndCustomPttActionsPersistCleanly() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        assertFalse(store1.loadTouchPttToggleMode())
        store1.saveTouchPttToggleMode(true)
        store1.saveCustomSlots(
            listOf(
                CustomSlotConfig(1, 24, "KEYCODE_VOLUME_UP", CustomKeyAction.PTT_HOLD),
                CustomSlotConfig(2, 79, "KEYCODE_HEADSETHOOK", CustomKeyAction.PTT_TOGGLE),
                CustomSlotConfig(3, 173, "KEYCODE_DVR", CustomKeyAction.MEMORY_CH_UP)
            )
        )

        val store2 = AppSettingsStore(backing)
        assertTrue(store2.loadTouchPttToggleMode())
        val restored = store2.loadCustomSlots()
        assertEquals(CustomKeyAction.PTT_HOLD, restored[0].action)
        assertEquals(CustomKeyAction.PTT_TOGGLE, restored[1].action)
        assertEquals(CustomKeyAction.MEMORY_CH_UP, restored[2].action)
    }

    @Test
    fun txMeterPrefsPersistAndNormalizeCleanly() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)
        val defaults = store1.loadTxMeterPrefs()
        assertEquals(2, defaults.count)
        assertEquals(listOf(MeterId.POWER, MeterId.SWR), defaults.selectedIds)

        store1.saveTxMeterPrefs(TxMeterPrefs(3, listOf(MeterId.SWR, MeterId.ID, MeterId.VD)))
        val store2 = AppSettingsStore(backing)
        val loaded = store2.loadTxMeterPrefs()
        assertEquals(3, loaded.count)
        assertEquals(listOf(MeterId.SWR, MeterId.ID, MeterId.VD), loaded.selectedIds)
    }

    @Test
    fun themeModePersistsAndFallsBackToDark() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)
        assertEquals(AppThemeMode.DARK, store1.loadThemeMode())

        store1.saveThemeMode(AppThemeMode.LIGHT)
        val store2 = AppSettingsStore(backing)
        assertEquals(AppThemeMode.LIGHT, store2.loadThemeMode())

        assertEquals(AppThemeMode.DARK, AppThemeMode.fromId("unknown_mode"))
    }

    @Test
    fun micPrewarmPersistsAndDefaultsToFalse() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)
        assertFalse(store1.loadMicPrewarmEnabled())

        store1.saveMicPrewarmEnabled(true)
        val store2 = AppSettingsStore(backing)
        assertTrue(store2.loadMicPrewarmEnabled())
    }

    @Test
    fun primaryPttAndFourCustomSlotsPersistAndRemainBackwardCompatible() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        // 首次未保存时回落默认值（例如 bodycam 默认 286 + 锁定）
        val defaultBodycam = PrimaryPttConfig(286, "KEYCODE_PTT", locked = true)
        assertEquals(defaultBodycam, store1.loadPrimaryPttConfig(defaultBodycam))

        // 保存自定义主 PTT（如 290 未锁）后重启可恢复
        val customPtt = PrimaryPttConfig(290, "KEYCODE_CUSTOM_PTT", locked = false)
        store1.savePrimaryPttConfig(customPtt)
        assertEquals(customPtt, AppSettingsStore(backing).loadPrimaryPttConfig(defaultBodycam))

        // 显式清除主 PTT（keyCode = null）后不得回退到旧默认 286
        val clearedPtt = PrimaryPttConfig(null, null, locked = false)
        store1.savePrimaryPttConfig(clearedPtt)
        assertEquals(clearedPtt, AppSettingsStore(backing).loadPrimaryPttConfig(defaultBodycam))

        // 仅写入旧版 1~3 通道时，通道 4 自动向后兼容补齐为未录键
        store1.saveCustomSlots(
            listOf(
                CustomSlotConfig(1, 173, "KEYCODE_DVR", CustomKeyAction.FREQ_UP),
                CustomSlotConfig(2, 27, "KEYCODE_CAMERA", CustomKeyAction.FREQ_DOWN),
                CustomSlotConfig(3, 89, "KEYCODE_MEDIA_REWIND", CustomKeyAction.TOGGLE_RX_MUTE)
            )
        )
        val compatSlots = AppSettingsStore(backing).loadCustomSlots()
        assertEquals(4, compatSlots.size)
        assertNull(compatSlots[3].keyCode)
        assertEquals(CustomKeyAction.NONE, compatSlots[3].action)

        // 写入通道 4 后重启完整恢复
        store1.saveCustomSlots(
            compatSlots.take(3) + CustomSlotConfig(4, 131, "KEYCODE_F1", CustomKeyAction.TOGGLE_VFO_MEMORY)
        )
        val restored4 = AppSettingsStore(backing).loadCustomSlots()
        assertEquals(4, restored4.size)
        assertEquals(131, restored4[3].keyCode)
        assertEquals("KEYCODE_F1", restored4[3].keyName)
        assertEquals(CustomKeyAction.TOGGLE_VFO_MEMORY, restored4[3].action)
    }

    @Test
    fun controlLevelPrefsAndStatusBarVisibilityPersistAndValidateCount() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        // 默认 4 项全显，顶部状态栏默认开启
        val defaults = store1.loadControlLevelPrefs()
        assertEquals(4, defaults.count)
        assertEquals(ControlLevelItem.entries, defaults.selectedItems)
        assertTrue(store1.loadShowMainStatusBar())

        // 选择 2 项（SQL, PWR）并关闭顶部状态栏
        store1.saveControlLevelPrefs(
            ControlLevelPrefs(count = 2, selectedItems = listOf(ControlLevelItem.SQL, ControlLevelItem.PWR))
        )
        store1.saveShowMainStatusBar(false)

        val store2 = AppSettingsStore(backing)
        val restored = store2.loadControlLevelPrefs()
        assertEquals(2, restored.count)
        assertEquals(listOf(ControlLevelItem.SQL, ControlLevelItem.PWR), restored.selectedItems)
        assertFalse(store2.loadShowMainStatusBar())

        // 越界数量（0 或 9）自动钳位 1..4 并兜底补齐至少 1 项
        store2.saveControlLevelPrefs(ControlLevelPrefs(count = 0, selectedItems = emptyList()))
        val clampedMin = AppSettingsStore(backing).loadControlLevelPrefs()
        assertEquals(1, clampedMin.count)
        assertEquals(listOf(ControlLevelItem.AF), clampedMin.selectedItems)
    }

    @Test
    fun lowPerformanceModeAndScopeFpsDefaultsAndPersistenceWorkForBothFlavors() {
        val bodycamBacking = InMemoryStorage()
        val bodycamStore = AppSettingsStore(bodycamBacking)
        // bodycam 默认低性能开启、频谱 10 fps
        assertTrue(bodycamStore.loadLowPerformanceMode(defaultValue = true))
        assertEquals(ScopeFpsOption.FPS_10, bodycamStore.loadScopeFps(defaultFps = 10))

        val genericBacking = InMemoryStorage()
        val genericStore = AppSettingsStore(genericBacking)
        // generic 默认低性能关闭、频谱 20 fps
        assertFalse(genericStore.loadLowPerformanceMode(defaultValue = false))
        assertEquals(ScopeFpsOption.FPS_20, genericStore.loadScopeFps(defaultFps = 20))

        // 验证 5 档帧率（30 / 20 / 15 / 10 / 5 fps）的节流间隔与持久化读写
        val expectedIntervals = mapOf(
            ScopeFpsOption.FPS_30 to 33L,
            ScopeFpsOption.FPS_20 to 50L,
            ScopeFpsOption.FPS_15 to 67L,
            ScopeFpsOption.FPS_10 to 100L,
            ScopeFpsOption.FPS_5 to 200L
        )
        for ((option, interval) in expectedIntervals) {
            assertEquals(interval, option.intervalMs)
            bodycamStore.saveScopeFps(option)
            assertEquals(option, AppSettingsStore(bodycamBacking).loadScopeFps(defaultFps = 10))
        }

        bodycamStore.saveLowPerformanceMode(false)
        assertFalse(AppSettingsStore(bodycamBacking).loadLowPerformanceMode(defaultValue = true))

        // 非法帧率回退默认值
        assertEquals(ScopeFpsOption.FPS_10, ScopeFpsOption.fromFps(99, fallback = 10))
        assertEquals(ScopeFpsOption.FPS_20, ScopeFpsOption.fromFps(99, fallback = 20))
    }

    @Test
    fun txAudioSourcePrefsPersistClampGainAndDowngradeBridgeBelowApi29() {
        val backing = InMemoryStorage()
        val store1 = AppSettingsStore(backing)

        // 默认值
        assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, store1.loadTxAudioSourceMode(supportsPlaybackBridge = true))
        assertEquals(0, store1.loadTxBridgeGainDb())
        assertNull(store1.loadLocalAudioFileUri())
        assertNull(store1.loadLocalAudioFileName())
        assertFalse(store1.loadLocalAudioLoopEnabled())

        // 写入本地文件、循环开关与越界增益（+25 -> 钳位 +12，-50 -> 钳位 -20）
        store1.saveTxAudioSourceMode(com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE)
        store1.saveLocalAudioFile("content://media/external/audio/12", "cq_call.wav")
        store1.saveLocalAudioLoopEnabled(true)
        store1.saveTxBridgeGainDb(25)

        val store2 = AppSettingsStore(backing)
        assertEquals(com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE, store2.loadTxAudioSourceMode(supportsPlaybackBridge = false))
        assertEquals("content://media/external/audio/12", store2.loadLocalAudioFileUri())
        assertEquals("cq_call.wav", store2.loadLocalAudioFileName())
        assertTrue(store2.loadLocalAudioLoopEnabled())
        assertEquals(12, store2.loadTxBridgeGainDb())

        store2.saveTxBridgeGainDb(-50)
        assertEquals(-20, AppSettingsStore(backing).loadTxBridgeGainDb())

        // 保存应用内录后，若在 API < 29 设备读取则自动回退 MIC
        store2.saveTxAudioSourceMode(com.ic705.audio.TxAudioSourceKind.APP_PLAYBACK_BRIDGE)
        assertEquals(com.ic705.audio.TxAudioSourceKind.APP_PLAYBACK_BRIDGE, AppSettingsStore(backing).loadTxAudioSourceMode(supportsPlaybackBridge = true))
        assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, AppSettingsStore(backing).loadTxAudioSourceMode(supportsPlaybackBridge = false))
    }

    @Test
    fun txAudioSlotsT1ToT6PersistClearSelectAndMigrateLegacySingleFile() {
        val backing = InMemoryStorage()
        val legacyStore = AppSettingsStore(backing)
        legacyStore.saveLocalAudioFile("content://media/external/audio/99", "HF CQCQ.wav")

        // 旧版单文件配置在 T1 为空时自动迁入 T1 并去后缀
        val migratedStore = AppSettingsStore(backing)
        val slots1 = migratedStore.loadTxAudioSlots()
        assertEquals(6, slots1.size)
        assertEquals(1, migratedStore.loadSelectedTxAudioSlot())
        assertEquals("content://media/external/audio/99", slots1[0].uri)
        assertEquals("HF CQCQ", slots1[0].displayName)
        assertFalse(slots1[1].isBound())

        // 写入 T2..T6、切换默认槽位与清空 T1
        migratedStore.saveTxAudioSlot(TxAudioSlotConfig(2, "content://audio/2", "sample_id.mp3"))
        migratedStore.saveTxAudioSlot(TxAudioSlotConfig(6, "content://audio/6", "beacon.m4a"))
        migratedStore.saveSelectedTxAudioSlot(2)
        migratedStore.clearTxAudioSlot(1)

        val reloaded = AppSettingsStore(backing)
        val slots2 = reloaded.loadTxAudioSlots()
        assertEquals(2, reloaded.loadSelectedTxAudioSlot())
        assertFalse(slots2[0].isBound())
        assertEquals("未设置", slots2[0].shortLabel())
        assertEquals("sample_id", slots2[1].displayName)
        assertEquals("beacon", slots2[5].displayName)
    }
}
