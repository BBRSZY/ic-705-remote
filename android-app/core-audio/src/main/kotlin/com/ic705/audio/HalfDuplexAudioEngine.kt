package com.ic705.audio

import android.os.Process
import com.ic705.protocol.transport.AudioTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicReference

data class QsoRecordingState(
    val isRecording: Boolean = false,
    val file: File? = null,
    val writtenBytes: Long = 0L,
    val durationMs: Long = 0L
)

/**
 * 阶段 4 半双工双向语音引擎。
 *
 * 严格遵循以下安全时序（由 [TxController.shouldMuteSpeaker] 与发射态共同驱动）：
 * 1. 进入发射态：先 [AudioPlaybackSink.muteAndFlush] + 清空接收缓冲，再启动上行采集发送；
 * 2. 退出发射态（松开 PTT 待电台确认停发）：先停采集并释放麦克风，保持喇叭静音；
 * 3. 电台确认停发恢复接收：清空残留旧帧后再恢复喇叭出声。
 */
class HalfDuplexAudioEngine(
    private val sinkFactory: () -> AudioPlaybackSink = { AndroidAudioTrackSink() },
    private val sourceFactory: () -> AudioCaptureSource = { AndroidAudioRecordSource() },
    private val rxBuffer: BoundedAudioBuffer = BoundedAudioBuffer(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val setAudioThreadPriority: () -> Unit = {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Throwable) {
            // 纯 JVM 单测环境无 android.os.Process 实现时跳过
        }
    }
) {
    private val stateLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var capturing = false

    @Volatile
    private var currentMuteSpeaker = false

    @Volatile
    private var manualMuteSpeaker = false

    @Volatile
    private var currentCaptureMic = false

    @Volatile
    private var micPrewarmEnabled = false

    @Volatile
    private var txAudioGateOpen = false

    @Volatile
    private var replayActive = false

    private val effectiveMuteSpeaker: Boolean
        get() = currentMuteSpeaker || manualMuteSpeaker

    private var activeTransport: AudioTransport? = null
    private var rxCollectJob: Job? = null
    private var playbackThread: Thread? = null
    private var captureThread: Thread? = null
    private var replayThread: Thread? = null

    val ringBuffer = PcmRingBuffer()
    private val wavRecorder = QsoWavRecorder()
    val replayController = InstantReplayController(
        onInterruptPlayback = {
            replayActive = false
            replayThread?.interrupt()
            sink?.muteAndFlush()
            if (!effectiveMuteSpeaker && running) {
                sink?.unmute()
            }
        }
    )

    private val _recordingState = MutableStateFlow(QsoRecordingState())
    val recordingState: StateFlow<QsoRecordingState> = _recordingState.asStateFlow()

    @Volatile
    private var txSourceKind: TxAudioSourceKind = TxAudioSourceKind.MIC

    @Volatile
    private var customSourceFactory: (() -> AudioCaptureSource)? = null

    private var sink: AudioPlaybackSink? = null
    private val sourceRef = AtomicReference<AudioCaptureSource?>(null)

    private val _stats = MutableStateFlow(AudioStats())
    val stats: StateFlow<AudioStats> = _stats.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun start(transport: AudioTransport) {
        synchronized(stateLock) {
            stopInternal()
            _error.value = null
            rxBuffer.resetAll()
            _stats.value = AudioStats()

            val newSink = sinkFactory()
            try {
                newSink.open()
            } catch (t: Throwable) {
                newSink.close()
                _error.value = t.message ?: "音频播放初始化失败"
                return
            }

            sink = newSink
            activeTransport = transport
            running = true
            ringBuffer.clear()

            rxCollectJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var rxTick = 0
                var lastRxSignalActive = false
                transport.incomingAudio.collect { pcm ->
                    if (!currentMuteSpeaker) {
                        val peak = computePeakPcm16Le(pcm)
                        ringBuffer.write(pcm)
                        writeQsoPcmIfRecording(pcm)
                        if (!effectiveMuteSpeaker && !replayActive) {
                            rxBuffer.offer(pcm, peak)
                        } else {
                            rxBuffer.recordRxPeak(peak)
                        }
                        val signalActive = peak >= RX_SIGNAL_PEAK_THRESHOLD
                        if (signalActive != lastRxSignalActive || ++rxTick % 10 == 0) {
                            lastRxSignalActive = signalActive
                            _stats.value = rxBuffer.snapshotAndResetRxPeak()
                        }
                    }
                }
            }

            val pbThread = Thread({
                setAudioThreadPriority()
                playbackLoop(newSink)
            }, "ic705-audio-rx")
            playbackThread = pbThread
            pbThread.start()

            // 若启动时刚好已处于静音/发射态或开启了麦克风预热，立即同步状态
            if (effectiveMuteSpeaker || currentCaptureMic || micPrewarmEnabled) {
                applyHalfDuplexLocked(effectiveMuteSpeaker, currentCaptureMic)
            }
        }
    }

    fun setMicPrewarmEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            if (micPrewarmEnabled == enabled) return
            micPrewarmEnabled = enabled
            if (!running) return
            applyHalfDuplexLocked(effectiveMuteSpeaker, currentCaptureMic)
        }
    }

    fun setTxSource(kind: TxAudioSourceKind, customFactory: (() -> AudioCaptureSource)? = null) {
        synchronized(stateLock) {
            txSourceKind = kind
            customSourceFactory = if (kind == TxAudioSourceKind.MIC) null else customFactory
            if (!running) return
            // 若当前处于预热状态且切出麦克风，或切回麦克风开启预热，同步启停采集
            if (!currentCaptureMic) {
                applyHalfDuplexLocked(effectiveMuteSpeaker, false)
            }
        }
    }

    fun setManualMute(muted: Boolean) {
        synchronized(stateLock) {
            manualMuteSpeaker = muted
            if (!running) return
            applyHalfDuplexLocked(effectiveMuteSpeaker, currentCaptureMic)
        }
    }

    fun onTxStateChanged(shouldMuteSpeaker: Boolean, isTransmitting: Boolean) {
        if (shouldMuteSpeaker || isTransmitting) {
            replayController.onPttPressed()
        } else {
            replayController.onPttReleased()
        }
        synchronized(stateLock) {
            currentMuteSpeaker = shouldMuteSpeaker
            currentCaptureMic = isTransmitting
            if (!running) return
            applyHalfDuplexLocked(effectiveMuteSpeaker, isTransmitting)
        }
    }

    fun snapshotRecentPcm(seconds: Int): ByteArray = ringBuffer.snapshotLastSeconds(seconds)

    fun startQsoRecording(outputFile: File): Boolean {
        synchronized(stateLock) {
            if (!running) return false
            return try {
                wavRecorder.start(outputFile)
                _recordingState.value = QsoRecordingState(
                    isRecording = true,
                    file = outputFile,
                    writtenBytes = 0L,
                    durationMs = 0L
                )
                true
            } catch (t: Throwable) {
                _error.value = "通联录音启动失败：${t.message}"
                false
            }
        }
    }

    fun stopQsoRecording(): File? {
        synchronized(stateLock) {
            val finished = wavRecorder.stop()
            _recordingState.value = QsoRecordingState(isRecording = false)
            return finished
        }
    }

    fun startPcmReplay(pcm: ByteArray): Boolean {
        val activeSink: AudioPlaybackSink
        val token: Long
        synchronized(stateLock) {
            if (!running) return false
            activeSink = sink ?: return false
            if (currentMuteSpeaker || currentCaptureMic) {
                replayController.onPttPressed()
                return false
            }
            stopReplayThreadLocked()
            token = replayController.tryBeginReplay(pcm.size) ?: return false
            replayActive = true
            rxBuffer.clear()
            activeSink.unmute()
        }
        val thread = Thread({
            setAudioThreadPriority()
            var offset = 0
            try {
                while (running && replayActive && replayController.isPlaying(token) && offset < pcm.size) {
                    val len = minOf(AudioConfig.FRAME_BYTES, pcm.size - offset)
                    val chunk = if (offset == 0 && len == pcm.size) pcm else pcm.copyOfRange(offset, offset + len)
                    activeSink.write(chunk)
                    offset += len
                }
            } finally {
                replayActive = false
                replayController.finishReplay(token)
            }
        }, "ic705-audio-replay")
        replayThread = thread
        thread.start()
        return true
    }

    fun stopReplay() {
        synchronized(stateLock) {
            stopReplayThreadLocked()
        }
    }

    private fun stopReplayThreadLocked() {
        replayActive = false
        replayController.finishReplay()
        val rt = replayThread
        replayThread = null
        rt?.interrupt()
        if (rt != null && rt !== Thread.currentThread()) {
            try {
                rt.join(200)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun writeQsoPcmIfRecording(pcm: ByteArray) {
        if (!wavRecorder.isRecording()) return
        runCatching {
            wavRecorder.writePcm(pcm)
            val bytes = wavRecorder.writtenDataBytes()
            val bytesPerSec = AudioConfig.SAMPLE_RATE_HZ * AudioConfig.CHANNELS * AudioConfig.BYTES_PER_SAMPLE
            val durationMs = if (bytesPerSec > 0) (bytes * 1000L) / bytesPerSec else 0L
            _recordingState.value = _recordingState.value.copy(
                writtenBytes = bytes,
                durationMs = durationMs
            )
        }
    }

    fun stop() {
        synchronized(stateLock) {
            currentMuteSpeaker = false
            manualMuteSpeaker = false
            currentCaptureMic = false
            stopInternal()
        }
    }

    private fun applyHalfDuplexLocked(muteSpeaker: Boolean, captureMic: Boolean) {
        val allowPrewarm = txSourceKind == TxAudioSourceKind.MIC && micPrewarmEnabled
        val shouldKeepSourceOpen = captureMic || allowPrewarm
        if (muteSpeaker) {
            // 先彻底静音并清掉喇叭残留缓冲，再决定是否放行/起录上行语音
            sink?.muteAndFlush()
            rxBuffer.clear()
            _stats.value = rxBuffer.snapshot()
            if (captureMic) {
                if (!capturing) {
                    startCaptureLocked()
                }
                txAudioGateOpen = capturing
            } else {
                txAudioGateOpen = false
                if (!shouldKeepSourceOpen && (capturing || sourceRef.get() != null)) {
                    stopCaptureLocked()
                }
            }
        } else {
            // 恢复接收态前，必须先关断上行发送门控（非预热模式同时停止采集），再恢复喇叭
            txAudioGateOpen = false
            if (!shouldKeepSourceOpen && (capturing || sourceRef.get() != null)) {
                stopCaptureLocked()
            } else if (shouldKeepSourceOpen && !capturing) {
                startCaptureLocked()
            }
            rxBuffer.clear()
            sink?.unmute()
            _stats.value = rxBuffer.snapshot()
        }
    }

    private fun startCaptureLocked() {
        stopCaptureLocked()
        val transport = activeTransport ?: return
        val activeKind = txSourceKind
        val factory = if (activeKind == TxAudioSourceKind.MIC) {
            sourceFactory
        } else {
            customSourceFactory ?: sourceFactory
        }
        val newSource = factory()
        // open() / readFrame() / close() 全部移入采集线程串行执行，避免阻塞主线程及 MediaCodec 跨线程并发崩溃
        sourceRef.set(newSource)
        capturing = true
        val thread = Thread({
            setAudioThreadPriority()
            captureLoop(newSource, activeKind, transport)
        }, "ic705-audio-tx")
        captureThread = thread
        thread.start()
    }

    private fun stopCaptureLocked() {
        txAudioGateOpen = false
        capturing = false
        val src = sourceRef.getAndSet(null)
        val thread = captureThread
        captureThread = null
        // 先发送非销毁型中断信号并打断 sleep，再等待采集线程自行在 finally 中安全 close()
        src?.abort()
        thread?.interrupt()
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (thread.isAlive) {
                src?.close()
            }
        } else if (thread == null) {
            src?.close()
        }
    }

    private fun stopInternal() {
        running = false
        stopReplayThreadLocked()
        if (wavRecorder.isRecording()) {
            runCatching { wavRecorder.stop() }
        }
        _recordingState.value = QsoRecordingState(isRecording = false)
        stopCaptureLocked()
        rxCollectJob?.cancel()
        rxCollectJob = null
        activeTransport = null

        val pb = playbackThread
        playbackThread = null
        val sk = sink
        sink = null
        sk?.close()
        if (pb != null && pb !== Thread.currentThread()) {
            try {
                pb.join(300)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        rxBuffer.clear()
    }

    private fun playbackLoop(activeSink: AudioPlaybackSink) {
        var pbTick = 0
        while (running) {
            if (effectiveMuteSpeaker || replayActive) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            val frame = rxBuffer.poll()
            if (frame != null) {
                activeSink.write(frame)
                if (++pbTick % 10 == 0) {
                    _stats.value = rxBuffer.snapshot()
                }
            } else {
                try {
                    Thread.sleep(3)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun captureLoop(
        activeSource: AudioCaptureSource,
        activeKind: TxAudioSourceKind,
        transport: AudioTransport
    ) {
        val label = when (activeKind) {
            TxAudioSourceKind.MIC -> "麦克风"
            TxAudioSourceKind.LOCAL_AUDIO_FILE -> "本地音频文件"
            TxAudioSourceKind.APP_PLAYBACK_BRIDGE -> "应用音频桥接"
        }
        val buf = ByteArray(AudioConfig.FRAME_BYTES)
        var zeroReads = 0
        var txTick = 0
        try {
            try {
                activeSource.open()
            } catch (t: Throwable) {
                if (running && capturing) {
                    _error.value = t.message ?: "${label}初始化失败"
                }
                return
            }
            while (running && capturing) {
                val read = try {
                    activeSource.readFrame(buf)
                } catch (t: Throwable) {
                    if (running && capturing) {
                        _error.value = "${label}读取异常：${t.message}"
                    }
                    break
                }
                if (read < 0) {
                    if (running && capturing) {
                        _error.value = "${label}采集出错（错误码 $read，可能被其他应用占用）"
                    }
                    break
                }
                if (read == 0) {
                    zeroReads++
                    if (zeroReads >= 25) {
                        _error.value = "麦克风连续无数据（可能被其他应用占用）"
                        break
                    }
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                zeroReads = 0
                if (!txAudioGateOpen) {
                    // 预热守听态：仅读空硬件缓冲保持低延迟热机，不发网包
                    continue
                }
                val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                val peak = computePeakPcm16Le(payload)
                if (transport.sendAudio(payload)) {
                    rxBuffer.recordTxFrame(peak)
                    writeQsoPcmIfRecording(payload)
                } else {
                    rxBuffer.recordTxFailed()
                }
                if (++txTick % 5 == 0) {
                    _stats.value = rxBuffer.snapshot()
                }
            }
        } finally {
            // 无论正常停发还是异常退出，统一在采集线程释放 activeSource，彻底杜绝跨线程并发释放
            capturing = false
            activeSource.close()
            sourceRef.compareAndSet(activeSource, null)
            _stats.value = rxBuffer.snapshot()
        }
    }

    private fun computePeakPcm16Le(pcm: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val abs = if (s < 0) -s else s
            if (abs > max) max = abs
            i += 2
        }
        return max
    }

    companion object {
        const val RX_SIGNAL_PEAK_THRESHOLD = 300
    }
}
