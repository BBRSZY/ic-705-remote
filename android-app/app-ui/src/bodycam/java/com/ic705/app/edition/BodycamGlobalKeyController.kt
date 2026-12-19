package com.ic705.app.edition

import com.ic705.app.RadioSessionCoordinator
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.HardwarePttDispatcher
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

data class BodycamR2UiState(
    val globalKernelKeysEnabled: Boolean = true,
    val fnKey: BodycamFnKeyConfig = BodycamFnKeyConfig(),
    val learningFnKey: Boolean = false,
    val learningComboSlot: Int? = null,
    val comboSlots: List<BodycamComboSlotConfig> = (1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT).map {
        BodycamComboSlotConfig(it)
    }
)

/**
 * 执法仪 R2 底层 `/dev/input/event1`（及 `event0`）全局物理按键接管与自由录键 Fn 组合控制器：
 * - 录键交互完全对齐「连接设置」：支持直接按键录制 Fn 修饰键与 4 个组合目标槽位（如 KEYCODE_MEDIA_RECORD(130)）；
 * - 统一处理内核流与 Android 前台/广播流，并在 100ms 窗口内双向去重防双触发；
 * - 主 PTT(286) 与系统 HOME(3)/BACK(4)/POWER(26) 禁止被录制为 Fn 或组合键，保留原厂主 PTT 发射通路。
 */
