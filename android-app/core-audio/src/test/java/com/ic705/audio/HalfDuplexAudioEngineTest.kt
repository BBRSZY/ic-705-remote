package com.ic705.audio

import com.ic705.protocol.transport.AudioTransport
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class HalfDuplexAudioEngineTest {

    private class FakeAudioTransport : AudioTransport {
        val incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
        override val incomingAudio: SharedFlow<ByteArray> = incoming
        val sentFrames = Collections.synchronizedList(mutableListOf<ByteArray>())

        override fun sendAudio(pcm: ByteArray): Boolean {
            sentFrames += pcm
            return true
        }
    }

    private class RecordingSink(private val events: MutableList<String>) : AudioPlaybackSink {
        override fun open() {
            events += "sink.open"
        }

        override fun write(pcm: ByteArray): Int = pcm.size

        override fun muteAndFlush() {
            events += "sink.muteAndFlush"
        }

        override fun unmute() {
            events += "sink.unmute"
        }

        override fun close() {
            events += "sink.close"
        }
    }

    private class RecordingSource(
        private val events: MutableList<String>,
        private val failOnRead: Boolean = false
    ) : AudioCaptureSource {
        @Volatile
        private var closed = false

        override fun open() {
            closed = false
            events += "source.open"
        }

        override fun readFrame(buffer: ByteArray): Int {
            if (closed) return -1
            if (failOnRead) return -3
            Thread.sleep(10)
            buffer.fill(0x2A)
            return buffer.size
        }

        override fun close() {
            if (!closed) {
                closed = true
                events += "source.close"
            }
        }
    }

    @Test
    fun halfDuplexEnforcesMuteBeforeCaptureAndStopBeforeUnmute() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val transport = FakeAudioTransport()
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )

        engine.start(transport)
        assertTrue(events.contains("sink.open"))

        // 1. 进入发射态：必须先 muteAndFlush，再 open source
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        Thread.sleep(50)
        val muteIdx = events.indexOf("sink.muteAndFlush")
        val openIdx = events.indexOf("source.open")
        assertTrue("muteAndFlush 必须在 source.open 之前执行，events=$events", muteIdx >= 0 && openIdx > muteIdx)
        assertTrue("发射期间应已发出上行语音帧", transport.sentFrames.isNotEmpty())

        // 2. 松开 PTT 但仍等待电台停发确认：必须先停采集，且保持静音（不能 unmute）
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = false)
        assertTrue("松开 PTT 后必须立刻关闭采集源", events.contains("source.close"))
        assertTrue("停发未确认前绝不能提前 unmute", !events.contains("sink.unmute"))

        // 3. 电台确认停发恢复接收：在 source.close 之后才调用 sink.unmute
        engine.onTxStateChanged(shouldMuteSpeaker = false, isTransmitting = false)
        val closeIdx = events.lastIndexOf("source.close")
        val unmuteIdx = events.indexOf("sink.unmute")
        assertTrue("unmute 必须在 source.close 之后执行，events=$events", unmuteIdx > closeIdx)

        engine.stop()
        assertTrue(events.contains("sink.close"))
    }

    @Test
    fun captureFailureExposesErrorInsteadOfSwallowing() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val transport = FakeAudioTransport()
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events, failOnRead = true) },
            setAudioThreadPriority = {}
        )

        engine.start(transport)
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        Thread.sleep(60)

        val err = engine.error.value
        assertNotNull("录音失败必须向外暴露明确错误", err)
        assertEquals(0, transport.sentFrames.size)
        engine.stop()
    }

    @Test
    fun manualMuteMutesSpeakerEvenInRxAndRestoresOnlyWhenBothCleared() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val transport = FakeAudioTransport()
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )

        engine.start(transport)
        engine.setManualMute(true)
        assertTrue(events.contains("sink.muteAndFlush"))

        // 手动静音期间即便处于 RX（shouldMuteSpeaker=false），也不能解除静音
        events.clear()
        engine.onTxStateChanged(shouldMuteSpeaker = false, isTransmitting = false)
        assertTrue(!events.contains("sink.unmute"))

        engine.setManualMute(false)
        assertTrue(events.contains("sink.unmute"))
        engine.stop()
    }

    @Test
    fun micPrewarmKeepsSourceOpenInRxWithoutSendingAndOpensGateOnTx() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val transport = FakeAudioTransport()
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )

        engine.setMicPrewarmEnabled(true)
        engine.start(transport)
        Thread.sleep(40)
        assertEquals("预热模式下启动时应预先打开麦克风", 1, events.count { it == "source.open" })
        assertEquals("预热守听态绝不能发送上行音频帧", 0, transport.sentFrames.size)

        // 进入发射态：直接开软门控，不再重新 open 麦克风
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        Thread.sleep(50)
        assertEquals("预热发射不应重复 open 麦克风", 1, events.count { it == "source.open" })
        assertTrue("开门后应立刻发出上行音频帧", transport.sentFrames.isNotEmpty())

        // 松开恢复接收：停止发包但保持预热，关闭预热后彻底释放
        engine.onTxStateChanged(shouldMuteSpeaker = false, isTransmitting = false)
        val countAfterRelease = transport.sentFrames.size
        Thread.sleep(35)
        assertEquals("松开后门控关闭不应继续发包", countAfterRelease, transport.sentFrames.size)
        assertEquals("开启预热时松开不应销毁麦克风", 0, events.count { it == "source.close" })

        engine.setMicPrewarmEnabled(false)
        assertTrue("关闭预热后必须释放麦克风", events.contains("source.close"))
        engine.stop()
    }

    @Test
    fun sourceOpenReadAndCloseRunStrictlyOnSameCaptureThreadWithoutCrossThreadClose() {
        val threadIds = Collections.synchronizedSet(mutableSetOf<Long>())
        val events = Collections.synchronizedList(mutableListOf<String>())
        val transport = FakeAudioTransport()

        val strictSource = object : AudioCaptureSource {
            @Volatile
            private var aborted = false
            @Volatile
            private var closed = false

            override fun open() {
                aborted = false
                closed = false
                threadIds += Thread.currentThread().id
                events += "open"
            }

            override fun readFrame(buffer: ByteArray): Int {
                threadIds += Thread.currentThread().id
                if (aborted || closed) return -1
                Thread.sleep(20)
                buffer.fill(0x11)
                return buffer.size
            }

            override fun abort() {
                aborted = true
                events += "abort"
            }

            override fun close() {
                threadIds += Thread.currentThread().id
                closed = true
                events += "close"
            }
        }

        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { strictSource },
            setAudioThreadPriority = {}
        )
        engine.setTxSource(TxAudioSourceKind.LOCAL_AUDIO_FILE) { strictSource }
        engine.start(transport)

        repeat(4) {
            threadIds.clear()
            events.clear()
            engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
            Thread.sleep(45)
            engine.onTxStateChanged(shouldMuteSpeaker = false, isTransmitting = false)
            assertEquals(
                "open/readFrame/close 必须严格在同一采集线程串行执行，实际 threadIds=$threadIds",
                1,
                threadIds.size
            )
            assertTrue("停发应先 abort 再在采集线程 close，events=$events", events.contains("abort") && events.contains("close"))
        }
        engine.stop()
    }

    @Test
    fun rxSignalPeakUpdatesStatsImmediatelyAcrossThreshold() {
        val events = mutableListOf<String>()
        val transport = FakeAudioTransport()
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )
        engine.start(transport)
        assertTrue(transport.incoming.subscriptionCount.value >= 1)

        val loudFrame = ByteArray(AudioConfig.FRAME_BYTES).apply {
            // 16bit LE 样本 = 2000 (> RX_SIGNAL_PEAK_THRESHOLD=300)
            this[0] = (2000 and 0xFF).toByte()
            this[1] = ((2000 shr 8) and 0xFF).toByte()
        }
        val quietFrame = ByteArray(AudioConfig.FRAME_BYTES).apply {
            // 16bit LE 样本 = 50 (< 300)
            this[0] = 50
            this[1] = 0
        }

        assertTrue(transport.incoming.tryEmit(loudFrame))
        val loudDeadline = System.currentTimeMillis() + 1_000L
        while (engine.stats.value.rxPeak < HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD &&
            System.currentTimeMillis() < loudDeadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(
            "收到超门限接收帧后 stats.rxPeak 应立即 >= 300，实际=${engine.stats.value.rxPeak}",
            engine.stats.value.rxPeak >= HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD
        )

        assertTrue(transport.incoming.tryEmit(quietFrame))
        val quietDeadline = System.currentTimeMillis() + 1_000L
        while (engine.stats.value.rxPeak >= HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD &&
            System.currentTimeMillis() < quietDeadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(
            "收到静默帧后 stats.rxPeak 应回落至 < 300，实际=${engine.stats.value.rxPeak}",
            engine.stats.value.rxPeak < HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD
        )
        engine.stop()
    }

    @Test
    fun localFileSourceOpenAndReadErrorsNotifyTerminationCallback() {
        val events = mutableListOf<String>()
        val transport = FakeAudioTransport()
        val terminated = java.util.Collections.synchronizedList(mutableListOf<String>())
        val openFailSource = object : AudioCaptureSource {
            override fun open() {
                events += "open-fail"
                throw IllegalStateException("文件无法解码")
            }
            override fun readFrame(buffer: ByteArray): Int = -1
            override fun close() {
                events += "close-fail"
            }
        }
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )
        engine.setOnCustomTxSourceTerminated { reason -> terminated += reason }
        engine.setTxSource(TxAudioSourceKind.LOCAL_AUDIO_FILE) { openFailSource }
        engine.start(transport)

        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        val deadline1 = System.currentTimeMillis() + 1_000L
        while (terminated.isEmpty() && System.currentTimeMillis() < deadline1) {
            Thread.sleep(10)
        }
        assertEquals(1, terminated.size)
        assertTrue(terminated[0].contains("文件无法解码"))
        engine.onTxStateChanged(shouldMuteSpeaker = false, isTransmitting = false)

        // 再测 readFrame 返回负数错误码
        terminated.clear()
        val readErrSource = object : AudioCaptureSource {
            override fun open() = Unit
            override fun readFrame(buffer: ByteArray): Int = -3
            override fun close() {
                events += "close-read-err"
            }
        }
        engine.setTxSource(TxAudioSourceKind.LOCAL_AUDIO_FILE) { readErrSource }
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        val deadline2 = System.currentTimeMillis() + 1_000L
        while (terminated.isEmpty() && System.currentTimeMillis() < deadline2) {
            Thread.sleep(10)
        }
        assertEquals(1, terminated.size)
        assertTrue(terminated[0].contains("-3"))
        engine.stop()
    }

    @Test
    fun cancelTailAndResumeMicDoesNotReopenLocalFileSource() {
        val events = mutableListOf<String>()
        val transport = FakeAudioTransport()
        val openCount = java.util.concurrent.atomic.AtomicInteger(0)
        val tailFinished = java.util.concurrent.atomic.AtomicInteger(0)
        val localSource = object : AudioCaptureSource {
            @Volatile private var stopped = false
            override fun open() {
                openCount.incrementAndGet()
            }
            override fun readFrame(buffer: ByteArray): Int {
                if (stopped) return -1
                Thread.sleep(10)
                buffer.fill(1)
                return buffer.size
            }
            override fun abort() {
                stopped = true
            }
            override fun close() {
                stopped = true
            }
        }
        val engine = HalfDuplexAudioEngine(
            sinkFactory = { RecordingSink(events) },
            sourceFactory = { RecordingSource(events) },
            setAudioThreadPriority = {}
        )
        engine.setTxSource(TxAudioSourceKind.LOCAL_AUDIO_FILE) { localSource }
        engine.start(transport)
        engine.onTxStateChanged(shouldMuteSpeaker = true, isTransmitting = true)
        Thread.sleep(30)
        assertEquals(1, openCount.get())

        val tailFrames = List(10) { ByteArray(AudioConfig.FRAME_BYTES) }
        assertTrue(engine.startTailFrames(tailFrames) { tailFinished.incrementAndGet() })
        Thread.sleep(25)
        engine.cancelTailAndResumeMic()
        val deadline = System.currentTimeMillis() + 1_000L
        while (tailFinished.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("本地文件源在尾音取消时不得被重新打开", 1, openCount.get())
        assertEquals(1, tailFinished.get())
        engine.stop()
    }
}
