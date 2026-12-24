package com.ic705.app

import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Frequency
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.favorites.ChannelLibrary
import com.ic705.protocol.favorites.ChannelScanScope
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.favorites.FavoriteChannelJson
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelLibraryCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeCivTransport : RadioTransport {
        override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
        override val capabilities: TransportCapabilities = TransportCapabilities(audio = false, scope = false)
        override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        override val incoming: SharedFlow<CivFrame> = MutableSharedFlow(extraBufferCapacity = 32)
        override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
        override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
        override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)

        val sent = mutableListOf<CivFrame>()

        override suspend fun connect(config: TransportConfig): Boolean = true
        override suspend fun disconnect() = Unit
        override suspend fun send(frame: CivFrame): Boolean {
            sent += frame
            return true
        }
    }

    @Test
    fun `buildAppChannelFullTuneCommands sends strict ordered CIV without writing MEMO`() = runTest {
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        val ch = FavoriteChannel(
            id = "rpt-1",
            name = "百望山中继",
            frequencyHz = 439_460_000L,
            mode = Mode.FM,
            filter = FilterSlot.FIL1,
            dataMode = false,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.DTCS,
            dtcsCode = 23,
            dtcsPolarity = DtcsPolarity.NORMAL_REVERSE
        )

        val cmds = coordinator.buildAppChannelFullTuneCommands(ch, to = 0xA4)
        // Strict order: 0x07 (VFO) -> 0x26 (mode) -> 0x05 (RX freq) -> 0x0F (duplex) -> 0x0D (offset) -> 0x16x3 (tone mode) -> 0x1B (DTCS)
        assertEquals(
            listOf(0x07, 0x26, 0x05, 0x0F, 0x0D, 0x16, 0x16, 0x16, 0x1B),
            cmds.map { it.command }
        )
        // Never writes IC-705 MEMO (0x1A)
        assertFalse(cmds.any { it.command == 0x1A })
        // Last DTCS function enable is 0x4B = 1
        assertEquals(CivCommands.FUNC_DTCS, cmds[7].subCommand)
        assertEquals(1, cmds[7].data[0].toInt() and 0xFF)
        assertEquals(0x02, cmds[8].subCommand)

        // When already in VFO (!memoryMode), redundant 0x07 is omitted
        val cmdsNoVfo = coordinator.buildAppChannelFullTuneCommands(ch, to = 0xA4, needVfoSwitch = false)
        assertEquals(
            listOf(0x26, 0x05, 0x0F, 0x0D, 0x16, 0x16, 0x16, 0x1B),
            cmdsNoVfo.map { it.command }
        )
    }

    @Test
    fun `app channel mode enters on select, steps within group, and exits on MEMO or VFO`() = runTest {
        val fake = FakeCivTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()

        val ch1 = FavoriteChannel("c1", "一组1", 145_100_000L, Mode.FM, groupId = "g1")
        val ch2 = FavoriteChannel("c2", "一组2", 145_200_000L, Mode.FM, groupId = "g1")
        val other = FavoriteChannel("o1", "二组1", 438_500_000L, Mode.FM, groupId = "g2")
        coordinator.loadChannelLibrary(
            ChannelLibrary()
                .addGroup("g1", "一组")
                .addGroup("g2", "二组")
                .upsertChannel(ch1)
                .upsertChannel(other)
                .upsertChannel(ch2)
                .selectActiveGroup("g1")
        )

        fake.sent.clear()
        coordinator.tuneToAppChannel(ch1)
        advanceTimeBy(300L)
        runCurrent()

        assertTrue(coordinator.uiState.value.isAppChannelMode)
        assertEquals("c1", coordinator.uiState.value.activeAppChannelId)
        assertEquals("g1", coordinator.uiState.value.activeAppGroupId)
        assertFalse(coordinator.uiState.value.memoryMode)
        // Already in VFO mode -> omits redundant 0x07, starts directly with 0x26 mode
        assertEquals(0x26, fake.sent.first().command)

        // Step next stays strictly within g1
        coordinator.stepAppChannel(1)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("c2", coordinator.uiState.value.activeAppChannelId)

        // Wrap around within g1
        coordinator.stepAppChannel(1)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("c1", coordinator.uiState.value.activeAppChannelId)

        // Switch to MEMO exits App channel mode
        coordinator.setMemoryMode(true)
        assertTrue(coordinator.uiState.value.memoryMode)
        assertFalse(coordinator.uiState.value.isAppChannelMode)
        assertNull(coordinator.uiState.value.activeAppChannelId)

        // Enter again, then switch VFO A/B exits App channel mode
        coordinator.tuneToAppChannel(ch2)
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(coordinator.uiState.value.isAppChannelMode)
        coordinator.selectVfo(false)
        assertFalse(coordinator.uiState.value.isAppChannelMode)
        assertNull(coordinator.uiState.value.activeAppChannelId)
    }

    @Test
    fun `store migrates legacy array file and persists scanScope`() {
        val legacyFile = File(tempFolder.root, FavoriteChannelsStore.FILE_NAME)
        legacyFile.writeText(
            FavoriteChannelJson.encodeList(
                listOf(FavoriteChannel("old-1", "旧中继", 439_460_000L, Mode.FM))
            ),
            Charsets.UTF_8
        )
        val store = FavoriteChannelsStore(tempFolder.root)
        val migrated = store.loadLibrary()
        assertEquals(1, migrated.channels.size)
        assertEquals("default", migrated.channels.first().groupId)

        val updated = migrated.addGroup("g-new", "新分组")
        store.saveLibrary(updated)
        val reloaded = store.loadLibrary()
        assertEquals(2, reloaded.groups.size)
        assertEquals("新分组", reloaded.findGroup("g-new")?.name)

        val mem = object : KeyValueStorage {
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
        val settings = AppSettingsStore(mem)
        assertEquals(ChannelScanScope.CURRENT_GROUP, settings.loadChannelScanScope())
        settings.saveChannelScanScope(ChannelScanScope.ALL_CHANNELS)
        assertEquals(ChannelScanScope.ALL_CHANNELS, settings.loadChannelScanScope())
    }

    @Test
    fun `channel scan honors scope and re-applies repeater params on user stop`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            val sent = mutableListOf<CivFrame>()
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                sent += frame
                // Answer squelch closed immediately so scan stays cleanly on channel 1
                if (frame.command == 0x15 && frame.subCommand == 0x01) {
                    incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()

        val rpt = FavoriteChannel(
            id = "r1",
            name = "中继A",
            frequencyHz = 439_460_000L,
            mode = Mode.FM,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.TSQL,
            toneTenthsHz = 885,
            scanEnabled = true,
            groupId = "g1"
        )
        val other = FavoriteChannel("o1", "其他组", 145_000_000L, Mode.FM, scanEnabled = true, groupId = "g2")
        coordinator.loadChannelLibrary(
            ChannelLibrary()
                .addGroup("g1", "一组")
                .addGroup("g2", "二组")
                .upsertChannel(rpt)
                .upsertChannel(other)
                .selectActiveGroup("g1")
        )

        // Start scanning current group (only r1)
        fake.sent.clear()
        coordinator.toggleChannelLibraryScan(ChannelScanScope.CURRENT_GROUP, "g1")
        advanceTimeBy(20L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)
        assertEquals(1, coordinator.uiState.value.scannerState.totalEnabled)

        // Manually stop scan -> full repeater commands (0x0F, 0x0D, 0x16x3, 0x1B) are re-applied
        fake.sent.clear()
        coordinator.toggleChannelLibraryScan()
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
        assertEquals("r1", coordinator.uiState.value.activeAppChannelId)
        val stopCmds = fake.sent.map { it.command }
        assertTrue("expected 0x0F duplex on stop: $stopCmds", 0x0F in stopCmds)
        assertTrue("expected 0x0D offset on stop: $stopCmds", 0x0D in stopCmds)
        assertTrue("expected 0x1B tone freq on stop: $stopCmds", 0x1B in stopCmds)
    }

    @Test
    fun `Bug1 readCurrentRadioChannelSnapshot queries live VFO duplex offset and TSQL`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                when (frame.command) {
                    0x03 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x03, data = Frequency.encode(439_325_000L)))
                    0x26 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x26, 0x00, byteArrayOf(Mode.FM.wire.toByte(), 0x00, FilterSlot.FIL1.wire.toByte())))
                    0x0F -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(DuplexMode.DUP_MINUS.wire.toByte())))
                    0x0C -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0C, data = Frequency.encode(5_000_000L)))
                    0x16 -> when (frame.subCommand) {
                        CivCommands.FUNC_TONE -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TONE, byteArrayOf(0x00)))
                        CivCommands.FUNC_TSQL -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TSQL, byteArrayOf(0x01)))
                        CivCommands.FUNC_DTCS -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_DTCS, byteArrayOf(0x00)))
                    }
                    0x1B -> if (frame.subCommand == 0x01) {
                        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1B, 0x01, RepeaterPresets.encodeToneFrequency(885)))
                    }
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()

        val snap = coordinator.readCurrentRadioChannelSnapshot(totalTimeoutMs = 1_500L)
        assertEquals(439_325_000L, snap?.frequencyHz)
        assertEquals(Mode.FM, snap?.mode)
        assertEquals(DuplexMode.DUP_MINUS, snap?.duplex)
        assertEquals(5_000_000L, snap?.offsetHz)
        assertEquals(ToneMode.TSQL, snap?.toneMode)
        assertEquals(885, snap?.toneTenthsHz)
        assertFalse(snap?.fromMemoryMode == true)
        assertTrue((snap?.liveRepliesReceived ?: 0) >= 7)
    }

    @Test
    fun `Bug1 readCurrentRadioChannelSnapshot reads MEMO via 1A 00 plus live duplex and offset`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            val sentCmds = mutableListOf<Int>()
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                sentCmds += frame.command
                when {
                    frame.command == 0x1A && frame.subCommand == 0x00 -> {
                        val freqBytes = Frequency.encode(439_325_000L)
                        val toneBytes = RepeaterPresets.encodeToneFrequency(885)
                        val dtcsBytes = RepeaterPresets.encodeDtcs(23, DtcsPolarity.NORMAL_NORMAL)
                        val payload = byteArrayOf(
                            0x00, 0x00, 0x01,
                            0x01, // DUP-
                            freqBytes[0], freqBytes[1], freqBytes[2], freqBytes[3], freqBytes[4],
                            Mode.FM.wire.toByte(),
                            FilterSlot.FIL1.wire.toByte(),
                            0x02, // TSQL
                            toneBytes[0], toneBytes[1], toneBytes[2],
                            toneBytes[0], toneBytes[1], toneBytes[2],
                            dtcsBytes[0], dtcsBytes[1], dtcsBytes[2]
                        ) + "MEM-RPT".toByteArray(Charsets.US_ASCII)
                        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1A, 0x00, payload))
                    }
                    frame.command == 0x0F -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(DuplexMode.DUP_MINUS.wire.toByte())))
                    frame.command == 0x0C -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0C, data = Frequency.encode(5_000_000L)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TONE -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TONE, byteArrayOf(0x00)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TSQL -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TSQL, byteArrayOf(0x01)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_DTCS -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_DTCS, byteArrayOf(0x00)))
                    frame.command == 0x1B && frame.subCommand == 0x01 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1B, 0x01, RepeaterPresets.encodeToneFrequency(885)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()
        coordinator.setMemoryMode(true)
        advanceTimeBy(200L)
        runCurrent()
        fake.sentCmds.clear()

        val snap = coordinator.readCurrentRadioChannelSnapshot(totalTimeoutMs = 1_500L)
        assertTrue("expected 0x1A readMemoryChannel in MEMO mode: ${fake.sentCmds}", 0x1A in fake.sentCmds)
        assertEquals(439_325_000L, snap?.frequencyHz)
        assertEquals(Mode.FM, snap?.mode)
        assertEquals(DuplexMode.DUP_MINUS, snap?.duplex)
        assertEquals(5_000_000L, snap?.offsetHz)
        assertEquals(ToneMode.TSQL, snap?.toneMode)
        assertEquals(885, snap?.toneTenthsHz)
        assertEquals("MEM-RPT", snap?.name)
        assertTrue(snap?.fromMemoryMode == true)
    }

    @Test
    fun `Bug2 upsertAppChannel selects saved group and formatRepeaterSummary reflects APP channel`() = runTest {
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.loadChannelLibrary(ChannelLibrary().addGroup("g-bj", "北京中继"))
        coordinator.selectChannelLibraryGroup("default")
        assertEquals("default", coordinator.uiState.value.channelLibrary.activeGroupId)

        val ch = FavoriteChannel(
            id = "bj-1",
            name = "百望山",
            frequencyHz = 439_460_000L,
            mode = Mode.FM,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.TSQL,
            toneTenthsHz = 885,
            groupId = "g-bj"
        )
        coordinator.upsertAppChannel(ch)
        assertEquals("g-bj", coordinator.uiState.value.channelLibrary.activeGroupId)

        val appState = coordinator.uiState.value.copy(
            memoryMode = false,
            activeAppChannelId = ch.id,
            activeAppGroupId = ch.groupId,
            duplexMode = ch.duplex,
            offsetHz = 5_000_000L,
            toneMode = ch.toneMode,
            toneTenthsHz = 885
        )
        val summary = RepeaterModuleBinder.formatRepeaterSummary(appState)
        assertTrue("expected APP group·name in summary: $summary", summary.contains("APP 北京中继·百望山"))
        assertTrue(summary.contains("DUP- 5.000M"))
        assertTrue(summary.contains("TSQL 88.5 Hz"))
    }

    @Test
    fun `Bug3 switching scanScope repeatedly stops cleanly and allows immediate restart`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                if (frame.command == 0x15 && frame.subCommand == 0x01) {
                    incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()

        coordinator.loadChannelLibrary(
            ChannelLibrary()
                .addGroup("g1", "一组")
                .addGroup("g2", "二组")
                .upsertChannel(FavoriteChannel("c1", "一1", 439_100_000L, Mode.FM, scanEnabled = true, groupId = "g1"))
                .upsertChannel(FavoriteChannel("c2", "二1", 439_200_000L, Mode.FM, scanEnabled = true, groupId = "g2"))
                .selectActiveGroup("g1")
        )

        repeat(3) {
            coordinator.toggleChannelLibraryScan(ChannelScanScope.CURRENT_GROUP, "g1")
            advanceTimeBy(10L)
            assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)

            // Switch scope mid-scan -> must immediately land in IDLE (no deadlock)
            coordinator.setChannelScanScope(ChannelScanScope.ALL_CHANNELS)
            assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
            assertEquals(ChannelScanScope.ALL_CHANNELS, coordinator.uiState.value.scanScope)

            // Restart cleanly in ALL_CHANNELS
            coordinator.toggleChannelLibraryScan()
            advanceTimeBy(10L)
            assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)
            assertEquals(2, coordinator.uiState.value.scannerState.totalEnabled)

            // Stop immediately via highest-priority stop
            coordinator.stopChannelLibraryScan()
            assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
            advanceTimeBy(150L)
            runCurrent()
            // Must remain IDLE (no stale overwrite back to SCANNING)
            assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
        }
    }

    @Test
    fun `MEMO 1A 00 duplex and offset override band-default 0x0C and emit diagnostic logs`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val diagLogs = mutableListOf<String>()
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                when {
                    frame.command == 0x1A && frame.subCommand == 0x00 -> {
                        val rx = Frequency.encode(436_862_500L)
                        val tone = RepeaterPresets.encodeToneFrequency(885)
                        val dtcs = RepeaterPresets.encodeDtcs(23, DtcsPolarity.NORMAL_NORMAL)
                        val off = Frequency.encode(50_000L, bytes = 3) // 5.000 MHz
                        val payload = byteArrayOf(
                            0x00, 0x00, 0x01, 0x00,
                            rx[0], rx[1], rx[2], rx[3], rx[4],
                            Mode.FM.wire.toByte(),
                            FilterSlot.FIL1.wire.toByte(),
                            0x00,
                            0x11, // DUP- + TONE
                            tone[0], tone[1], tone[2],
                            tone[0], tone[1], tone[2],
                            dtcs[0], dtcs[1], dtcs[2],
                            0x00,
                            off[0], off[1], off[2]
                        ) + ByteArray(14) + "UHF-RPT         ".toByteArray(Charsets.US_ASCII)
                        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1A, 0x00, payload))
                    }
                    // 波段默认 0x0C 返回错误的 0.600M，不得覆盖 1A 00 的 5.000M
                    frame.command == 0x0F -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x10)))
                    frame.command == 0x0C -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0C, data = byteArrayOf(0x00, 0x60, 0x00)))
                    frame.command == 0x1C && frame.subCommand == 0x03 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1C, 0x03, data = Frequency.encode(431_862_500L)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TONE -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TONE, byteArrayOf(0x01)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TSQL -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TSQL, byteArrayOf(0x00)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_DTCS -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_DTCS, byteArrayOf(0x00)))
                    frame.command == 0x1B && frame.subCommand == 0x00 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1B, 0x00, RepeaterPresets.encodeToneFrequency(885)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        val logJob = backgroundScope.launch { coordinator.logs.collect { diagLogs += it } }
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()
        coordinator.setMemoryMode(true)
        advanceTimeBy(200L)
        runCurrent()
        diagLogs.clear()

        val snap = coordinator.readCurrentRadioChannelSnapshot(totalTimeoutMs = 1_500L)!!
        runCurrent()
        logJob.cancel()
        assertEquals(436_862_500L, snap.frequencyHz)
        assertEquals(DuplexMode.DUP_MINUS, snap.duplex)
        assertEquals(5_000_000L, snap.offsetHz)
        assertEquals(431_862_500L, snap.txFrequencyHz)
        assertEquals(ToneMode.TONE, snap.toneMode)
        assertEquals(885, snap.toneTenthsHz)
        assertTrue(diagLogs.any { it.contains("[读取诊断] 1A 00 RX") })
        assertTrue(diagLogs.any { it.contains("[读取诊断] 0x0F RX") && it.contains("10") })
        assertTrue(diagLogs.any { it.contains("[读取诊断] 0x0C RX") && it.contains("00 60 00") })
        assertTrue(diagLogs.any { it.contains("[读取诊断] 1C 03 RX") })
    }

    @Test
    fun `VFO read derives duplex and offset from 1C 03 when 0x0F returns FA and 0x0C is 3B BCD`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val diagLogs = mutableListOf<String>()
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                when {
                    frame.command == 0x03 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x03, data = Frequency.encode(436_862_500L)))
                    frame.command == 0x26 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x26, 0x00, byteArrayOf(Mode.FM.wire.toByte(), 0x00, FilterSlot.FIL1.wire.toByte())))
                    frame.command == 0x0F -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0xFA)) // NG rejection -> fast-fail
                    frame.command == 0x0C -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x0C, data = byteArrayOf(0x00, 0x00, 0x05)))
                    frame.command == 0x1C && frame.subCommand == 0x03 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1C, 0x03, data = Frequency.encode(431_862_500L)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TONE -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TONE, byteArrayOf(0x01)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_TSQL -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_TSQL, byteArrayOf(0x00)))
                    frame.command == 0x16 && frame.subCommand == CivCommands.FUNC_DTCS -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x16, CivCommands.FUNC_DTCS, byteArrayOf(0x00)))
                    frame.command == 0x1B && frame.subCommand == 0x00 -> incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x1B, 0x00, RepeaterPresets.encodeToneFrequency(885)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        val logJob = backgroundScope.launch { coordinator.logs.collect { diagLogs += it } }
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()
        diagLogs.clear()

        val snap = coordinator.readCurrentRadioChannelSnapshot(totalTimeoutMs = 1_500L)!!
        runCurrent()
        logJob.cancel()
        assertEquals(436_862_500L, snap.frequencyHz)
        assertEquals(DuplexMode.DUP_MINUS, snap.duplex)
        assertEquals(5_000_000L, snap.offsetHz)
        assertEquals(431_862_500L, snap.txFrequencyHz)
        assertTrue(diagLogs.any { it.contains("FA(拒绝)") && it.contains("0x0F") })
        assertTrue(diagLogs.any { it.contains("[读取诊断] 0x0C RX") && it.contains("5000000") })

        // 验证编辑器回填与预览格式化不截断 4 位小数、不互相覆盖
        val form = ChannelEditorDialog.resolveSnapshotFormValues(snap)
        assertEquals(436_862_500L, form.rxHz)
        assertEquals(431_862_500L, form.txHz)
        assertEquals(DuplexMode.DUP_MINUS, form.duplex)
        assertEquals(5_000_000L, form.offsetHz)
        assertEquals("436.8625", ChannelEditorDialog.formatPreviewMhz(form.rxHz))
        assertEquals("431.8625", ChannelEditorDialog.formatPreviewMhz(form.txHz))
        assertEquals("5.000", ChannelEditorDialog.formatOffsetMhzInput(form.offsetHz))
        assertEquals("0.0125", ChannelEditorDialog.formatOffsetMhzInput(12_500L))
    }

    @Test
    fun `scanner suppresses slow 0x03 polling, ignores late hop echoes, and logs external stop reason`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val diagLogs = mutableListOf<String>()
        val sentCmds = mutableListOf<Int>()
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                sentCmds += frame.command
                if (frame.command == 0x15 && frame.subCommand == 0x01) {
                    incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        val logJob = backgroundScope.launch { coordinator.logs.collect { diagLogs += it } }
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(100L)
        runCurrent()

        coordinator.loadChannelLibrary(
            ChannelLibrary()
                .upsertChannel(FavoriteChannel("c1", "A", 439_100_000L, Mode.FM, scanEnabled = true))
                .upsertChannel(FavoriteChannel("c2", "B", 439_200_000L, Mode.FM, scanEnabled = true))
                .upsertChannel(FavoriteChannel("c3", "C", 439_300_000L, Mode.FM, scanEnabled = true))
        )

        sentCmds.clear()
        diagLogs.clear()
        coordinator.toggleChannelLibraryScan(ChannelScanScope.ALL_CHANNELS)
        advanceTimeBy(1_500L)
        runCurrent()

        // 扫频期间不应发出后台 0x03 慢轮询
        assertFalse("expected no 0x03 slow poll during scan, got $sentCmds", 0x03 in sentCmds)
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)

        // 模拟迟到的旧目标频点 0x00 回包：不得误停扫频
        val freqBeforeEcho = coordinator.uiState.value.frequencyHz
        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x00, data = Frequency.encode(439_100_000L)))
        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x03, data = Frequency.encode(439_200_000L)))
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)
        assertEquals(freqBeforeEcho, coordinator.uiState.value.frequencyHz)

        // 模拟电台旋钮拧到扫频列表外的外部频率 14.270 MHz -> 立即停扫并记录清晰日志
        incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x00, data = Frequency.encode(14_270_000L)))
        runCurrent()
        logJob.cancel()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
        assertEquals(
            com.ic705.protocol.scanner.ScannerStopReason.MANUAL_FREQ_CHANGE,
            coordinator.uiState.value.scannerState.stopReason
        )
        assertTrue(
            "expected detailed stop reason log, got $diagLogs",
            diagLogs.any { it.contains("手动改频终止") && it.contains("14.270 MHz") }
        )
    }

    @Test
    fun `tuneToAppChannel cancels prior tune job, skips old USER_STOP apply, and omits 0x07 in VFO`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val sentFrames = mutableListOf<CivFrame>()
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.BLUETOOTH_SPP
            override val capabilities = TransportCapabilities(audio = false, scope = false)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                sentFrames += frame
                if (frame.command == 0x15 && frame.subCommand == 0x01) {
                    incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00)))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null, clock = { testScheduler.currentTime })
        coordinator.connect(fake, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))
        advanceTimeBy(900L)
        runCurrent()

        val oldCh = FavoriteChannel(
            id = "old",
            name = "旧信道",
            frequencyHz = 439_460_000L,
            mode = Mode.FM,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.TSQL,
            toneTenthsHz = 885,
            scanEnabled = true
        )
        val newCh = FavoriteChannel(
            id = "new",
            name = "新直频",
            frequencyHz = 438_500_000L,
            mode = Mode.FM,
            duplex = DuplexMode.SIMPLEX,
            toneMode = ToneMode.OFF,
            scanEnabled = true
        )
        coordinator.loadChannelLibrary(ChannelLibrary().upsertChannel(oldCh).upsertChannel(newCh))

        // 1. 扫频中直接点选 newCh：必须停扫且跳过 oldCh 的 USER_STOP 补发（绝不发 0x1B 88.5Hz）
        coordinator.toggleChannelLibraryScan(ChannelScanScope.ALL_CHANNELS)
        advanceTimeBy(10L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.SCANNING, coordinator.uiState.value.scannerState.status)
        sentFrames.clear()
        coordinator.tuneToAppChannel(newCh)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
        assertEquals("new", coordinator.uiState.value.activeAppChannelId)
        assertFalse("expected no 0x07 when already in VFO: ${sentFrames.map { it.command }}", sentFrames.any { it.command == 0x07 })
        assertFalse("expected old channel 0x1B TSQL write suppressed on tuneToAppChannel", sentFrames.any { it.command == 0x1B && it.data.isNotEmpty() })

        // 2. 快速连点 oldCh -> newCh：旧切台协程必须被取消，最终频率/模式停在 newCh 且不残留旧 0x1B 写入
        sentFrames.clear()
        coordinator.tuneToAppChannel(oldCh)
        advanceTimeBy(10L)
        coordinator.tuneToAppChannel(newCh)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("new", coordinator.uiState.value.activeAppChannelId)
        assertFalse("expected cancelled oldCh tune not to send 0x1B write", sentFrames.any { it.command == 0x1B && it.data.isNotEmpty() })

        // 3. 从 MEMO 模式切入 App 信道时必须先下发 0x07 切回 VFO
        coordinator.setMemoryMode(true)
        runCurrent()
        sentFrames.clear()
        coordinator.tuneToAppChannel(newCh)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(0x07, sentFrames.first().command)
    }

    @Test
    fun `scanning pauses 27 11 scope stream and 0x15 02 meter poll and resumes on HOLDING or IDLE`() = runTest {
        val incomingFlow = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        val sentFrames = mutableListOf<CivFrame>()
        var squelchOpenNow = false
        val fake = object : RadioTransport {
            override val kind: TransportKind = TransportKind.WIFI_UDP
            override val capabilities = TransportCapabilities(audio = true, scope = true)
            override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override val incoming: SharedFlow<CivFrame> = incomingFlow
            override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
            override val linkRttMs: StateFlow<Int?> = MutableStateFlow(null)
            override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
            override suspend fun connect(config: TransportConfig): Boolean = true
            override suspend fun disconnect() = Unit
            override suspend fun send(frame: CivFrame): Boolean {
                sentFrames += frame
                if (frame.command == 0x15 && frame.subCommand == 0x01) {
                    val v = if (squelchOpenNow) 0x01 else 0x00
                    incomingFlow.tryEmit(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(v.toByte())))
                }
                return true
            }
        }
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null, clock = { testScheduler.currentTime })
        coordinator.connect(fake, TransportConfig.Wifi(host = "192.0.2.1", user = "u", password = "p"))
        advanceTimeBy(900L)
        runCurrent()
        coordinator.setModuleVisibility(showScope = true, showMeters = true)
        advanceTimeBy(300L)
        runCurrent()

        coordinator.loadChannelLibrary(
            ChannelLibrary()
                .upsertChannel(FavoriteChannel("c1", "A", 439_100_000L, Mode.FM, scanEnabled = true))
                .upsertChannel(FavoriteChannel("c2", "B", 439_200_000L, Mode.FM, scanEnabled = true))
        )

        // 启动扫频 -> 必须发出 27 11 00（绝不发 27 10），且期间不发 0x15 0x02 S 表轮询
        sentFrames.clear()
        coordinator.toggleChannelLibraryScan(ChannelScanScope.ALL_CHANNELS)
        advanceTimeBy(600L)
        runCurrent()
        assertFalse("must never send 27 10", sentFrames.any { it.command == 0x27 && it.subCommand == 0x10 })
        assertTrue(
            "expected 27 11 00 to pause scope during SCANNING",
            sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && (it.data.firstOrNull()?.toInt() ?: -1) == 0 }
        )
        assertFalse(
            "expected 0x15 0x02 S-meter poll paused during SCANNING",
            sentFrames.any { it.command == 0x15 && it.subCommand == 0x02 }
        )

        // 模拟静噪打开进入 HOLDING -> 必须自动恢复 27 11 01 与 0x15 0x02 轮询
        sentFrames.clear()
        squelchOpenNow = true
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.HOLDING, coordinator.uiState.value.scannerState.status)
        assertTrue(
            "expected 27 11 01 to resume scope on HOLDING",
            sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && (it.data.firstOrNull()?.toInt() ?: -1) == 1 }
        )
        assertTrue(
            "expected 0x15 0x02 S-meter poll resumed on HOLDING",
            sentFrames.any { it.command == 0x15 && it.subCommand == 0x02 }
        )

        // 回到 IDLE 后同样保持恢复状态，且从未发出 27 10
        coordinator.stopChannelLibraryScan()
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(com.ic705.protocol.scanner.ScannerStatus.IDLE, coordinator.uiState.value.scannerState.status)
        assertFalse("must never send 27 10", sentFrames.any { it.command == 0x27 && it.subCommand == 0x10 })
    }

    @Test
    fun `toggleAppChannelMode handles empty library, enter, exit, and remembers last channel`() = runTest {
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        val feedbacks = mutableListOf<String>()
        coordinator.onLearnFeedback = { feedbacks += it }

        // 自动录音默认关闭
        assertFalse(coordinator.uiState.value.sentinelAutoRecordEnabled)

        // 空库提示
        assertEquals(AppChannelToggleResult.EMPTY_LIBRARY, coordinator.toggleAppChannelMode())
        assertTrue(feedbacks.last().contains("信道库为空"))

        val transport = FakeCivTransport()
        coordinator.connect(
            transport,
            TransportConfig.Bluetooth(address = "00:11:22:33:44:55", name = "IC-705")
        )
        runCurrent()

        val ch1 = FavoriteChannel("c1", "白云", 439_350_000L, Mode.FM, duplex = DuplexMode.DUP_MINUS, repeaterOffsetHz = 5_000_000L)
        val ch2 = FavoriteChannel("c2", "越秀", 439_460_000L, Mode.FM, duplex = DuplexMode.DUP_MINUS, repeaterOffsetHz = 5_000_000L)
        coordinator.upsertAppChannel(ch1)
        coordinator.upsertAppChannel(ch2)

        // 首次按 CH 进入当前组第 1 条
        assertEquals(AppChannelToggleResult.ENTERED, coordinator.toggleAppChannelMode())
        runCurrent()
        assertTrue(coordinator.uiState.value.isAppChannelMode)
        assertEquals("c1", coordinator.uiState.value.activeAppChannelId)

        // 切到 c2 后按 CH 退出，再按 CH 应恢复 c2
        coordinator.tuneToAppChannel(ch2)
        runCurrent()
        assertEquals("c2", coordinator.uiState.value.activeAppChannelId)

        assertEquals(AppChannelToggleResult.EXITED, coordinator.toggleAppChannelMode())
        assertFalse(coordinator.uiState.value.isAppChannelMode)
        assertEquals(439_460_000L, coordinator.uiState.value.frequencyHz)

        assertEquals(AppChannelToggleResult.ENTERED, coordinator.toggleAppChannelMode())
        runCurrent()
        assertTrue(coordinator.uiState.value.isAppChannelMode)
        assertEquals("c2", coordinator.uiState.value.activeAppChannelId)

        // 主显模式切换
        assertEquals(AppChannelPrimaryDisplay.CHANNEL_NAME, coordinator.uiState.value.appChannelPrimaryDisplay)
        coordinator.toggleAppChannelPrimaryDisplay()
        assertEquals(AppChannelPrimaryDisplay.FREQUENCY, coordinator.uiState.value.appChannelPrimaryDisplay)
    }

    @Test
    fun `setDuplexMode SIMPLEX sends 0x0F 0x10 regardless of previous DUP or zero offset`() = runTest {
        val transport = FakeCivTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(
            transport,
            TransportConfig.Bluetooth(address = "00:11:22:33:44:55", name = "IC-705")
        )
        runCurrent()

        for (initialDup in listOf(DuplexMode.DUP_MINUS, DuplexMode.DUP_PLUS)) {
            coordinator.setDuplexMode(initialDup)
            coordinator.setOffsetFrequency(0L)
            runCurrent()
            assertEquals(initialDup, coordinator.uiState.value.duplexMode)
            assertEquals(0L, coordinator.uiState.value.offsetHz)

            transport.sent.clear()
            coordinator.setDuplexMode(DuplexMode.SIMPLEX)
            runCurrent()

            assertEquals(DuplexMode.SIMPLEX, coordinator.uiState.value.duplexMode)
            assertEquals(1, transport.sent.size)
            val sent = transport.sent.single()
            assertEquals(0x0F, sent.command)
            assertEquals(0x10, sent.data.single().toInt() and 0xFF)
        }
    }

    @Test
    fun `exiting app channel mode to VFO preserves frequency and clears duplex and all tones`() = runTest {
        val transport = FakeCivTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(
            transport,
            TransportConfig.Bluetooth(address = "00:11:22:33:44:55", name = "IC-705")
        )
        runCurrent()

        val repeater = FavoriteChannel(
            id = "rpt-exit",
            name = "白云中继",
            frequencyHz = 439_350_000L,
            mode = Mode.FM,
            duplex = DuplexMode.DUP_MINUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.TSQL,
            toneTenthsHz = 885
        )
        coordinator.upsertAppChannel(repeater)
        coordinator.tuneToAppChannel(repeater)
        advanceTimeBy(300L)
        runCurrent()

        assertTrue(coordinator.uiState.value.isAppChannelMode)
        assertEquals(DuplexMode.DUP_MINUS, coordinator.uiState.value.duplexMode)
        assertEquals(ToneMode.TSQL, coordinator.uiState.value.toneMode)

        transport.sent.clear()
        assertEquals(AppChannelToggleResult.EXITED, coordinator.toggleAppChannelMode())
        advanceTimeBy(200L)
        runCurrent()

        assertFalse(coordinator.uiState.value.isAppChannelMode)
        assertFalse(coordinator.uiState.value.memoryMode)
        assertEquals(439_350_000L, coordinator.uiState.value.frequencyHz)
        assertEquals(DuplexMode.SIMPLEX, coordinator.uiState.value.duplexMode)
        assertEquals(ToneMode.OFF, coordinator.uiState.value.toneMode)

        // 严禁改写频率(0x05)或写入机内 MEMO(0x1A)
        assertFalse(transport.sent.any { it.command == 0x05 || it.command == 0x1A })
        // 过滤连接初期并发下发的只读查询帧（data 为空），严格核验 4 条退出清理写指令字节与顺序
        val writeFrames = transport.sent.filter { it.data.isNotEmpty() }
        assertEquals(
            listOf(
                listOf(0x0F, 0x10),
                listOf(0x16, 0x42, 0x00),
                listOf(0x16, 0x43, 0x00),
                listOf(0x16, 0x4B, 0x00)
            ),
            writeFrames.map { f ->
                buildList {
                    add(f.command)
                    f.subCommand?.let { add(it) }
                    f.data.forEach { add(it.toInt() and 0xFF) }
                }
            }
        )
    }

    @Test
    fun `switching from repeater channel to simplex channel sends 0x0F 0x10 and clears all tones`() = runTest {
        val transport = FakeCivTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(
            transport,
            TransportConfig.Bluetooth(address = "00:11:22:33:44:55", name = "IC-705")
        )
        runCurrent()

        val repeater = FavoriteChannel(
            id = "rpt-1",
            name = "中继台",
            frequencyHz = 439_460_000L,
            mode = Mode.FM,
            duplex = DuplexMode.DUP_PLUS,
            repeaterOffsetHz = 5_000_000L,
            toneMode = ToneMode.DTCS,
            dtcsCode = 23,
            dtcsPolarity = DtcsPolarity.NORMAL_NORMAL
        )
        val simplex = FavoriteChannel(
            id = "smp-1",
            name = "直频台",
            frequencyHz = 438_500_000L,
            mode = Mode.FM,
            duplex = DuplexMode.SIMPLEX,
            toneMode = ToneMode.OFF
        )
        coordinator.upsertAppChannel(repeater)
        coordinator.upsertAppChannel(simplex)

        coordinator.tuneToAppChannel(repeater)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(DuplexMode.DUP_PLUS, coordinator.uiState.value.duplexMode)
        assertEquals(ToneMode.DTCS, coordinator.uiState.value.toneMode)

        // 差量切台路径同样应发送 0x0F 0x10 与三项亚音关闭指令
        val deltaCmds = coordinator.buildFavoriteTuneCommands(coordinator.uiState.value, simplex, to = 0xA4)
        assertTrue(deltaCmds.any { it.command == 0x0F && (it.data.singleOrNull()?.toInt()?.and(0xFF)) == 0x10 })
        assertTrue(deltaCmds.any { it.command == 0x16 && it.subCommand == 0x42 && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })
        assertTrue(deltaCmds.any { it.command == 0x16 && it.subCommand == 0x43 && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })
        assertTrue(deltaCmds.any { it.command == 0x16 && it.subCommand == 0x4B && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })

        // 全量切台路径实发验证
        transport.sent.clear()
        coordinator.tuneToAppChannel(simplex)
        advanceTimeBy(300L)
        runCurrent()

        assertEquals(DuplexMode.SIMPLEX, coordinator.uiState.value.duplexMode)
        assertEquals(ToneMode.OFF, coordinator.uiState.value.toneMode)
        assertEquals(438_500_000L, coordinator.uiState.value.frequencyHz)
        assertFalse(transport.sent.any { it.command == 0x1A })
        assertTrue(transport.sent.any { it.command == 0x0F && (it.data.singleOrNull()?.toInt()?.and(0xFF)) == 0x10 })
        assertTrue(transport.sent.any { it.command == 0x16 && it.subCommand == 0x42 && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })
        assertTrue(transport.sent.any { it.command == 0x16 && it.subCommand == 0x43 && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })
        assertTrue(transport.sent.any { it.command == 0x16 && it.subCommand == 0x4B && (it.data.singleOrNull()?.toInt() ?: -1) == 0 })
    }
}