class BodycamGlobalKeyController(
    private val coordinator: RadioSessionCoordinator,
    private val dispatchMain: (() -> Unit) -> Unit,
    private val dispatchMainDelayed: (Long, () -> Unit) -> Unit = { _, block -> dispatchMain(block) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val suBinary: String = "su",
    private val onConfigChanged: ((Boolean, BodycamFnKeyConfig, List<BodycamComboSlotConfig>) -> Unit)? = null,
    private val onKernelMappingLearned: ((LearnedKernelMapping) -> Unit)? = null
) {
    private val stateLock = Any()

    private val _uiState = MutableStateFlow(BodycamR2UiState())
    val uiState: StateFlow<BodycamR2UiState> = _uiState.asStateFlow()

    private val _feedback = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val feedback: SharedFlow<String> = _feedback.asSharedFlow()

    @Volatile
    private var globalEnabled: Boolean = true

    @Volatile
    private var running: Boolean = false

    private var fnKey: BodycamFnKeyConfig = BodycamFnKeyConfig()
    private val comboSlots = linkedMapOf<Int, BodycamComboSlotConfig>().apply {
        for (i in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) {
            put(i, BodycamComboSlotConfig(i))
        }
    }

    private var learningFnKey: Boolean = false
    private var learningComboSlot: Int? = null

    private var fnDown: Boolean = false
    private var fnUsedAsCombo: Boolean = false
    private val comboConsumedKeyCodes = mutableSetOf<Int>()

    // 统一去重窗口：(keyCode, isDown) -> timestampMs（覆盖内核 + 前台 + 厂商广播三路到达）
    private val recentDispatches = ConcurrentHashMap<Pair<Int, Boolean>, Long>()

    // 录键期间捕捉到的最近一个内核原始键事件，用于自动关联未知 Android KeyCode ↔ Linux Code
    private var lastRawKernelTouch: Triple<String, Int, Long>? = null
    private val dynamicKernelMappings = ConcurrentHashMap<Pair<String, Int>, Pair<Int, String>>()
    private val bypassInterceptLocal = ThreadLocal<Boolean>()

    private val readerProcesses = mutableListOf<Process>()
    private val readerThreads = mutableListOf<Thread>()

    fun restore(
        enabled: Boolean,
        fnConfig: BodycamFnKeyConfig,
        slots: List<BodycamComboSlotConfig>,
        learnedMappings: List<LearnedKernelMapping> = emptyList()
    ) {
        synchronized(stateLock) {
            globalEnabled = enabled
            fnKey = fnConfig
            for (i in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) {
                comboSlots[i] = slots.firstOrNull { it.slotIndex == i } ?: BodycamComboSlotConfig(i)
            }
            dynamicKernelMappings.clear()
            for (m in learnedMappings) {
                dynamicKernelMappings[m.devicePath to m.linuxCode] = m.androidKeyCode to m.androidKeyName
            }
            if (!enabled) {
                resetRuntimeKeyStateLocked()
            }
            publishUiStateLocked()
        }
        if (enabled) {
            startReaders()
        } else {
            stopReaders()
        }
    }

    fun setGlobalEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            globalEnabled = enabled
            if (!enabled) {
                resetRuntimeKeyStateLocked()
            }
            publishUiStateLocked()
            notifyConfigChangedLocked()
        }
        if (enabled) {
            startReaders()
        } else {
            stopReaders()
        }
    }

    fun toggleLearnFnKey(): Boolean {
        synchronized(stateLock) {
            coordinator.cancelAnyKeyLearning()
            learningComboSlot = null
            learningFnKey = !learningFnKey
            publishUiStateLocked()
            return learningFnKey
        }
    }

    fun clearFnKey() {
        synchronized(stateLock) {
            learningFnKey = false
            fnKey = BodycamFnKeyConfig()
            fnDown = false
            fnUsedAsCombo = false
            publishUiStateLocked()
            notifyConfigChangedLocked()
        }
    }

    fun toggleLearnComboSlot(slotIndex: Int): Boolean {
        if (slotIndex !in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) return false
        synchronized(stateLock) {
            coordinator.cancelAnyKeyLearning()
            learningFnKey = false
            learningComboSlot = if (learningComboSlot == slotIndex) null else slotIndex
            publishUiStateLocked()
            return learningComboSlot != null
        }
    }

    fun clearComboSlotKey(slotIndex: Int) {
        if (slotIndex !in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) return
        synchronized(stateLock) {
            val cur = comboSlots[slotIndex] ?: BodycamComboSlotConfig(slotIndex)
            comboSlots[slotIndex] = cur.copy(keyCode = null, keyName = null)
            if (learningComboSlot == slotIndex) {
                learningComboSlot = null
            }
            publishUiStateLocked()
            notifyConfigChangedLocked()
        }
    }

    fun setComboSlotAction(slotIndex: Int, action: CustomKeyAction) {
        if (slotIndex !in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) return
        synchronized(stateLock) {
            val cur = comboSlots[slotIndex] ?: BodycamComboSlotConfig(slotIndex)
            comboSlots[slotIndex] = cur.copy(action = action)
            publishUiStateLocked()
            notifyConfigChangedLocked()
        }
    }

    fun cancelLearning() {
        synchronized(stateLock) {
            if (!learningFnKey && learningComboSlot == null) return
            learningFnKey = false
            learningComboSlot = null
            publishUiStateLocked()
        }
    }

    fun startReaders() {
        synchronized(stateLock) {
            if (!globalEnabled || running) return
            running = true
        }
        startDeviceReader(BodycamPhysicalKey.EVENT_MATRIX_KEYPAD, "ic705-r2-ev1")
        startDeviceReader(BodycamPhysicalKey.EVENT_QPNP_PON, "ic705-r2-ev0")
    }

    fun stopReaders() {
        val procs: List<Process>
        synchronized(stateLock) {
            running = false
            resetRuntimeKeyStateLocked()
            procs = readerProcesses.toList()
            readerProcesses.clear()
            readerThreads.clear()
        }
        for (p in procs) {
            try {
                p.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 来自 Android 前台 `dispatchKeyEvent` 或 `VendorKeyBroadcastReceiver` 的事件先经此入口：
     * 1) 若 100ms 内内核流刚处理过同一按键同一方向，直接拦截防双触发；
     * 2) 若当前正在录制 R2 Fn 键或组合目标键，直接用 Android 真实键码完成录制（顺便关联最近的内核物理键码）；
     * 3) 若正在使用 Fn 组合键（例如正在按住 Fn，再按了某颗只走 Android 路径的键），也由 R2 状态机消费。
     */
    fun interceptAndroidKeyEvent(event: PttKeyEvent): Boolean {
        if (bypassInterceptLocal.get() == true) {
            return false
        }
        val now = clockMs()
        if (HardwarePttDispatcher.isPrimaryPttKey(event.keyCode, event.keyName) ||
            isPrimaryPttMatched(event.keyCode)
        ) {
            return false
        }

        val isLearningR2: Boolean
        val isComboInterceptActive: Boolean
        synchronized(stateLock) {
            isLearningR2 = learningFnKey || learningComboSlot != null
            isComboInterceptActive = globalEnabled && (fnKey.keyCode == event.keyCode || fnDown || event.keyCode in comboConsumedKeyCodes)
        }

        if (isLearningR2) {
            if (event.isDown && event.repeatCount == 0) {
                tryBindRecentKernelMapping(event.keyCode, event.keyName, now)
                handleLearningKey(event.keyCode, event.keyName)
            }
            return true
        }

        // 若正在进行单键通道录键（连接设置），记录内核映射并让原通道录键继续处理
        val uiState = coordinator.uiState.value
        if (uiState.learningPrimaryPtt || uiState.learningSlot != null) {
            if (event.isDown && event.repeatCount == 0) {
                tryBindRecentKernelMapping(event.keyCode, event.keyName, now)
            }
            val key = event.keyCode to event.isDown
            val prevAt = recentDispatches[key]
            if (prevAt != null && now - prevAt <= DEDUP_WINDOW_MS) {
                return true
            }
            return false
        }

        if (!globalEnabled) return false

        // 150ms 统一去重：若刚处理过此按键同方向（内核或 Android 任一路径），拦截重复到达
        val key = event.keyCode to event.isDown
        val prevAt = recentDispatches[key]
        if (prevAt != null && now - prevAt <= DEDUP_WINDOW_MS) {
            return true
        }

        // 若该键参与了 R2 Fn / 组合状态机（即使没有内核流，也能在前台/广播下正常触发 Fn 组合）
        if (isComboInterceptActive) {
            if (event.isDown && event.repeatCount > 0) return true
            recentDispatches[key] = now
            processRuntimeKey(event.keyCode, event.keyName, event.isDown)
            return true
        }

        return false
    }

    internal fun onKernelInputEvent(devicePath: String, kernelEvent: KernelKeyEvent) {
        val now = clockMs()
        if (isPrimaryPttKernelCode(devicePath, kernelEvent.code)) {
            return
        }
        if (kernelEvent.isDown) {
            synchronized(stateLock) {
                lastRawKernelTouch = Triple(devicePath, kernelEvent.code, now)
            }
        }

        val resolved = resolveKernelToAndroid(devicePath, kernelEvent.code) ?: return
        val (androidCode, androidName) = resolved

        val isLearningR2 = synchronized(stateLock) { learningFnKey || learningComboSlot != null }
        if (isLearningR2) {
            if (kernelEvent.isDown) {
                // 等待 60ms 优先让 Android 前台/广播真实键码（如 130 KEYCODE_MEDIA_RECORD）完成录键并建立关联；
                // 若 60ms 内 Android 层无事件（如纯内核键 SOS），再以内核解析键兜底完成录键。
                recentDispatches[androidCode to true] = now
                dispatchMainDelayed(LEARNING_ANDROID_GRACE_MS) {
                    val stillLearning = synchronized(stateLock) { learningFnKey || learningComboSlot != null }
                    if (stillLearning) {
                        handleLearningKey(androidCode, androidName)
                    }
                }
            }
            return
        }

        // 150ms 统一去重：若任一路径刚处理过同一按键同方向，跳过内核重复
        val dedupKey = androidCode to kernelEvent.isDown
        val prevAt = recentDispatches[dedupKey]
        if (prevAt != null && now - prevAt <= DEDUP_WINDOW_MS) {
            return
        }
        recentDispatches[dedupKey] = now

        val coordState = coordinator.uiState.value
        if (coordState.learningPrimaryPtt || coordState.learningSlot != null) {
            dispatchMain {
                forwardToCoordinatorBypassIntercept(
                    PttKeyEvent(
                        keyCode = androidCode,
                        keyName = androidName,
                        isDown = kernelEvent.isDown,
                        repeatCount = 0,
                        path = PttKeyPath.BROADCAST
                    )
                )
            }
            return
        }

        dispatchMain {
            processRuntimeKey(androidCode, androidName, kernelEvent.isDown)
        }
    }

    private fun handleLearningKey(keyCode: Int, keyName: String) {
        val feedbackMsg: String? = synchronized(stateLock) {
            if (!learningFnKey && learningComboSlot == null) return
            if (keyCode in RESERVED_SYSTEM_KEYCODES) {
                "系统按键 $keyName($keyCode) 禁止绑定"
            } else if (HardwarePttDispatcher.isPrimaryPttKey(keyCode, keyName) || isPrimaryPttMatched(keyCode)) {
                "主实体 PTT 键(${keyCode}) 保留给发射，禁止改绑"
            } else if (learningFnKey) {
                learningFnKey = false
                fnKey = BodycamFnKeyConfig(keyCode = keyCode, keyName = keyName)
                // 自动消解与组合槽位相同的键
                for (i in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) {
                    val cur = comboSlots[i] ?: continue
                    if (cur.keyCode == keyCode) {
                        comboSlots[i] = cur.copy(keyCode = null, keyName = null)
                    }
                }
                publishUiStateLocked()
                notifyConfigChangedLocked()
                "Fn 修饰键已绑定 ${fnKey.keyDisplayLabel()}"
            } else {
                val slotIdx = learningComboSlot!!
                if (fnKey.keyCode == keyCode) {
                    "该键已是 Fn 修饰键，请按其他侧键"
                } else {
                    learningComboSlot = null
                    // 若其他组合槽位已占用该键，自动清除冲突
                    for (i in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) {
                        if (i == slotIdx) continue
                        val other = comboSlots[i] ?: continue
                        if (other.keyCode == keyCode) {
                            comboSlots[i] = other.copy(keyCode = null, keyName = null)
                        }
                    }
                    val cur = comboSlots[slotIdx] ?: BodycamComboSlotConfig(slotIdx)
                    comboSlots[slotIdx] = cur.copy(keyCode = keyCode, keyName = keyName)
                    publishUiStateLocked()
                    notifyConfigChangedLocked()
                    "组合 $slotIdx 目标键已绑定 ${comboSlots[slotIdx]!!.keyDisplayLabel()}"
                }
            }
        }
        if (feedbackMsg != null) {
            coordinator.logExternalMessage("[R2录键] $feedbackMsg")
            _feedback.tryEmit(feedbackMsg)
        }
    }

    private fun processRuntimeKey(keyCode: Int, keyName: String, isDown: Boolean) {
        var comboToFire: Pair<BodycamComboSlotConfig, BodycamFnKeyConfig>? = null
        var forwardEvents: List<PttKeyEvent>? = null

        synchronized(stateLock) {
            if (!globalEnabled) return
            val fnCode = fnKey.keyCode
            if (fnCode != null && keyCode == fnCode) {
                if (isDown) {
                    fnDown = true
                    fnUsedAsCombo = false
                } else {
                    val wasCombo = fnUsedAsCombo
                    fnDown = false
                    fnUsedAsCombo = false
                    if (!wasCombo) {
                        forwardEvents = listOf(
                            PttKeyEvent(keyCode, keyName, isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST),
                            PttKeyEvent(keyCode, keyName, isDown = false, repeatCount = 0, path = PttKeyPath.BROADCAST)
                        )
                    }
                }
            } else if (fnCode != null && fnDown) {
                if (isDown) {
                    fnUsedAsCombo = true
                    comboConsumedKeyCodes += keyCode
                    val matchedSlot = comboSlots.values.firstOrNull { it.keyCode == keyCode }
                    if (matchedSlot != null && matchedSlot.action != CustomKeyAction.NONE) {
                        comboToFire = matchedSlot to fnKey
                    }
                } else {
                    comboConsumedKeyCodes.remove(keyCode)
                }
            } else {
                if (!isDown && comboConsumedKeyCodes.remove(keyCode)) {
                    // 按住期间 Fn 提前松开后，目标键松开时仅清理标记不补发单键 UP
                } else {
                    forwardEvents = listOf(
                        PttKeyEvent(keyCode, keyName, isDown = isDown, repeatCount = 0, path = PttKeyPath.BROADCAST)
                    )
                }
            }
            Unit
        }

        comboToFire?.let { (slot, fn) ->
            coordinator.logExternalMessage(
                "[R2组合键] ${fn.keyDisplayLabel()} + ${slot.keyDisplayLabel()} -> ${slot.action.label}"
            )
            coordinator.triggerCustomAction(slot.action, isRepeat = false)
        }
        forwardEvents?.forEach { ev ->
            forwardToCoordinatorBypassIntercept(ev)
        }
    }

    private fun forwardToCoordinatorBypassIntercept(event: PttKeyEvent) {
        bypassInterceptLocal.set(true)
        try {
            coordinator.onHardwareKeyEvent(event)
        } finally {
            bypassInterceptLocal.remove()
        }
    }

    private fun tryBindRecentKernelMapping(androidKeyCode: Int, androidKeyName: String, now: Long) {
        val touch = synchronized(stateLock) { lastRawKernelTouch } ?: return
        val (devicePath, linuxCode, touchedAt) = touch
        if (now - touchedAt > 400L) return
        if (isPrimaryPttKernelCode(devicePath, linuxCode)) return
        val old = dynamicKernelMappings[devicePath to linuxCode]
        if (old?.first == androidKeyCode && old.second == androidKeyName) return
        dynamicKernelMappings[devicePath to linuxCode] = androidKeyCode to androidKeyName
        onKernelMappingLearned?.invoke(
            LearnedKernelMapping(devicePath, linuxCode, androidKeyCode, androidKeyName)
        )
    }

    private fun resolveKernelToAndroid(devicePath: String, linuxCode: Int): Pair<Int, String>? {
        dynamicKernelMappings[devicePath to linuxCode]?.let { return it }
        val known = BodycamPhysicalKey.fromLinuxEvent(devicePath, linuxCode)
        if (known != null) {
            if (known == BodycamPhysicalKey.REWIND) {
                val has130 = synchronized(stateLock) {
                    fnKey.keyCode == KEYCODE_MEDIA_RECORD ||
                        comboSlots.values.any { it.keyCode == KEYCODE_MEDIA_RECORD }
                } || coordinator.uiState.value.customSlots.any { it.keyCode == KEYCODE_MEDIA_RECORD }
                if (has130) {
                    return KEYCODE_MEDIA_RECORD to "KEYCODE_MEDIA_RECORD"
                }
            }
            return known.androidKeyCode to known.androidKeyName
        }
        // 未映射过的未知 linuxCode（例如额外侧键），先以合成码兜底并在录键时自动被真实 Android KeyCode 替换关联
        return (SYNTHETIC_KERNEL_CODE_BASE + linuxCode) to "KERNEL($linuxCode)"
    }

    private fun isPrimaryPttMatched(keyCode: Int): Boolean =
        coordinator.uiState.value.primaryPtt.keyCode == keyCode

    private fun isPrimaryPttKernelCode(devicePath: String, linuxCode: Int): Boolean =
        devicePath == BodycamPhysicalKey.EVENT_MATRIX_KEYPAD && linuxCode == BodycamPhysicalKey.PTT.linuxCode

    private fun publishUiStateLocked() {
        _uiState.value = BodycamR2UiState(
            globalKernelKeysEnabled = globalEnabled,
            fnKey = fnKey,
            learningFnKey = learningFnKey,
            learningComboSlot = learningComboSlot,
            comboSlots = (1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT).map {
                comboSlots[it] ?: BodycamComboSlotConfig(it)
            }
        )
    }

    private fun notifyConfigChangedLocked() {
        val snapshotSlots = (1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT).map {
            comboSlots[it] ?: BodycamComboSlotConfig(it)
        }
        onConfigChanged?.invoke(globalEnabled, fnKey, snapshotSlots)
    }

    private fun resetRuntimeKeyStateLocked() {
        fnDown = false
        fnUsedAsCombo = false
        comboConsumedKeyCodes.clear()
        recentDispatches.clear()
        learningFnKey = false
        learningComboSlot = null
    }

    private fun startDeviceReader(devicePath: String, threadName: String) {
        val thread = Thread({
            var proc: Process? = null
            try {
                proc = ProcessBuilder(suBinary, "-c", "cat $devicePath")
                    .redirectErrorStream(false)
                    .start()
                synchronized(stateLock) {
                    if (!running) {
                        proc.destroy()
                        return@Thread
                    }
                    readerProcesses += proc
                }
                val stream: InputStream = proc.inputStream
                val buf = ByteArray(LinuxInputEventParser.INPUT_EVENT_BYTES_64)
                while (running) {
                    var offset = 0
                    while (offset < buf.size) {
                        val read = stream.read(buf, offset, buf.size - offset)
                        if (read <= 0) return@Thread
                        offset += read
                    }
                    val parsed = LinuxInputEventParser.parse64BitEvent(buf) ?: continue
                    onKernelInputEvent(devicePath, parsed)
                }
            } catch (_: Throwable) {
                // 设备退出或停止读取时正常终止
            } finally {
                try {
                    proc?.destroy()
                } catch (_: Throwable) {
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
        synchronized(stateLock) {
            readerThreads += thread
        }
    }

    companion object {
        const val DEDUP_WINDOW_MS = 150L
        const val LEARNING_ANDROID_GRACE_MS = 60L
        const val KEYCODE_MEDIA_RECORD = 130
        private const val SYNTHETIC_KERNEL_CODE_BASE = 9000
        private val RESERVED_SYSTEM_KEYCODES = setOf(3, 4, 26)
    }
}
