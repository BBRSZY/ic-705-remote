# mock_ic705 —— Python 虚拟 IC-705

用途：让 Android 端的 UDP 握手、CI-V 控制、多用表查询、0x27 频谱在本机先跑通，
不必等真机。协议字节与 `reference/icom-udp-example` 一致，并与 Kotlin 侧的
`core-protocol` 用**跨语言黄金包**（`test_wire.py` / `WireGoldenTest.kt`）互相锁死。

## 文件

| 文件 | 作用 |
|---|---|
| `wire.py` | 线格式参考实现（Kotlin/Java 端行为的独立第二实现） |
| `ic705_mock.py` | asyncio 三端口虚拟电台：control / CI-V / audio |
| `selftest.py` | 模拟 Android 客户端的端到端自测 |
| `test_wire.py` | `wire.py` 的逐字节单元测试（`python -m unittest test_wire`） |
| `gen_golden.py` | 打印黄金包十六进制，供 `WireGoldenTest.kt` 断言 |

## 跑法

```powershell
# 终端 1：虚拟电台（control 50100，CI-V 50001，audio 50002）
python tools/mock_ic705/ic705_mock.py --port 50100 --verbose --exit-after 40

# 终端 2：端到端自测（成功输出 33 passed, 0 failed，退出码 0）
python tools/mock_ic705/selftest.py --port 50100

# 只测线格式
python -m unittest test_wire
```

## 给 Gradle 集成测试用（core-transport）

`MockRadioIntegrationTest` 只在指定 `-Dmock.port` 时才跑，因此必须**先起 mock 再跑测试**，
两者端口要对上；mock 的 `--exit-after` 要留够时间（推荐 ≥120 秒），过期后测试会如实失败：

```powershell
python tools/mock_ic705/ic705_mock.py --port 51600 --civ-port 51601 --audio-port 51602 --exit-after 300
& .toolchain\gradle-8.7\bin\gradle.bat -p android-app :core-transport:testDebugUnitTest "-Dmock.port=51600"
```

它验证两件事：①完整握手 + 读频率 + **4 秒心跳保活**；②PTT 经 `TxController` → `dispatch`
→ CI-V 0x1C → FB 回执 → 状态机回到接收态（半双工静音随之解除）。

默认 CI-V/音频端口是 50001/50002，**同一时间只能跑一个 mock 实例**（端口冲突会
`WinError 10048` 直接退出）。要并行跑多份，给两边都换端口：

```powershell
python tools/mock_ic705/ic705_mock.py --port 50600 --civ-port 50601 --audio-port 50602 --exit-after 40
python tools/mock_ic705/selftest.py --port 50600 --civ-port 50601 --audio-port 50602
```

> 注意：若上一次 mock 被强杀，Windows 可能仍占着 50001/50002，表现为客户端
> `ConnectionResetError: [WinError 10054]`（ICMP 端口不可达）。换端口或清掉残留
> python 进程即可。

## 已经能验证的东西

- 握手：ARE_YOU_THERE → I_AM_HERE（取 remoteId）→ READY → LOGIN（0x60 响应，error/rigToken）
  → TOKEN confirm + renewal → CONNINFO 0x90 → STATUS 0x50（端口）。
- CI-V 开流（`0xC0 0x04`）后：读/写频率、读写 VFO 模式与滤波、读电平、读 S 表、
  设衰减器、PTT 开/关、发射态 SWR 有值。
- 频谱：`0x27 10` + `0x27 11` 同时为真才出数据；`0x27 14` 模式、`0x27 15` span 生效后
  每 100 ms 推一帧 `0x27 00`，475 点、幅度 0..160、`seq/max = 01 01`、Center 模式的
  start=中心频率、end=半带宽。
- **音频**：音频端口同样走 `ARE_YOU_THERE → READY` 握手；客户端发上行 PCM 帧，mock
  把同一段 PCM 按音频包原样回环下发（`--no-audio-loopback` 可关）。`selftest.py` 校验
  480 字节帧（20 ms @ 12 kHz / 16 bit mono）长度与内容逐字节一致，并连发两帧确认不会被吞。

## 故意复现的真实行为

- `0x27 15` 的 span 若少于 6 字节（缺前导 `00`），**静默忽略**，不回 NG——真机如此，
  客户端不能靠“收到 NG”判断参数错。
- `0x27 00` 是完整一帧（WLAN 模式 seqMax=1），但客户端仍需按通用分包重组实现，
  以兼容 USB 下 11 包的情况。
- 电平 BCD 是 4 位十进制：`255 -> 02 55`。
- **PING 双向性**：握手完成后 mock 每 500 ms 主动发一次 PING 请求；连续 2 秒收不到客户端
  回复，就不再回应客户端的心跳（真实电台会直接判定客户端离线）。这条让“客户端只发心跳、
  不回心跳”这种半吊子实现无法蒙混过关。

## 还没模拟的

- 音频的真实声学通路（现在是回环，不是“麦→射频→喇叭”的延迟/丢包模型）。
- 0xA8 能力包（`civAddress` 的 0x94 偏移只在解析侧用到）。
- 压缩（0x60 之外的 UDP 层重传/乱序，`TYPE_RETRANSMIT` 未实现）。
- 真机的丢包、乱序、时延抖动：靠 `ScopeAssembler` 的单测覆盖，不靠 mock。
