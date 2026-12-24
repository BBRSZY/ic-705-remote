package com.ic705.transport

import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.CivLink
import com.ic705.protocol.civ.CivReassembler
import com.ic705.protocol.state.TxCommand
import com.ic705.protocol.transport.AudioTransport
import com.ic705.protocol.transport.ConnectionStateMachine
import com.ic705.protocol.transport.LinkRttSmoother
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.PttCommandChannel
import com.ic705.protocol.transport.PttResultListener
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import com.ic705.protocol.udp.UdpProtocol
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.random.Random

/**
 * IC-705 的 Wi-Fi UDP 传输（RS-BA1 协议）。
 *
 * 完整实现了 docs/icom_udp_protocol.md 的握手（搜索→READY→登录→Token→ConnInfo→
 * 端口协商→CI-V/音频端口就绪）、PING 保活、断线退避重连、CI-V 封装收发，以及音频
 * 端口的协商。真正的音频流属于阶段 4，这里只把端口握到“可以开流”为止。
 *
 * 网卡绑定：每个 DatagramSocket 创建后立刻交给 [binder]（Android 侧用
 * ConnectivityManager 找 Wi-Fi Network 并 bindSocket）。绑定失败直接抛错，
 * **绝不**允许悄悄走蜂窝网络。
 */
