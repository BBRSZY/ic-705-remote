package com.ic705.app

import com.ic705.hardware.CustomKeyAction
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.favorites.FavoriteChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteChannelsStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `store persists and reloads favorites from filesDir`() {
        val store = FavoriteChannelsStore(tempFolder.root)
        assertTrue(store.load().isEmpty())

        val channels = listOf(
            FavoriteChannel(
                id = "f1",
                name = "本地中继",
                frequencyHz = 439_460_000L,
                mode = Mode.FM,
                filter = FilterSlot.FIL1,
                duplex = DuplexMode.DUP_MINUS,
                repeaterOffsetHz = 5_000_000L,
                toneMode = ToneMode.TSQL,
                toneTenthsHz = 885,
                scanEnabled = true
            )
        )
        store.save(channels)
        assertEquals(channels, store.load())
    }

    @Test
    fun `coordinator saves favorite, toggles scan flag, and emits openFavorites on custom action`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null
        )
        var openCount = 0
        val job = launch(dispatcher) {
            coordinator.openFavoritesEvents.collect { openCount++ }
        }

        coordinator.triggerCustomAction(CustomKeyAction.OPEN_FAVORITES)
        assertEquals(1, openCount)

        coordinator.setFrequency(145_000_000L)
        coordinator.setMode(Mode.FM, data = false, filter = FilterSlot.FIL1)
        val saved = coordinator.saveCurrentAsFavorite("145.000 守听")
        assertNotNull(saved)
        assertEquals(1, coordinator.uiState.value.favorites.size)

        coordinator.toggleFavoriteScanEnabled(saved!!.id, false)
        assertEquals(false, coordinator.uiState.value.favorites.first().scanEnabled)

        coordinator.deleteFavorite(saved.id)
        assertTrue(coordinator.uiState.value.favorites.isEmpty())
        job.cancel()
    }

    @Test
    fun `init with UnconfinedTestDispatcher does not throw NPE on immediate state collection`() = runTest {
        val unconfinedScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + UnconfinedTestDispatcher(testScheduler)
        )
        val coordinator = RadioSessionCoordinator(
            scope = unconfinedScope,
            audioEngine = null
        )
        assertEquals(
            com.ic705.protocol.scanner.ScannerStatus.IDLE,
            coordinator.uiState.value.scannerState.status
        )
        unconfinedScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun `buildFavoriteTuneCommands sends differential CIV commands only`() = runTest {
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null
        )

        // 当前状态：USB / FIL2 / 无中继
        val prevState = RadioUiState(
            frequencyHz = 14_270_000L,
            mode = Mode.USB,
            dataMode = false,
            filter = FilterSlot.FIL2,
            duplexMode = DuplexMode.SIMPLEX,
            toneMode = ToneMode.OFF
        )
        val fm1 = FavoriteChannel("1", "FM1", 145_000_000L, Mode.FM, FilterSlot.FIL1)
        val cmds1 = coordinator.buildFavoriteTuneCommands(prevState, fm1, to = 0xA4)
        // 频率 + 模式变化 -> 仅 2 条命令 (0x05, 0x26)
        assertEquals(listOf(0x05, 0x26), cmds1.map { it.command })

        // 同模式 FM / FIL1 / SIMPLEX / OFF 切到下一频点 -> 仅发 1 条切频命令 (0x05)
        val afterFm1 = prevState.copy(
            frequencyHz = fm1.frequencyHz,
            mode = Mode.FM,
            filter = FilterSlot.FIL1
        )
        val fm2 = FavoriteChannel("2", "FM2", 438_500_000L, Mode.FM, FilterSlot.FIL1)
        val cmds2 = coordinator.buildFavoriteTuneCommands(afterFm1, fm2, to = 0xA4)
        assertEquals(listOf(0x05), cmds2.map { it.command })

        // 切到同频点同模式但带中继参数的信道 -> 跳过 0x05 和 0x26，仅发中继命令
        val rpt = FavoriteChannel(
            id = "3",
            name = "RPT",
            frequencyHz = 438_500_000L,
            mode = Mode.FM,
            filter = FilterSlot.FIL1,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.TSQL,
            toneTenthsHz = 885
        )
        val afterFm2 = afterFm1.copy(frequencyHz = fm2.frequencyHz)
        val cmds3 = coordinator.buildFavoriteTuneCommands(afterFm2, rpt, to = 0xA4)
        assertFalse(cmds3.any { it.command == 0x05 || it.command == 0x26 })
        assertTrue(cmds3.any { it.command == 0x0F })
        assertTrue(cmds3.any { it.command == 0x1B })
    }

    @Test
    fun `scan speed preset persists in AppSettingsStore`() {
        val memStorage = object : KeyValueStorage {
            private val map = mutableMapOf<String, Any>()
            override fun getString(key: String, defaultValue: String?): String? =
                map[key] as? String ?: defaultValue
            override fun putString(key: String, value: String?) {
                if (value == null) map.remove(key) else map[key] = value
            }
            override fun getInt(key: String, defaultValue: Int): Int =
                map[key] as? Int ?: defaultValue
            override fun putInt(key: String, value: Int) { map[key] = value }
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
                map[key] as? Boolean ?: defaultValue
            override fun putBoolean(key: String, value: Boolean) { map[key] = value }
            override fun contains(key: String): Boolean = map.containsKey(key)
            override fun remove(key: String) { map.remove(key) }
        }
        val store = AppSettingsStore(memStorage)
        assertEquals(com.ic705.protocol.scanner.ScanSpeedPreset.TURBO, store.loadScanSpeedPreset())
        store.saveScanSpeedPreset(com.ic705.protocol.scanner.ScanSpeedPreset.FAST)
        assertEquals(com.ic705.protocol.scanner.ScanSpeedPreset.FAST, store.loadScanSpeedPreset())
        // 旧持久化值 medium / slow / 未知值安全回退到 TURBO
        memStorage.putString("favorite_scan_speed", "medium")
        assertEquals(com.ic705.protocol.scanner.ScanSpeedPreset.TURBO, store.loadScanSpeedPreset())
        memStorage.putString("favorite_scan_speed", "slow")
        assertEquals(com.ic705.protocol.scanner.ScanSpeedPreset.TURBO, store.loadScanSpeedPreset())
        store.saveScanSpeedPreset(com.ic705.protocol.scanner.ScanSpeedPreset.TURBO)
        assertEquals(com.ic705.protocol.scanner.ScanSpeedPreset.TURBO, store.loadScanSpeedPreset())
    }
}
