package com.ic705.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ReplayState {
    IDLE,
    PLAYING,
    ABORTED_BY_PTT
}

/**
 * 瞬时回放状态控制接口：强制保证 PTT 绝对优先打断回放。
 *
 * 规则：
 * - 发射（PTT 按下）期间禁止启动回放；
 * - 正在回放时收到 [onPttPressed]，立即触发 [onInterruptPlayback] 并进入 [ReplayState.ABORTED_BY_PTT]；
 * - 每次打断递增 [generation]，供异步播放线程快速自检退出。
 */
class InstantReplayController(
    private val onInterruptPlayback: () -> Unit = {}
) {
    private val lock = Any()
    private var pttActive = false
    private var generation = 0L

    private val _state = MutableStateFlow(ReplayState.IDLE)
    val state: StateFlow<ReplayState> = _state.asStateFlow()

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun isPlaying(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        _state.value == ReplayState.PLAYING &&
            !pttActive &&
            (expectedGeneration == null || expectedGeneration == generation)
    }

    /**
     * 尝试进入回放状态。若当前处于 PTT 发射态或快照为空则返回 null（拒绝回放）。
     * 成功时返回本次回放的代次 token。
     */
    fun tryBeginReplay(pcmBytes: Int): Long? = synchronized(lock) {
        if (pttActive) {
            _state.value = ReplayState.ABORTED_BY_PTT
            return null
        }
        if (pcmBytes <= 0) {
            return null
        }
        generation++
        _state.value = ReplayState.PLAYING
        return generation
    }

    /** 正常结束或用户手动停止回放。 */
    fun finishReplay(token: Long? = null) {
        var shouldStop = false
        synchronized(lock) {
            if (token != null && token != generation) return
            if (_state.value == ReplayState.PLAYING) {
                shouldStop = true
                _state.value = if (pttActive) ReplayState.ABORTED_BY_PTT else ReplayState.IDLE
            }
        }
        if (shouldStop) {
            onInterruptPlayback()
        }
    }

    /** PTT 绝对优先打断回放。 */
    fun onPttPressed() {
        var interrupted = false
        synchronized(lock) {
            pttActive = true
            generation++
            if (_state.value == ReplayState.PLAYING) {
                interrupted = true
            }
            _state.value = ReplayState.ABORTED_BY_PTT
        }
        if (interrupted) {
            onInterruptPlayback()
        }
    }

    fun onPttReleased() {
        synchronized(lock) {
            pttActive = false
            if (_state.value == ReplayState.ABORTED_BY_PTT) {
                _state.value = ReplayState.IDLE
            }
        }
    }
}
