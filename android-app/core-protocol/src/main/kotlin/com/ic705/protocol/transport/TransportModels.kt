package com.ic705.protocol.transport

import com.ic705.protocol.civ.CivFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val EMPTY_LINK_RTT_FLOW: StateFlow<Int?> = MutableStateFlow<Int?>(null).asStateFlow()

/** 链路状态。UI 与发射守护都只认这几个状态，不允许各自造一套布尔标志。 */
enum class LinkState {
    /** 未连接（初始态、用户主动断开）。 */
    DISCONNECTED,

    /** 正在找电台（Wi-Fi 的 ARE_YOU_THERE / 蓝牙的配对设备连接）。 */
    DISCOVERING,

    /** 已在传输层对上，正在做应用层握手（登录、Token、ConnInfo、CI-V 开流）。 */
    AUTHENTICATING,

    /** 可以收发 CI-V 了。 */
    READY,

    /** 链路掉线，正在按退避重连。此状态下**禁止发射**。 */
    RECONNECTING,

    /** 不可恢复的失败（密码错、被电台拒绝、蓝牙不可用等）。 */
    FAILED
}

enum class TransportKind { WIFI_UDP, BLUETOOTH_SPP }

/**
 * 传输能力声明。
 *
 * 蓝牙 SPP 只有控制通道：音频与频谱必须为 false，界面据此把入口藏掉/禁用，
 * 而不是画一个点了没反应的按钮（规格明确禁止假入口）。
 */
data class TransportCapabilities(
    val audio: Boolean,
    val scope: Boolean
)

/** 一条连接日志，直接给联调页面显示。 */
data class TransportLog(
    val atMs: Long,
    val level: Level,
    val message: String
) {
    enum class Level { INFO, WARN, ERROR }
}

sealed interface TransportConfig {
    data class Wifi(
        val host: String,
        // IC-705 出厂 REMOTE SETTINGS 里 Control Port (UDP) 是 50001（Serial 50002 / Audio 50003），
        // 参考示例仓库的 50000 只是它自己的命令行默认值，不是电台默认值。
        val controlPort: Int = 50001,
        val user: String,
        val password: String,
        val appName: String = "IC705-Android"
    ) : TransportConfig

    data class Bluetooth(
        val address: String,
        val name: String? = null
    ) : TransportConfig
}

/**
 * 传输层统一接口。Wi-Fi UDP 与经典蓝牙 SPP 都实现它，上层（UI、多用表、
 * 发射状态机）只依赖这个接口，不关心字节怎么走。
 */
interface RadioTransport {
    val kind: TransportKind

    /** 该链路能干什么。蓝牙模式下 audio/scope 必须为 false。 */
    val capabilities: TransportCapabilities

    val state: StateFlow<LinkState>

    val logs: SharedFlow<TransportLog>

    /** 解码完成的 CI-V 帧（含电台主动上报）。 */
    val incoming: SharedFlow<CivFrame>

    /**
     * 真实收到电台有效回包的时刻（毫秒）。
     * Wi-Fi 为 PING 回复或有效 CI-V 帧；蓝牙为有效 CI-V 帧。
     * 发射状态机只能由它驱动，严禁凭 LinkState.READY 定时喂假心跳。
     */
    val heartbeats: SharedFlow<Long>

    /**
     * 传输层提供的目标电台 CI-V 地址。
     * Wi-Fi 握手从 0xA8 能力包动态解析；蓝牙 SPP 等无能力包传输层使用默认 0xA4。
     */
    val radioCivAddress: Int
        get() = CivFrame.ADDRESS_IC705

    /**
     * 平滑后的链路往返延迟（毫秒，基于单调时钟）。
     * 仅 Wi-Fi UDP 在线时输出非空值；蓝牙 SPP 或未连接时为 null。
     */
    val linkRttMs: StateFlow<Int?>
        get() = EMPTY_LINK_RTT_FLOW

    /** 建立连接。返回 true 表示已经到达 [LinkState.READY]。 */
    suspend fun connect(config: TransportConfig): Boolean

    suspend fun disconnect()

    /** 发送一帧 CI-V。返回是否成功写进链路（不代表电台已 FB）。 */
    suspend fun send(frame: CivFrame): Boolean
}

/**
 * 音频传输能力接口（仅 Wi-Fi UDP 实现；蓝牙 SPP 不实现）。
 * 音频通道固定为 12000 Hz / 16bit LE / 单声道 LPCM，20 ms = 480 字节/帧。
 */
interface AudioTransport {
    /** 电台下行 PCM 帧（纯 PCM 载荷，已剥离 0x18 头部）。 */
    val incomingAudio: SharedFlow<ByteArray>

    /** 打包并发送一帧上行 PCM 数据到电台音频端口。 */
    fun sendAudio(pcm: ByteArray): Boolean
}
