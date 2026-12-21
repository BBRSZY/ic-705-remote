package com.ic705.app.edition

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.ic705.app.RadioSessionCoordinator
import com.ic705.audio.AudioConfig
import com.ic705.audio.LocalFileTxAudioSource
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 执法仪蓝牙（SPP + HFP SCO）本地音频槽位注入器（仅 `bodycam` 风味启用，`generic` 禁用）：
 * - 根因依据：DSJ-HECH1A1 (`msm8953`) 绕过 HAL 直接调 `tinyplay` 会因 `app_type == 0` 触发 QDSP6 `0x10bcd ADSP_EFAILED`；
 * - 现通过 Android `AudioTrack` 经 `AudioFlinger` + `audio.primary.msm8953.so` 官方 HAL 建流（自动配置合法 `App Type Cfg` 与 `8192` 增益），
 *   并按机身 `mixer_paths.xml` (`deep-buffer-playback bt-sco` / `low-latency-playback bt-sco`) 打开 `387` (`MultiMedia1`) 与 `391` (`MultiMedia5`)
 *   至 `INTERNAL_BT_SCO_RX`，同时关闭 `700` (`MultiMedia6 Mixer TERT_MI2S_TX`) 防物理麦串音、关闭 `940`/`944` 防本机喇叭外放；
 * - 严格顺序：单飞互斥 → 先离线解码 12kHz/16bit/mono PCM（非空）→ 切 `tinymix` → 发 `1C 00 01` 进 PTT → `AudioTrack` 写入播放；
 * - 播完、打断或异常退出时在 `NonCancellable` 块中停止 `AudioTrack`、恢复系统音量与混音器，并触发 `1C 00 00` 自动停发。
 */
