package com.ic705.app

import com.ic705.audio.QsoWavRecorder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceReplayIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `bluetooth or non-wifi mode rejects replay and recording with clear message`() = runTest {
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null
        )
        val feedbacks = mutableListOf<String>()
        coordinator.onLearnFeedback = { feedbacks.add(it) }

        assertFalse(coordinator.isWifiAudioModeReady())
        assertFalse(coordinator.replayRecentSeconds(15))
        assertFalse(coordinator.toggleQsoRecording())

        assertEquals(2, feedbacks.size)
        assertTrue(feedbacks.all { it.contains("仅 Wi-Fi 语音模式支持瞬时回放与通联录音") })
    }

    @Test
    fun `refreshQsoRecordings lists wav files with duration and deletes cleanly`() = runTest {
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null
        )
        val qsoDir = File(tempFolder.root, "IC705_QSO").apply { mkdirs() }
        coordinator.qsoRecordingsDir = qsoDir

        val wavFile = File(qsoDir, "20261211_170000_14270000_USB.wav")
        val rec = QsoWavRecorder()
        rec.start(wavFile)
        rec.writePcm(ByteArray(48_000)) // 2 秒 @ 12kHz 16bit mono
        rec.stop()

        coordinator.refreshQsoRecordings()
        val list = coordinator.uiState.value.qsoRecordings
        assertEquals(1, list.size)
        assertEquals(wavFile.name, list.first().name)
        assertEquals(2L, list.first().durationSec)

        coordinator.deleteQsoRecording(wavFile)
        assertTrue(coordinator.uiState.value.qsoRecordings.isEmpty())
        assertEquals(0L, coordinator.uiState.value.qsoTotalSizeBytes)
        assertFalse(wavFile.exists())
    }

    @Test
    fun `qso storage warning triggers on quota and low free space`() {
        assertEquals(null, RadioSessionCoordinator.buildQsoStorageWarning(10L * 1024L * 1024L, 500L * 1024L * 1024L))
        assertTrue(
            RadioSessionCoordinator.buildQsoStorageWarning(
                RadioSessionCoordinator.QSO_SOFT_QUOTA_BYTES,
                500L * 1024L * 1024L
            )?.contains("建议导出清理") == true
        )
        assertTrue(
            RadioSessionCoordinator.buildQsoStorageWarning(
                10L * 1024L * 1024L,
                20L * 1024L * 1024L
            )?.contains("剩余空间仅 20 MB") == true
        )
    }

    @Test
    fun `export and import channel library supports merge and overwrite`() = runTest {
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null
        )
        val existing = com.ic705.protocol.favorites.FavoriteChannel(
            id = "e1",
            name = "既有中继",
            frequencyHz = 439_460_000L,
            mode = com.ic705.protocol.civ.Mode.FM
        )
        coordinator.upsertAppChannel(existing)

        val backup = com.ic705.protocol.favorites.ChannelLibrary(
            groups = listOf(com.ic705.protocol.favorites.ChannelGroup("g2", "备份组")),
            channels = listOf(
                com.ic705.protocol.favorites.FavoriteChannel(
                    id = "b1",
                    name = "备份中继",
                    frequencyHz = 145_650_000L,
                    mode = com.ic705.protocol.civ.Mode.FM,
                    groupId = "g2"
                )
            )
        )
        val (mergedGroups, mergedChannels) = coordinator.importChannelLibrary(backup, overwrite = false)
        assertEquals(2, mergedGroups)
        assertEquals(2, mergedChannels)

        val exportedJson = coordinator.exportChannelLibraryJson()
        val decoded = com.ic705.protocol.favorites.ChannelLibraryJson.decodeStrict(exportedJson)
        assertEquals(2, decoded?.channels?.size)

        val (overGroups, overChannels) = coordinator.importChannelLibrary(backup, overwrite = true)
        assertEquals(1, overGroups)
        assertEquals(1, overChannels)
        assertEquals("备份中继", coordinator.uiState.value.channelLibrary.channels.single().name)
    }
}
