package com.ic705.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.CivLink
import com.ic705.protocol.civ.CivReassembler
import com.ic705.protocol.state.TxCommand
import com.ic705.protocol.transport.ConnectionStateMachine
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.PttCommandChannel
import com.ic705.protocol.transport.PttResultListener
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * 经典蓝牙 SPP 传输（纯 CI-V 控制通道）。
 *
 * 边界（规格要求，代码里也硬编码成能力声明）：
 *  - [capabilities] 的 audio/scope 恒为 false。IC-705 的实时频谱与语音只走 Wi-Fi UDP，
 *    蓝牙 SPP 只能读写 CI-V。界面必须按这个能力把入口藏掉，不画假按钮。
 *  - 没有登录/Token 握手：SPP 连上就是一条串口，IC-705 直接把 CI-V 字节流灌过来。
 */
class BluetoothSppTransport(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis
) : RadioTransport, PttCommandChannel {

    private val appContext = context.applicationContext

    override val kind: TransportKind = TransportKind.BLUETOOTH_SPP

    override val capabilities: TransportCapabilities = TransportCapabilities(audio = false, scope = false)

    private val _state = MutableStateFlow(LinkState.DISCONNECTED)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    /** 与 Wi-Fi 共用同一套连接状态机：合法性校验与退避策略只有一份。 */
    private val fsm = ConnectionStateMachine()

    private var txWorker: Job? = null

    private fun publishState() {
        _state.value = fsm.state
    }

    private val _logs = MutableSharedFlow<TransportLog>(extraBufferCapacity = 256)
    override val logs: SharedFlow<TransportLog> = _logs.asSharedFlow()

    private val _incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 256)
    override val incoming: SharedFlow<CivFrame> = _incoming.asSharedFlow()

    private val _heartbeats = MutableSharedFlow<Long>(extraBufferCapacity = 64)
    override val heartbeats: SharedFlow<Long> = _heartbeats.asSharedFlow()

    @Volatile
    var pttResultListener: PttResultListener? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

    private var cfg: TransportConfig.Bluetooth? = null
    private var sessionJob: Job? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var socket: BluetoothSocket? = null
    private val reassembler = CivReassembler()

    private val civLink: CivLink by lazy {
        CivLink({ frame -> send(frame) }, _incoming, defaultTimeoutMs = 1_500)
    }

    override suspend fun connect(config: TransportConfig): Boolean {
        val bt = config as? TransportConfig.Bluetooth ?: run {
            log(TransportLog.Level.ERROR, "蓝牙传输收到了错误类型的配置")
            return false
        }
        if (_state.value == LinkState.READY) return true

        cfg = bt
        stopRequested = false
        startTxWorker()
        sessionJob?.cancelAndJoin()

        val first = CompletableDeferred<Boolean>()
        sessionJob = scope.launch {
            fsm.onDisconnected()
            fsm.onConnectRequested()
            publishState()
            while (isActive && !stopRequested) {
                val opened = try {
                    openSocket(bt)
                } catch (t: Throwable) {
                    log(TransportLog.Level.ERROR, "蓝牙连接失败：${describe(t)}")
                    // 权限/适配器关闭之类的问题重试一万次也没用，直接停在 FAILED。
                    fsm.onAttemptFailed(describe(t), fatal = isFatal(t))
                    publishState()
                    null
                }
                if (opened == null) {
                    if (!first.isCompleted) first.complete(false)
                    if (fsm.state == LinkState.FAILED) break
                    delay(fsm.nextRetryDelayMs())
                    if (!isActive || stopRequested) break
                    fsm.onRetry()
                    publishState()
                    continue
                }
                socket = opened
                reassembler.reset()
                fsm.onPeerFound()
                fsm.onReady()
                publishState()
                log(TransportLog.Level.INFO, "蓝牙 SPP 已连接：${bt.name ?: bt.address}（仅控制通道）")
                if (!first.isCompleted) first.complete(true)
                val lost = readUntilClosed(opened)
                opened.closeQuietly()
                socket = null
                if (!isActive || stopRequested) break
                if (lost) log(TransportLog.Level.WARN, "蓝牙链路断开，准备重连")
                fsm.onLinkLost()
                publishState()
                delay(fsm.nextRetryDelayMs())
                if (!isActive || stopRequested) break
                fsm.onRetry()
                publishState()
            }
        }

        return withTimeoutOrNull(15_000) { first.await() } ?: false
    }

    override suspend fun disconnect() {
        stopRequested = true
        // 先关 socket：readUntilClosed 卡在阻塞 read() 上，单靠 cancel 打断不了，
        // 否则 cancelAndJoin 会一直等到对端发数据为止（实测可挂几十秒）。
        socket?.closeQuietly()
        sessionJob?.cancelAndJoin()
        sessionJob = null
        socket = null
        fsm.onDisconnected()
        publishState()
        log(TransportLog.Level.INFO, "蓝牙连接已断开")
    }

    override suspend fun send(frame: CivFrame): Boolean {
        val sock = socket ?: return false
        if (_state.value != LinkState.READY) return false
        return writeMutex.withLock {
            try {
                withContext(Dispatchers.IO) { sock.outputStream.write(frame.encode()) }
                true
            } catch (t: Throwable) {
                log(TransportLog.Level.WARN, "CI-V 写入失败：${t::class.simpleName}: ${t.message ?: ""}")
                false
            }
        }
    }

    override fun dispatch(command: TxCommand) {
        // 先进先出：OFF 抢在 ON 前面写下去会把电台留在发射状态。
        txQueue.trySend(command).isSuccess
    }

    private val txQueue = Channel<TxCommand>(Channel.UNLIMITED)

    private fun startTxWorker() {
        if (txWorker?.isActive == true) return
        txWorker = scope.launch {
            for (command in txQueue) {
                val acked = if (_state.value == LinkState.READY) {
                    civLink.write(CivCommands.setPtt(command.pttOn, to = radioCivAddress), timeoutMs = 2_000)
                } else {
                    false
                }
                pttResultListener?.onPttResult(command, acked, clock())
            }
        }
    }

    // ---------------- 内部 ----------------

    @SuppressLint("MissingPermission")
    private fun openSocket(bt: TransportConfig.Bluetooth): BluetoothSocket? {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = (manager?.adapter)
            ?: throw IOException("本机没有蓝牙适配器")
        if (!adapter.isEnabled) throw IOException("蓝牙没有打开")

        val device = adapter.getRemoteDevice(bt.address)
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
            // Android 12+ 未授予 BLUETOOTH_SCAN 权限时仍允许直连已配对设备
        }
        if (stopRequested) return null
        val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
        // 必须在阻塞 connect() 之前存入字段，否则连接期间点“断开”只能干等 RFCOMM 超时。
        socket = sock
        try {
            sock.connect()
        } catch (t: Throwable) {
            socket = null
            sock.closeQuietly()
            throw t
        }
        return sock
    }

    /** 读循环；返回 true 表示是异常断开（需要重连），false 表示主动停止。 */
    private suspend fun readUntilClosed(sock: BluetoothSocket): Boolean {
        val buffer = ByteArray(1024)
        return withContext(Dispatchers.IO) {
            while (isActive && !stopRequested) {
                val read = try {
                    sock.inputStream.read(buffer)
                } catch (t: IOException) {
                    return@withContext true
                }
                if (read < 0) return@withContext true // 对端关闭：流结束，按断链处理
                if (read == 0) continue
                for (frame in reassembler.feed(buffer.copyOfRange(0, read))) {
                    if (frame.from == CivFrame.ADDRESS_CONTROLLER) continue
                    _heartbeats.tryEmit(clock())
                    _incoming.tryEmit(frame)
                }
            }
            false
        }
    }

    /** 这些错误重试没有意义：缺权限、没有适配器、蓝牙未开。 */
    private fun isFatal(t: Throwable): Boolean {
        if (t is SecurityException) return true
        val message = t.message ?: return false
        return message.contains("没有蓝牙适配器") || message.contains("蓝牙没有打开")
    }

    private fun describe(t: Throwable): String {
        val permissionHint = if (t is SecurityException) {
            "（缺蓝牙权限：Android 12+ 需 BLUETOOTH_CONNECT，11 及以下需 BLUETOOTH/BLUETOOTH_ADMIN+定位）"
        } else {
            ""
        }
        return "${t.javaClass.simpleName}: ${t.message}$permissionHint"
    }

    private fun BluetoothSocket.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
            // 关闭失败时无补救手段
        }
    }

    private fun log(level: TransportLog.Level, message: String) {
        _logs.tryEmit(TransportLog(clock(), level, message))
    }

    private companion object {
        /** 标准串口服务 UUID（SPP）。 */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
