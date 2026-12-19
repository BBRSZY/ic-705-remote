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
        assertFalse(wavFile.exists())
    }
}