class WifiUdpTransport(
    private val binder: SocketBinder,
    private val clock: () -> Long = System::currentTimeMillis,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : RadioTransport, AudioTransport, PttCommandChannel {

    override val kind: TransportKind = TransportKind.WIFI_UDP

    override val capabilities: TransportCapabilities = TransportCapabilities(audio = true, scope = true)

    private val _state = MutableStateFlow(LinkState.DISCONNECTED)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    /**
     * 连接状态机：所有跳转都经过它做合法性校验，传输层只负责把结果同步到 [state]。
     * 这样 UI 看到的 READY / RECONNECTING / FAILED 与重试退避都来自同一份逻辑。
     */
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

    private val _linkRttMs = MutableStateFlow<Int?>(null)
    override val linkRttMs: StateFlow<Int?> = _linkRttMs.asStateFlow()

    private val pingLock = Any()
    private val pendingPingSentAtMs = LinkedHashMap<Int, Long>(MAX_PENDING_PINGS)
    private val rttSmoother = LinkRttSmoother()

    private val _incomingAudio = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incomingAudio: SharedFlow<ByteArray> = _incomingAudio.asSharedFlow()

    @Volatile
    override var radioCivAddress: Int = CivFrame.ADDRESS_IC705
        private set

    /** PTT 结果回传口。App 注入 TxController；为空时结果丢弃（不会误报成功）。 */
    @Volatile
    var pttResultListener: PttResultListener? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()

    private var cfg: TransportConfig.Wifi? = null
    private var sessionJob: Job? = null

    @Volatile
    private var stopRequested = false

    private var controlSocket: DatagramSocket? = null
    private var civSocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null

    private var controlReader: Job? = null
    private var civReader: Job? = null
    private var audioReader: Job? = null

    private var controlChannel: Channel<ByteArray>? = null
    private var civChannel: Channel<ByteArray>? = null
    private var audioChannel: Channel<ByteArray>? = null

    @Volatile
    private var captureControl = false

    @Volatile
    private var lastPingReplyAtMs = 0L

    private var localId: Long = 0
    private var remoteId: Long = 0
    private var civLocalId: Long = 0
    private var civRemoteId: Long = 0
    private var audioLocalId: Long = 0
    private var audioRemoteId: Long = 0
    private var localToken: Int = 0
    private var rigToken: Long = 0
    private var innerSeq: Int = 0x30
    private var civSeq: Int = 0
    private var controlTrackedSeq: Int = 1
    private var civTrackedSeq: Int = 1
    private var audioTxSeq: Int = 1
    private var civOpened: Boolean = false
    @Volatile
    private var rigAddress: InetAddress? = null
    private val audioSendLock = Any()

    private val controlTxHistory = LinkedHashMap<Int, ByteArray>(64)
    private val civTxHistory = LinkedHashMap<Int, ByteArray>(64)
    private val audioTxHistory = LinkedHashMap<Int, ByteArray>(128)
    private val historyLock = Any()

    /** 电台在状态包里给出的 CI-V / 音频端口。 */
    var rigCivPort: Int = 0
        private set

    var rigAudioPort: Int = 0
        private set

    /** 从 0x90 包里读到的电台名。 */
    var rigName: String = ""
        private set

    private val reassembler = CivReassembler()

    private val civLink: CivLink by lazy {
        CivLink({ frame -> sendCivFrame(frame) }, _incoming, defaultTimeoutMs = 1_000)
    }

    override suspend fun connect(config: TransportConfig): Boolean {
        val wifi = config as? TransportConfig.Wifi
        if (wifi == null) {
            log(TransportLog.Level.ERROR, "Wi-Fi 传输收到了错误类型的配置")
            return false
        }
        if (_state.value == LinkState.READY) return true

        cfg = wifi
        stopRequested = false
        startTxWorker()
        sessionJob?.cancelAndJoin()

        val firstAttempt = CompletableDeferred<Boolean>()
        sessionJob = scope.launch {
            // 用户主动发起连接：从任意旧状态归零，再从 DISCONNECTED 走一遍合法路径。
            fsm.onDisconnected()
            fsm.onConnectRequested()
            publishState()
            log(
                TransportLog.Level.INFO,
                "────────── 开始新连接会话（${wifi.host}:${wifi.controlPort}）──────────"
            )
            while (isActive && !stopRequested) {
                val ok = try {
                    handshake()
                } catch (fatal: FatalHandshakeException) {
                    fsm.onAttemptFailed(fatal.message ?: "不可恢复的握手失败", fatal = true)
                    publishState()
                    log(TransportLog.Level.ERROR, fatal.message ?: "不可恢复的握手失败")
                    if (!firstAttempt.isCompleted) firstAttempt.complete(false)
                    // 停在 FAILED 也必须收拾现场的 socket，否则再点连接会占着端口。
                    teardownSockets()
                    break
                } catch (t: Throwable) {
                    log(TransportLog.Level.ERROR, "握手异常：${t.javaClass.simpleName}: ${t.message}")
                    false
                }
                if (!isActive || stopRequested) break
                if (ok) {
                    fsm.onReady()
                    publishState()
                    log(
                        TransportLog.Level.INFO,
                        "链路就绪：$rigName（CI-V 端口 $rigCivPort，音频端口 $rigAudioPort）"
                    )
                    if (!firstAttempt.isCompleted) firstAttempt.complete(true)
                    monitorUntilLost()
                    if (!isActive || stopRequested) break
                    // 先立刻切出 READY，绝不让 UI 停在假在线状态等待 socket 收尾
                    resetRtt()
                    fsm.onLinkLost()
                    publishState()
                    log(TransportLog.Level.WARN, "链路失效，准备重连")
                } else {
                    if (fsm.state != LinkState.FAILED) {
                        fsm.onAttemptFailed("握手未完成")
                        publishState()
                    }
                    if (!firstAttempt.isCompleted) firstAttempt.complete(false)
                }
                teardownSockets()
                val delayMs = fsm.nextRetryDelayMs()
                log(TransportLog.Level.INFO, "${delayMs}ms 后重连（已连续失败 ${fsm.consecutiveFailures} 次）")
                delay(delayMs)
                if (!isActive || stopRequested) break
                fsm.onRetry()
                publishState()
            }
        }

        // 20 秒内没到 READY 就如实报失败；后台仍按退避重试，状态流会继续更新。
        return withTimeoutOrNull(20_000) { firstAttempt.await() } ?: false
    }

    override suspend fun disconnect() {
        stopRequested = true
        // 先关 socket 再等协程退出：reader 卡在 receive() 上，关 socket 能让它立刻抛
        // 异常退出，不必等 soTimeout 到期，也不会让 cancelAndJoin 悬着。
        // 切到 IO 线程发送 DISCONNECT/关闭 CI-V，避免 Android 主线程 NetworkOnMainThreadException。
        withContext(Dispatchers.IO) { teardownSockets() }
        sessionJob?.cancelAndJoin()
        sessionJob = null
        resetRtt()
        fsm.onDisconnected()
        publishState()
        log(TransportLog.Level.INFO, "已断开连接")
    }

    override suspend fun send(frame: CivFrame): Boolean = sendCivFrame(frame)

    override fun sendAudio(pcm: ByteArray): Boolean {
        if (_state.value != LinkState.READY || pcm.isEmpty()) return false
        val socket = audioSocket ?: return false
        val addr = rigAddress ?: return false
        val port = rigAudioPort
        if (socket.isClosed || port <= 0 || audioRemoteId == 0L) return false
        val packet = synchronized(audioSendLock) {
            val seq = if (audioTxSeq == 0) 1 else audioTxSeq and 0xFFFF
            audioTxSeq = if (seq == 0xFFFF) 1 else seq + 1
            val pkt = UdpProtocol.audio(pcm, seq, audioLocalId, audioRemoteId)
            synchronized(historyLock) {
                audioTxHistory[seq] = pkt
                if (audioTxHistory.size > MAX_AUDIO_HISTORY) {
                    val oldest = audioTxHistory.keys.firstOrNull()
                    if (oldest != null) audioTxHistory.remove(oldest)
                }
            }
            pkt
        }
        return try {
            socket.send(DatagramPacket(packet, packet.size, addr, port))
            true
        } catch (t: Throwable) {
            log(TransportLog.Level.WARN, "音频发送失败：${t::class.simpleName}: ${t.message ?: ""}")
            false
        }
    }

    /** 收一条 PTT 命令：发 CI-V 0x1C，等 FB/NG，再把同一个对象交回状态机。 */
    override fun dispatch(command: TxCommand) {
        // 必须严格先进先出：如果 OFF 抢在 ON 前面写下去，电台会停在发射状态。
        // 一个单消费者协程同时保证了顺序与“同一时刻只有一条 PTT 命令在等应答”。
        txQueue.trySend(command).isSuccess
    }

    private val txQueue = Channel<TxCommand>(Channel.UNLIMITED)

    private fun startTxWorker() {
        if (txWorker?.isActive == true) return
        txWorker = scope.launch {
            for (command in txQueue) {
                val acked = if (_state.value == LinkState.READY) {
                    civLink.write(CivCommands.setPtt(command.pttOn, to = radioCivAddress), timeoutMs = 1_500)
                } else {
                    false
                }
                pttResultListener?.onPttResult(command, acked, clock())
            }
        }
    }

    // ---------------- 握手 ----------------

    private suspend fun handshake(): Boolean {
        val cfg = cfg ?: return false

        reassembler.reset()
        resetRtt()
        rigCivPort = 0
        rigAudioPort = 0
        rigName = ""
        radioCivAddress = CivFrame.ADDRESS_IC705
        localId = Random.nextLong(1, 0xFFFF_FFFE)
        remoteId = 0
        civLocalId = Random.nextLong(1, 0xFFFF_FFFE)
        civRemoteId = 0
        audioLocalId = Random.nextLong(1, 0xFFFF_FFFE)
        audioRemoteId = 0
        localToken = Random.nextInt(1, 0xFFFF)
        rigToken = 0
        innerSeq = 0x30
        civSeq = 0
        controlTrackedSeq = 1
        civTrackedSeq = 1
        audioTxSeq = 1
        civOpened = false
        rigAddress = InetAddress.getByName(cfg.host)
        synchronized(historyLock) {
            controlTxHistory.clear()
            civTxHistory.clear()
            audioTxHistory.clear()
        }

        // 预先创建三个 socket，便于在 ConnInfo(0x90) 里上报真实的本地 CI-V / 音频端口。
        val targetAddr = rigAddress
        val controlSock = newSocket(targetAddr)
        controlSocket = controlSock
        val civSock = newSocket(targetAddr)
        civSocket = civSock
        val audioSock = newSocket(targetAddr)
        audioSocket = audioSock

        val controlQueue = Channel<ByteArray>(Channel.UNLIMITED)
        controlChannel = controlQueue
        captureControl = true
        controlReader = startReader("control", controlSock) { packet ->
            val ptype = UdpProtocol.type(packet)
            if (DEBUG_PACKETS) {
                log(
                    TransportLog.Level.INFO,
                    "RX ${packet.size}B type=$ptype sent=${UdpProtocol.sentId(packet)} ${hex(packet)}"
                )
            }
            if (ptype == UdpProtocol.TYPE_PING) {
                val ping = UdpProtocol.parsePing(packet)
                if (ping?.isReply == true) {
                    val now = clock()
                    lastPingReplyAtMs = now
                    _heartbeats.tryEmit(now)
                    recordPingReplyRtt(ping.seq)
                } else if (ping != null && remoteId != 0L) {
                    // 电台也要求我们按时回 PING：不回它就会判定客户端离线并踢掉会话。
                    sendRaw(
                        controlSock, cfg.host, cfg.controlPort,
                        UdpProtocol.pingReply(packet, localId, remoteId)
                    )
                }
                return@startReader
            }
            if (ptype == UdpProtocol.TYPE_RETRANSMIT) {
                handleRetransmit(controlSock, cfg.host, cfg.controlPort, packet, localId, remoteId, controlTxHistory)
                return@startReader
            }
            if (ptype == UdpProtocol.TYPE_NULL && packet.size >= 0xA8 && UdpProtocol.isWellFormed(packet)) {
                val parsedAddr = UdpProtocol.civAddress(packet)
                radioCivAddress = parsedAddr
                log(TransportLog.Level.INFO, "能力包 CI-V 地址：0x%02X".format(parsedAddr))
            }
            if (captureControl) controlQueue.trySend(packet)
        }

        log(TransportLog.Level.INFO, "① 搜索电台 ${cfg.host}:${cfg.controlPort}")
        val here = sendUntil(
            socket = controlSock, host = cfg.host, port = cfg.controlPort, channel = controlQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.areYouThere(0, localId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_I_AM_HERE }
        ) ?: return fail("没有收到 I_AM_HERE（检查电台 IP / WLAN 设置）")

        remoteId = UdpProtocol.sentId(here) ?: return fail("I_AM_HERE 里没有电台 id")
        fsm.onPeerFound()
        publishState()
        log(TransportLog.Level.INFO, "② 电台应答，id=$remoteId")

        sendUntil(
            socket = controlSock, host = cfg.host, port = cfg.controlPort, channel = controlQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.control(UdpProtocol.TYPE_READY, 1, localId, remoteId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_READY }
        ) ?: return fail("电台没有进入 READY")

        val userDisplay = cfg.user.ifEmpty { "<空>" }
        log(TransportLog.Level.INFO, "③ 发送登录（用户 $userDisplay）")
        val loginPkt = trackControl(
            UdpProtocol.login(
                UdpProtocol.LoginRequest(
                    localId = localId,
                    remoteId = remoteId,
                    innerSeq = innerSeq++,
                    localToken = localToken,
                    rigToken = rigToken,
                    user = cfg.user,
                    password = cfg.password,
                    appName = cfg.appName
                )
            )
        )
        val loginReply = sendUntil(
            socket = controlSock, host = cfg.host, port = cfg.controlPort, channel = controlQueue,
            timeoutMs = 6_000, intervalMs = 1_500,
            build = { loginPkt },
            predicate = { it.size == UdpProtocol.LOGIN_RESPONSE_SIZE }
        ) ?: return fail("登录无响应")

        val login = UdpProtocol.parseLoginResponse(loginReply) ?: return fail("登录响应格式非法")
        if (login.error != 0L) {
            if (isFatalLoginError(login.error)) {
                fail("认证被拒绝，错误码 0x%X（检查用户名/密码）".format(login.error))
                throw FatalHandshakeException("认证被拒绝：error=0x%X".format(login.error))
            }
            return fail("登录暂时失败，错误码 0x%X（电台可能正在释放旧会话，稍后自动重试）".format(login.error))
        }
        rigToken = login.rigToken
        log(TransportLog.Level.INFO, "④ 登录成功，rigToken=$rigToken")

        sendRaw(
            controlSock, cfg.host, cfg.controlPort,
            trackControl(UdpProtocol.token(UdpProtocol.TOKEN_CONFIRM, localId, remoteId, innerSeq++, localToken, rigToken))
        )
        sendRaw(
            controlSock, cfg.host, cfg.controlPort,
            trackControl(UdpProtocol.token(UdpProtocol.TOKEN_RENEWAL, localId, remoteId, innerSeq++, localToken, rigToken))
        )
        log(TransportLog.Level.INFO, "⑤ Token 确认与续期已发送")

        // 真机 IC-705 会在收到 TOKEN_CONFIRM 后主动推 0x90 ConnInfo；
        // mock 则等待客户端先发 0x90。先短等 600ms 兼容两条路径且只发一次 0x90。
        val baseConnInfo = UdpProtocol.ConnInfo(
            localId = localId,
            remoteId = remoteId,
            innerSeq = innerSeq,
            localToken = localToken,
            rigToken = rigToken,
            mac = CLIENT_MAC,
            rigName = "",
            user = cfg.user,
            civPort = civSock.localPort,
            audioPort = audioSock.localPort
        )
        val unsolicitedConn = awaitFrom(controlQueue, 600) { it.size == UdpProtocol.CONNINFO_SIZE }
        val rigConnReply = if (unsolicitedConn != null) {
            unsolicitedConn
        } else {
            sendRaw(
                controlSock, cfg.host, cfg.controlPort,
                trackControl(UdpProtocol.connInfo(baseConnInfo.copy(innerSeq = innerSeq++)))
            )
            awaitFrom(controlQueue, 3_000) { it.size == UdpProtocol.CONNINFO_SIZE }
                ?: return fail("没有收到 ConnInfo 回包")
        }

        val parsed = UdpProtocol.parseConnInfo(rigConnReply)
        rigName = parsed?.rigName.orEmpty()
        if ((parsed?.busy ?: 1) != 0) {
            // 意外掉线后 IC-705 可能尚未释放旧会话：视为可重试瞬态占线，避免误入致命 FAILED 永久停止重连
            return fail("电台忙（busy=${parsed?.busy}），旧会话可能尚未释放，将按退避重试")
        }
        if (unsolicitedConn != null) {
            // 真机路径：原样带回电台包的字节 32..63（GUID/MAC）并上报本地端口。
            sendRaw(
                controlSock, cfg.host, cfg.controlPort,
                trackControl(
                    UdpProtocol.connInfoReply(
                        rigConnReply,
                        baseConnInfo.copy(innerSeq = innerSeq++, rigName = rigName)
                    )
                )
            )
        }

        val statusReply = awaitFrom(controlQueue, 5_000) { it.size == UdpProtocol.STATUS_SIZE }
            ?: return fail("没有收到状态包（端口协商失败）")
        val status = UdpProtocol.parseStatus(statusReply) ?: return fail("状态包格式非法")
        if (status.error != 0L) {
            fail("状态包报告错误 ${status.error}")
            throw FatalHandshakeException("电台状态包报告错误 ${status.error}")
        }
        rigCivPort = status.civPort
        rigAudioPort = status.audioPort
        if (rigCivPort == 0) {
            fail("电台没有给出 CI-V 端口")
            throw FatalHandshakeException("CI-V 端口为 0，无法继续")
        }
        log(TransportLog.Level.INFO, "⑥ 端口协商完成：CI-V=$rigCivPort 音频=$rigAudioPort 电台名=$rigName")

        // ⑦ CI-V 端口：独立的 localId / remoteId / trackedSeq
        val civQueue = Channel<ByteArray>(Channel.UNLIMITED)
        civChannel = civQueue
        civReader = startReader("civ", civSock) { packet ->
            val ctype = UdpProtocol.type(packet)
            if (ctype == UdpProtocol.TYPE_PING) {
                val ping = UdpProtocol.parsePing(packet)
                if (ping != null && !ping.isReply && civRemoteId != 0L) {
                    sendRaw(civSock, cfg.host, rigCivPort, UdpProtocol.pingReply(packet, civLocalId, civRemoteId))
                }
                return@startReader
            }
            if (ctype == UdpProtocol.TYPE_RETRANSMIT) {
                handleRetransmit(civSock, cfg.host, rigCivPort, packet, civLocalId, civRemoteId, civTxHistory)
                return@startReader
            }
            if (ctype != null && ctype != UdpProtocol.TYPE_NULL) {
                civQueue.trySend(packet)
            } else {
                val payload = UdpProtocol.parseCiv(packet) ?: return@startReader
                for (frame in reassembler.feed(payload.civ)) {
                    if (frame.from == CivFrame.ADDRESS_CONTROLLER) continue
                    val now = clock()
                    lastPingReplyAtMs = now
                    _heartbeats.tryEmit(now)
                    _incoming.tryEmit(frame)
                }
            }
        }
        val civHere = sendUntil(
            socket = civSock, host = cfg.host, port = rigCivPort, channel = civQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.areYouThere(0, civLocalId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_I_AM_HERE }
        ) ?: return fail("CI-V 端口不应答")
        civRemoteId = UdpProtocol.sentId(civHere) ?: return fail("CI-V I_AM_HERE 里没有电台 id")
        log(TransportLog.Level.INFO, "⑦ CI-V 端口已应答，id=$civRemoteId")

        sendUntil(
            socket = civSock, host = cfg.host, port = rigCivPort, channel = civQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.control(UdpProtocol.TYPE_READY, 1, civLocalId, civRemoteId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_READY }
        ) ?: return fail("CI-V 端口没有进入 READY")

        sendRaw(
            civSock, cfg.host, rigCivPort,
            trackCiv(UdpProtocol.openCloseCiv(true, civLocalId, civRemoteId, civSeq++))
        )
        civOpened = true

        // ⑧ 音频端口：握手就绪并打通下行收包
        val audioQueue = Channel<ByteArray>(Channel.UNLIMITED)
        audioChannel = audioQueue
        audioReader = startReader("audio", audioSock) { packet ->
            val ctype = UdpProtocol.type(packet)
            if (ctype == UdpProtocol.TYPE_PING) {
                val ping = UdpProtocol.parsePing(packet)
                if (ping != null && !ping.isReply && audioRemoteId != 0L) {
                    sendRaw(audioSock, cfg.host, rigAudioPort, UdpProtocol.pingReply(packet, audioLocalId, audioRemoteId))
                }
                return@startReader
            }
            if (ctype == UdpProtocol.TYPE_RETRANSMIT) {
                handleRetransmit(audioSock, cfg.host, rigAudioPort, packet, audioLocalId, audioRemoteId, audioTxHistory)
                return@startReader
            }
            if (ctype != null && ctype != UdpProtocol.TYPE_NULL) {
                audioQueue.trySend(packet)
            } else if (packet.size >= UdpProtocol.AUDIO_HEAD_SIZE) {
                val pcm = UdpProtocol.parseAudio(packet)
                if (pcm != null && pcm.isNotEmpty()) {
                    _incomingAudio.tryEmit(pcm)
                }
            }
        }
        val audioHere = sendUntil(
            socket = audioSock, host = cfg.host, port = rigAudioPort, channel = audioQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.areYouThere(0, audioLocalId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_I_AM_HERE }
        ) ?: return fail("音频端口不应答")
        audioRemoteId = UdpProtocol.sentId(audioHere) ?: return fail("音频 I_AM_HERE 里没有电台 id")
        sendUntil(
            socket = audioSock, host = cfg.host, port = rigAudioPort, channel = audioQueue,
            timeoutMs = 5_000, intervalMs = 400,
            build = { UdpProtocol.control(UdpProtocol.TYPE_READY, 1, audioLocalId, audioRemoteId) },
            predicate = { UdpProtocol.type(it) == UdpProtocol.TYPE_READY }
        ) ?: return fail("音频端口没有进入 READY")
        log(TransportLog.Level.INFO, "⑧ 音频端口已就绪（12kHz/16bit 单声道）")

        captureControl = false
        lastPingReplyAtMs = clock()
        return true
    }

    private suspend fun monitorUntilLost() {
        val cfg = cfg ?: return
        val initNow = clock()
        lastPingReplyAtMs = initNow
        var lastTokenRenewMs = initNow
        var pingSeq = 0
        while (scope.isActive && !stopRequested) {
            delay(PING_INTERVAL_MS)
            val now = clock()
            // 先检查活性超时：避免后续 sendRaw/网络阻塞拖住超时判断，导致死守 READY 假在线
            if (now - lastPingReplyAtMs > HEARTBEAT_TIMEOUT_MS) {
                log(
                    TransportLog.Level.WARN,
                    "心跳超时：${now - lastPingReplyAtMs}ms 没有 PING 回复或 CI-V 帧"
                )
                return
            }
            val seq = pingSeq++ and 0xFFFF
            recordPingSent(seq)
            sendRaw(
                controlSocket, cfg.host, cfg.controlPort,
                UdpProtocol.ping(seq, localId, remoteId, now)
            )
            if (civRemoteId != 0L && rigCivPort > 0) {
                sendRaw(civSocket, cfg.host, rigCivPort, UdpProtocol.ping(seq, civLocalId, civRemoteId, now))
            }
            if (audioRemoteId != 0L && rigAudioPort > 0) {
                sendRaw(audioSocket, cfg.host, rigAudioPort, UdpProtocol.ping(seq, audioLocalId, audioRemoteId, now))
            }
            // 周期性续期 Token，防止真实电台在几分钟后因 Token 超时踢掉客户端
            if (now - lastTokenRenewMs >= TOKEN_RENEWAL_INTERVAL_MS && rigToken != 0L) {
                lastTokenRenewMs = now
                sendRaw(
                    controlSocket, cfg.host, cfg.controlPort,
                    trackControl(
                        UdpProtocol.token(
                            UdpProtocol.TOKEN_RENEWAL,
                            localId,
                            remoteId,
                            innerSeq++,
                            localToken,
                            rigToken
                        )
                    )
                )
            }
        }
    }

    // ---------------- 内部工具 ----------------

    internal fun newSocket(targetAddress: InetAddress? = rigAddress): DatagramSocket {
        val socket = DatagramSocket()
        socket.soTimeout = READ_TIMEOUT_MS.toInt()
        // 绑定必须在任何发送之前完成；失败时先安全关闭 socket，避免重试泄漏 FD。
        try {
            binder.bind(socket, targetAddress)
        } catch (t: Throwable) {
            socket.closeQuietly()
            throw t
        }
        return socket
    }

    private fun startReader(name: String, socket: DatagramSocket, onPacket: (ByteArray) -> Unit): Job =
        scope.launch {
            val buffer = ByteArray(4096)
            while (isActive && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    onPacket(packet.data.copyOfRange(packet.offset, packet.offset + packet.length))
                } catch (_: SocketTimeoutException) {
                    // 读超时是正常现象
                } catch (t: Throwable) {
                    if (isActive && !socket.isClosed) {
                        log(TransportLog.Level.WARN, "$name socket 读取中断：${t::class.simpleName}: ${t.message ?: ""}")
                    }
                    return@launch
                }
            }
        }

    private fun sendRaw(socket: DatagramSocket?, host: String, port: Int, bytes: ByteArray) {
        if (socket == null || socket.isClosed || port <= 0) return
        try {
            // 优先复用握手期缓存的 InetAddress，避免掉线瞬间 DNS 解析阻塞心跳看门狗或 teardown
            val addr = rigAddress ?: InetAddress.getByName(host)
            socket.send(DatagramPacket(bytes, bytes.size, addr, port))
        } catch (t: Throwable) {
            log(TransportLog.Level.WARN, "发送失败（$host:$port）：${t::class.simpleName}: ${t.message ?: ""}")
        }
    }

    private suspend fun awaitFrom(
        channel: Channel<ByteArray>,
        timeoutMs: Long,
        predicate: (ByteArray) -> Boolean
    ): ByteArray? = withTimeoutOrNull(timeoutMs) {
        var found: ByteArray? = null
        while (found == null) {
            val packet = channel.receive()
            if (predicate(packet)) found = packet
        }
        found
    }

    /** 反复发同一个请求直到收到匹配回包：UDP 丢包是常态，单发一次就判失败是错的。 */
    private suspend fun sendUntil(
        socket: DatagramSocket?,
        host: String,
        port: Int,
        channel: Channel<ByteArray>,
        timeoutMs: Long,
        intervalMs: Long,
        build: () -> ByteArray,
        predicate: (ByteArray) -> Boolean
    ): ByteArray? {
        val deadline = clock() + timeoutMs
        while (clock() < deadline) {
            val bytes = build()
            if (DEBUG_PACKETS && port == cfg?.controlPort) {
                log(
                    TransportLog.Level.INFO,
                    "TX ${bytes.size}B type=${UdpProtocol.type(bytes)} ${hex(bytes)}"
                )
            }
            sendRaw(socket, host, port, bytes)
            val reply = awaitFrom(channel, intervalMs, predicate)
            if (reply != null) return reply
        }
        return null
    }

    private suspend fun sendCivFrame(frame: CivFrame): Boolean {
        if (_state.value != LinkState.READY) return false
        val socket = civSocket ?: return false
        val cfg = cfg ?: return false
        if (rigCivPort <= 0 || civRemoteId == 0L) return false
        val addr = rigAddress ?: try {
            withContext(Dispatchers.IO) {
                InetAddress.getByName(cfg.host).also { rigAddress = it }
            }
        } catch (t: Throwable) {
            log(TransportLog.Level.WARN, "CI-V 地址解析失败：${t::class.simpleName}: ${t.message ?: ""}")
            return false
        }
        return sendMutex.withLock {
            val packet = trackCiv(UdpProtocol.wrapCiv(frame.encode(), civLocalId, civRemoteId, civSeq++))
            try {
                withContext(Dispatchers.IO) {
                    socket.send(DatagramPacket(packet, packet.size, addr, rigCivPort))
                }
                true
            } catch (t: Throwable) {
                log(TransportLog.Level.WARN, "CI-V 发送失败：${t::class.simpleName}: ${t.message ?: ""}")
                false
            }
        }
    }

    private fun trackControl(packet: ByteArray): ByteArray = synchronized(historyLock) {
        val seq = controlTrackedSeq and 0xFFFF
        controlTrackedSeq = (controlTrackedSeq + 1) and 0xFFFF
        val tracked = UdpProtocol.withSequence(packet, seq)
        controlTxHistory[seq] = tracked
        if (controlTxHistory.size > MAX_TX_HISTORY) {
            val oldest = controlTxHistory.keys.firstOrNull()
            if (oldest != null) controlTxHistory.remove(oldest)
        }
        tracked
    }

    private fun trackCiv(packet: ByteArray): ByteArray = synchronized(historyLock) {
        val seq = civTrackedSeq and 0xFFFF
        civTrackedSeq = (civTrackedSeq + 1) and 0xFFFF
        val tracked = UdpProtocol.withSequence(packet, seq)
        civTxHistory[seq] = tracked
        if (civTxHistory.size > MAX_TX_HISTORY) {
            val oldest = civTxHistory.keys.firstOrNull()
            if (oldest != null) civTxHistory.remove(oldest)
        }
        tracked
    }

    private fun handleRetransmit(
        socket: DatagramSocket,
        host: String,
        port: Int,
        packet: ByteArray,
        streamLocalId: Long,
        streamRemoteId: Long,
        history: LinkedHashMap<Int, ByteArray>
    ) {
        val reqs = UdpProtocol.parseRetransmitRequests(packet)
        if (reqs.isEmpty()) return
        for (req in reqs) {
            val saved = synchronized(historyLock) { history[req] }
            if (saved != null) {
                sendRaw(socket, host, port, saved)
            } else if (packet.size == UdpProtocol.CONTROL_SIZE && streamRemoteId != 0L) {
                sendRaw(socket, host, port, UdpProtocol.control(UdpProtocol.TYPE_NULL, 0, streamLocalId, streamRemoteId))
            }
        }
    }

    private fun teardownSockets() {
        captureControl = false
        // 尽量先给电台发关闭 CI-V、TOKEN_REMOVE 与 DISCONNECT，否则真机会一直占用会话导致重连失败。
        val currentCfg = cfg
        if (currentCfg != null) {
            if (civOpened && civRemoteId != 0L && rigCivPort > 0) {
                sendRaw(
                    civSocket, currentCfg.host, rigCivPort,
                    trackCiv(UdpProtocol.openCloseCiv(false, civLocalId, civRemoteId, civSeq++))
                )
            }
            if (civRemoteId != 0L && rigCivPort > 0) {
                sendRaw(civSocket, currentCfg.host, rigCivPort, UdpProtocol.disconnect(0, civLocalId, civRemoteId))
            }
            if (audioRemoteId != 0L && rigAudioPort > 0) {
                sendRaw(audioSocket, currentCfg.host, rigAudioPort, UdpProtocol.disconnect(0, audioLocalId, audioRemoteId))
            }
            if (remoteId != 0L && rigToken != 0L) {
                val removePkt = trackControl(
                    UdpProtocol.token(
                        UdpProtocol.TOKEN_REMOVE,
                        localId,
                        remoteId,
                        innerSeq++,
                        localToken,
                        rigToken
                    )
                )
                sendRaw(controlSocket, currentCfg.host, currentCfg.controlPort, removePkt)
            }
            if (remoteId != 0L) {
                sendRaw(controlSocket, currentCfg.host, currentCfg.controlPort, UdpProtocol.disconnect(0, localId, remoteId))
            }
        }
        rigToken = 0
        remoteId = 0
        civRemoteId = 0
        audioRemoteId = 0
        civOpened = false
        controlReader?.cancel()
        civReader?.cancel()
        audioReader?.cancel()
        controlReader = null
        civReader = null
        audioReader = null
        controlSocket?.closeQuietly()
        civSocket?.closeQuietly()
        audioSocket?.closeQuietly()
        controlSocket = null
        civSocket = null
        audioSocket = null
        controlChannel = null
        civChannel = null
        audioChannel = null
        resetRtt()
    }

    private fun recordPingSent(seq: Int) {
        val sentAtMs = monotonicClockMs()
        synchronized(pingLock) {
            pendingPingSentAtMs[seq] = sentAtMs
            while (pendingPingSentAtMs.size > MAX_PENDING_PINGS) {
                val oldest = pendingPingSentAtMs.keys.firstOrNull() ?: break
                pendingPingSentAtMs.remove(oldest)
            }
        }
    }

    private fun recordPingReplyRtt(seq: Int) {
        val replyAtMs = monotonicClockMs()
        val smoothed = synchronized(pingLock) {
            val sentAtMs = pendingPingSentAtMs.remove(seq) ?: return@synchronized null
            rttSmoother.addSample(replyAtMs - sentAtMs)
        }
        if (smoothed != null) {
            _linkRttMs.value = smoothed
        }
    }

    private fun resetRtt() {
        synchronized(pingLock) {
            pendingPingSentAtMs.clear()
            rttSmoother.reset()
        }
        _linkRttMs.value = null
    }

    private fun DatagramSocket.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
            // 关闭失败无补救手段
        }
    }

    private fun fail(message: String): Boolean {
        log(TransportLog.Level.ERROR, message)
        teardownSockets()
        return false
    }

    private fun log(level: TransportLog.Level, message: String) {
        _logs.tryEmit(TransportLog(clock(), level, message))
    }

    /** 十六进制摘要，用于真机排查（前 40 字节足够看出包头与关键偏移）。 */
    private fun hex(bytes: ByteArray): String {
        val limit = minOf(bytes.size, 40)
        val sb = StringBuilder(limit * 3)
        for (i in 0 until limit) {
            sb.append(String.format("%02X", bytes[i]))
            if (i != limit - 1) sb.append(' ')
        }
        if (bytes.size > limit) sb.append(" ...")
        return sb.toString()
    }

    /** 不可恢复的握手失败（密码错、电台忙、端口为 0）：重试没有意义。 */
    private class FatalHandshakeException(message: String) : Exception(message)

    companion object {
        /** IC-705 大端登录错误码（UdpProtocol.readBe32 偏移 0x30）：用户名或密码错误，立即终止重连。 */
        const val LOGIN_ERROR_AUTH_REJECTED: Long = 0xFFFFFFFEL

        /** IC-705 大端登录错误码：会话/登录被电台拒绝，立即终止重连。 */
        const val LOGIN_ERROR_REJECTED_GENERIC: Long = 0xFFFFFFFFL

        internal fun isFatalLoginError(error: Long): Boolean =
            error == LOGIN_ERROR_AUTH_REJECTED || error == LOGIN_ERROR_REJECTED_GENERIC

        private const val READ_TIMEOUT_MS = 500L
        const val PING_INTERVAL_MS = 500L
        const val HEARTBEAT_TIMEOUT_MS = 3_500L
        const val TOKEN_RENEWAL_INTERVAL_MS = 60_000L
        const val MAX_TX_HISTORY = 256
        const val MAX_AUDIO_HISTORY = 128
        const val MAX_PENDING_PINGS = 16

        /** 临时排查开关：真机握手阶段打印收发包头，已定位稳定默认关闭。 */
        const val DEBUG_PACKETS = false

        /** 客户端 MAC 仅用于协议字段填充，IC-705 不用它认证。 */
        val CLIENT_MAC = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x01)
    }
}