internal class BodycamBluetoothLocalTxInjector(
    private val appContext: Context?,
    private val coordinator: RadioSessionCoordinator,
    private val scope: CoroutineScope,
    private val shell: RootShellExecutor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pcmDecoder: (uriString: String, gainDb: Int) -> ByteArray? = { uri, gainDb ->
        val ctx = requireNotNull(appContext) { "appContext is required for default pcmDecoder" }
        decodeUriTo12kMonoPcm(ctx, uri, gainDb, coordinator)
    },
    private val pcmPlayer: suspend (
        pcm12kMono: ByteArray,
        isCancelled: () -> Boolean,
        onStreamOpened: () -> Unit
    ) -> Boolean = { pcm12kMono, isCancelled, onStreamOpened ->
        val ctx = requireNotNull(appContext) { "appContext is required for default pcmPlayer" }
        playPcmViaAudioTrack(ctx, pcm12kMono, isCancelled, onStreamOpened)
    }
) {
    private val lock = Any()
    private var activeJob: Job? = null
    private val inFlight = AtomicBoolean(false)
    private val cancelledByStop = AtomicBoolean(false)

    private fun logStep(msg: String, err: Throwable? = null) {
        val line = "[$LOG_TAG] $msg"
        coordinator.logExternalMessage(line)
        runCatching {
            if (err != null) Log.e(LOG_TAG, msg, err) else Log.i(LOG_TAG, msg)
        }
    }

    fun start(
        uriString: String,
        gainDb: Int,
        onPreparedToTransmit: suspend () -> Boolean,
        onCompleted: (errorMessage: String?) -> Unit
    ) {
        if (!inFlight.compareAndSet(false, true)) {
            logStep("蓝牙音频注入已在执行中，忽略重复触发")
            return
        }
        cancelledByStop.set(false)
        val job = scope.launch(ioDispatcher) {
            var mixersSwitched = false
            var pttStarted = false
            var failureMessage: String? = null
            try {
                // 1. 先在内存完成离线解码（12kHz/16bit/mono），严禁在此前发 1C 00 01
                logStep("开始离线解码(12kHz/16bit/mono -> AudioTrack HAL -> BT_SCO): uri=$uriString")
                val t0 = System.currentTimeMillis()
                val pcmBytes = pcmDecoder(uriString, gainDb)
                val costMs = System.currentTimeMillis() - t0
                val byteLen = pcmBytes?.size ?: 0
                val durationMs = byteLen * 1000L / (AudioConfig.SAMPLE_RATE_HZ * 2L)
                logStep("解码完成: pcmBytes=$byteLen durationMs=$durationMs costMs=$costMs")

                if (cancelledByStop.get()) return@launch
                if (pcmBytes == null || byteLen <= 0) {
                    failureMessage = "蓝牙本地音频解码失败，已中止发射"
                    logStep(failureMessage!!, err = IllegalStateException("empty decoded pcm"))
                    return@launch
                }

                // 2. 切换混音器：打开 MultiMedia1(387)/MultiMedia5(391) -> INTERNAL_BT_SCO_RX，关闭 700 防物理麦串音
                val mixerPrepOut = shell.execCommand(
                    "tinymix $MIXER_BT_SCO_MM1 1 2>&1; echo RC1=\$?; " +
                        "tinymix $MIXER_BT_SCO_MM5 1 2>&1; echo RC5=\$?; " +
                        "tinymix $MIXER_MM6_TERT_MIC 0 2>&1; echo RC700=\$?; " +
                        "echo RB700=\$(tinymix $MIXER_MM6_TERT_MIC 2>&1)"
                )
                logStep("混音器预配置: ${mixerPrepOut?.replace('\n', ' ') ?: "null(su超时或失败)"}")
                if (mixerPrepOut == null ||
                    !mixerPrepOut.contains("RC1=0") ||
                    !mixerPrepOut.contains("RC5=0") ||
                    !mixerPrepOut.contains("RC700=0")
                ) {
                    failureMessage = "蓝牙混音器切换失败，已中止发射"
                    logStep(failureMessage!!, err = IllegalStateException("tinymix prep failed"))
                    return@launch
                }
                mixersSwitched = true

                if (cancelledByStop.get()) return@launch

                // 3. 音频与混音器就绪后，通知协调器发 1C 00 01 进入 PTT
                val pttOk = onPreparedToTransmit()
                if (!pttOk || cancelledByStop.get()) {
                    logStep("协调器未进入 PTT (pttOk=$pttOk cancelled=${cancelledByStop.get()})，中止播放")
                    return@launch
                }
                pttStarted = true

                // 4. 通过官方 AudioTrack (AudioFlinger HAL) 播放，并在建流后立即静默本机扬声器混音口 (940/944)
                logStep("启动 AudioTrack(STREAM_MUSIC, 12000Hz, mono) -> BT_SCO 注入")
                val playOk = pcmPlayer(
                    pcmBytes,
                    { cancelledByStop.get() },
                    {
                        val routeLockOut = shell.execCommand(
                            "tinymix $MIXER_BT_SCO_MM1 1 >/dev/null 2>&1; " +
                                "tinymix $MIXER_BT_SCO_MM5 1 >/dev/null 2>&1; " +
                                "tinymix $MIXER_SPKR_MM1 0 >/dev/null 2>&1; " +
                                "tinymix $MIXER_SPKR_MM5 0 >/dev/null 2>&1; " +
                                "echo MM1_VOL=\$(tinymix 1255 2>&1) MM5_VOL=\$(tinymix 1272 2>&1)"
                        )
                        logStep("HAL建流后锁定BT_SCO并静音本机外放: ${routeLockOut?.replace('\n', ' ') ?: "null"}")
                    }
                )
                if (!playOk && !cancelledByStop.get()) {
                    failureMessage = "蓝牙 AudioTrack 播放失败"
                    logStep(failureMessage!!, err = IllegalStateException("AudioTrack play failed"))
                } else if (!cancelledByStop.get()) {
                    logStep("AudioTrack 播放完成")
                }
            } catch (t: Throwable) {
                if (!cancelledByStop.get()) {
                    failureMessage = "蓝牙音频注入异常: ${t.message}"
                    logStep("注入异常: ${t.javaClass.simpleName}: ${t.message}", err = t)
                }
            } finally {
                withContext(NonCancellable) {
                    synchronized(lock) {
                        activeJob = null
                    }
                    if (mixersSwitched) {
                        val restoreOut = shell.execCommand(
                            "tinymix $MIXER_MM6_TERT_MIC 1 2>&1; echo R700=\$?; " +
                                "tinymix $MIXER_BT_SCO_MM1 0 2>&1; echo R387=\$?; " +
                                "tinymix $MIXER_BT_SCO_MM5 0 2>&1; echo R391=\$?"
                        )
                        logStep("恢复混音器: ${restoreOut?.replace('\n', ' ') ?: "null"}")
                    }
                    inFlight.set(false)
                    if (!cancelledByStop.get()) {
                        if (pttStarted) {
                            logStep("播完/异常触发自动停发 (1C 00 00)")
                        }
                        onCompleted(failureMessage)
                    }
                }
            }
        }
        synchronized(lock) {
            activeJob = job
        }
    }

    fun stop() {
        cancelledByStop.set(true)
        val jobToCancel: Job?
        synchronized(lock) {
            jobToCancel = activeJob
            activeJob = null
        }
        jobToCancel?.cancel()
    }

    companion object {
        const val LOG_TAG = "IC705_BT_TX"
        const val MIXER_BT_SCO_MM1 = 387 // INTERNAL_BT_SCO_RX Audio Mixer MultiMedia1
        const val MIXER_BT_SCO_MM5 = 391 // INTERNAL_BT_SCO_RX Audio Mixer MultiMedia5
        const val MIXER_MM6_TERT_MIC = 700 // MultiMedia6 Mixer TERT_MI2S_TX
        const val MIXER_SPKR_MM1 = 940 // PRI_MI2S_RX Audio Mixer MultiMedia1
        const val MIXER_SPKR_MM5 = 944 // PRI_MI2S_RX Audio Mixer MultiMedia5

        private const val FRAME_BYTES = AudioConfig.FRAME_BYTES
        private const val DECODE_HARD_TIMEOUT_MS = 5_000L
        private const val MAX_PCM_BYTES = AudioConfig.SAMPLE_RATE_HZ * 2 * 60 // 最长 60 秒安全上限
        private const val WRITE_CHUNK_BYTES = FRAME_BYTES * 2 // 40ms/块，兼顾平滑与 <40ms 打断响应
        private const val DRAIN_TAIL_MS = 160L

        internal fun decodeUriTo12kMonoPcm(
            context: Context,
            uriString: String,
            gainDb: Int,
            coordinator: RadioSessionCoordinator? = null
        ): ByteArray? {
            val source = LocalFileTxAudioSource(
                context = context.applicationContext,
                uriString = uriString,
                loopEnabled = false,
                gainDbProvider = { gainDb },
                onPlaybackEnded = null,
                realtimePacing = false,
                stopAtEndOfStream = true
            )
            val out = ByteArrayOutputStream(32_768)
            val deadlineMs = System.currentTimeMillis() + DECODE_HARD_TIMEOUT_MS
            return try {
                source.open()
                val frame = ByteArray(FRAME_BYTES)
                while (!Thread.currentThread().isInterrupted && out.size() < MAX_PCM_BYTES) {
                    if (System.currentTimeMillis() > deadlineMs) {
                        throw IllegalStateException("音频解码超时(>${DECODE_HARD_TIMEOUT_MS}ms)")
                    }
                    val n = source.readFrame(frame)
                    if (n <= 0) break
                    out.write(frame, 0, n)
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            } catch (t: Throwable) {
                val msg = "解码异常: ${t.javaClass.simpleName}: ${t.message}"
                coordinator?.logExternalMessage("[$LOG_TAG] $msg")
                runCatching { Log.e(LOG_TAG, msg, t) }
                null
            } finally {
                runCatching { source.close() }
            }
        }

        private suspend fun playPcmViaAudioTrack(
            context: Context,
            pcm12kMono: ByteArray,
            isCancelled: () -> Boolean,
            onStreamOpened: () -> Unit
        ): Boolean {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var savedMusicVol: Int? = null
            val minBuf = AudioTrack.getMinBufferSize(
                AudioConfig.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            @Suppress("DEPRECATION")
            val track = AudioTrack(
                AudioManager.STREAM_MUSIC,
                AudioConfig.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
                AudioTrack.MODE_STREAM
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return false
            }

            return try {
                if (audioManager != null) {
                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetVol = ((maxVol * 85) / 100).coerceAtLeast(1)
                    if (curVol < targetVol) {
                        savedMusicVol = curVol
                        runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
                    }
                }
                track.setVolume(1.0f)
                track.play()

                var offset = 0
                var notifiedStreamOpened = false
                while (offset < pcm12kMono.size && !isCancelled()) {
                    val toWrite = minOf(WRITE_CHUNK_BYTES, pcm12kMono.size - offset)
                    val written = track.write(pcm12kMono, offset, toWrite)
                    if (written < 0) {
                        return false
                    }
                    offset += written
                    if (!notifiedStreamOpened) {
                        notifiedStreamOpened = true
                        // 首块写入触发 AudioFlinger HAL open_output_stream 后立即静默本机喇叭并锁定 BT_SCO 混音口
                        delay(35L)
                        if (!isCancelled()) {
                            onStreamOpened()
                        }
                    }
                }
                if (!isCancelled()) {
                    delay(DRAIN_TAIL_MS)
                }
                true
            } finally {
                withContext(NonCancellable) {
                    runCatching {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.pause()
                            track.flush()
                            track.stop()
                        }
                    }
                    runCatching { track.release() }
                    if (audioManager != null && savedMusicVol != null) {
                        runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVol!!, 0) }
                    }
                }
            }
        }
    }
}
