# ICOM RS-BA1 / WLAN UDP 协议规范（IC-705 客户端用）

> ## 证据等级约定
>
> 本文每条结论都必须带等级，禁止把“经验”和“源码事实”混在一起：
>
> | 等级 | 含义 | 可信度 |
> |---|---|---|
> | **[A]** | 仓库内 `reference/icom-udp-example/`（j0uni/icom-udp-example，HEAD `8acd036`）的 `icom_protocol.hpp` / `main.cpp` 逐行可查 | 最高，可复查 |
> | **[B]** | 外部公开源码交叉核对：wfview（GitLab `eliggett/wfview`）、AetherSDR（GitHub `jensenpat/AetherSDR`）。**这两份源码不在本仓库**，本地只有临时副本（`%TEMP%\ic705_src\`），不能当作长期依赖 | 中，需复核 |
> | **[C]** | 手册、社区经验、示例程序的命令行默认值——**未经 IC-705 真机验证**，写代码前必须实测回填 | 低，待核验 |
>
> 任何与本文不符的“经验值”一律以本文为准；改动本文必须同时给出新的证据（等级 + 行号）。
> 标注 `[C]` 的条目不得在代码里当成硬编码常量，必须可配置或有注释说明来源。

## 1. 传输层约定

- 传输：UDP，IPv4。客户端为 **控制器（controller）**，电台为 **rig**。
- 端口：控制包发往电台的 **UDP 50001** —— j0uni 示例默认值（`main.cpp:149`）[A]，已于 IC-705 真机 REMOTE SETTINGS 核对默认即 Control=50001 / Serial=50002 / Audio=50003 [C 真机实测]；仍保持可配置。
- CI-V 与音频端口由电台在 `status (0x50)` 包中返回 [A]，**不得写死**。
- 所有多字节整数在头部是 **小端（LE）** [A]；包体里的“频率/电平”是 **BCD**，其中电平是 **2 字节大端 BCD**（高位十位在前），频率是 **5 字节小端 BCD**（低位在前）[B]。
- 每个包开头是 `LE32 total_length`（含头自身）[A]。常规包必须校验 `total_length == 实际字节数`，不符直接丢弃；**唯一例外**：真机 IC-705 发出的 21 字节 `PING (0x07)` 包 `total_length` 实测为 `0x00000000`（见 2.1）[C 真机实测]。

## 2. 控制包（control packet）

固定头 **0x10 字节** [A]：

| 偏移 | 长度 | 含义 |
|---|---|---|
| 0x00 | 4 | `total_length`（LE32） |
| 0x04 | 2 | `type`（LE16） |
| 0x06 | 2 | `seq`（LE16，发送方自增，从 0 开始） |
| 0x08 | 4 | `sent_id`（LE32，本端随机会话 id） |
| 0x0C | 4 | `recv_id`（LE32，对端会话 id；未知时填 0） |

类型常量 [A]：

| 值 | 名称 | 方向 | 说明 |
|---|---|---|---|
| 0x01 | RETRANSMIT | 双向 | 请求重传某个或多个 seq（16B 时取偏移 6 的 LE16；>16B 时从 `0x10` 起每 2B 一个 LE16）[A `main.cpp:87-104`]；**IC-705 真机实测会发**，受追踪包（LOGIN/TOKEN/CONNINFO/OPEN_CLOSE/CI-V）的 `seq` 必须从 1 起递增并缓存重发，发 `seq=0` 会导致登录被静默丢弃并触发 RETRANSMIT [C 真机实测] |
| 0x03 | ARE_YOU_THERE | C→R | 探测，重发直到收到 I_AM_HERE |
| 0x04 | I_AM_HERE | R→C | 回应，携带 rig 的 `sent_id` |
| 0x05 | DISCONNECT | 双向 | 断开 |
| 0x06 | ARE_YOU_READY / I_AM_READY | 双向 | **只有一个线值**，靠方向区分：客户端发的是 ARE_YOU_READY，电台发的是 I_AM_READY |
| 0x07 | PING | 双向 | 心跳/延迟测量 |

### 2.1 PING（0x07，总长 0x15）[A]

```
[0x00] LE32 len = 0x15   ← 客户端发送填 0x15；IC-705 真机发来的 PING 实测此字段为 0x00000000 [C 真机实测]
[0x04] LE16 type = 0x07
[0x06] LE16 seq        ← 回复时必须原样带回
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x10] u8  flag        ← 0x00 请求, 0x01 回复
[0x11] LE32 timestamp  ← 回复时必须原样带回
```

### 2.2 登录（type 字段为 0，靠长度 0x80 区分）[A]

```
[0x00] LE32 len = 0x80
[0x04] LE16 0x0000
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x12] BE16 0x0070          ← LOGIN_SIZE - 0x10，固定魔数
[0x14] u8  0x01
[0x15] u8  0x00
[0x16] BE16 inner_seq       ← 登录包自己的内层序号
[0x1A] BE16 local_token     ← 客户端随机，后续 token 包原样带回
[0x1C] BE32 rig_token       ← 电台给的 token，首次登录填 0
[0x20] ... 0x40 之前的保留区一律填 0
[0x40] 16B  username（passCode 编码）
[0x50] 16B  password（passCode 编码）
[0x60] 16B  appName（ASCII，不足补 0，如 "IC-705 Client"）
```

登录响应 [A]：`len = 0x60`，`BE32 error @0x30`（0 = 成功），`BE32 rig_token @0x1C`。

### 2.3 Token（0x40）[A]

```
[0x00] LE32 len = 0x40
[0x04] LE16 0x0000
[0x06] LE16 seq
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x12] BE16 LOGIN_SIZE - 0x10 = 0x70   ← 与登录包同一个魔数字段，不能省
[0x14] u8  0x01
[0x15] u8  type        ← 0x02 = confirm（登录后必须发），0x05 = renewal（周期续期）
[0x16] BE16 inner_seq
[0x1A] BE16 local_token  ← 与登录包 [0x1A] 同一个值
[0x1C] BE32 rig_token    ← 登录响应 [0x1C] 里的值
```

**缺任何一个字段电台都会拒绝/静默丢弃**：只填 `[0x15]` 和 `[0x1C]` 是上一版文档的真实缺陷，
照那版实现会卡在握手第 4 步。字段必须与登录包保持一致（`local_token`、`inner_seq` 递增）。

### 2.4 ConnInfo（0x90，双向，长度 0x90）[A]

客户端 → 电台（声明能力与本地端口）：

```
[0x00] LE32 len = 0x90
[0x04] LE16 0x0000
[0x06] LE16 seq
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x12] BE16 CONNINFO_SIZE - 0x10 = 0x80   ← 与登录包同一魔数字段
[0x14] u8  0x01
[0x15] u8  0x03
[0x16] BE16 inner_seq
[0x1A] BE16 local_token
[0x1C] BE32 rig_token
[0x26] u8  0x10     [0x27] u8 0x80        ← 能力位
[0x28] 6B  MAC
[0x2E] ... 0x40 之前保留
[0x40] 32B rigName（显示名，ASCII，不足补 0）
[0x60] 16B username（passCode 编码，与登录包 [0x40] 同源）
[0x70] u8  1     [0x71] u8 1
[0x72] u8  0x04  [0x73] u8 0x04           ← 音频格式 LPCM16
[0x74] BE32 sampleRate（12000）
[0x78] BE32 sampleRate（12000，重复字段，两个都要写）
[0x7C] BE32 civPort（客户端监听）
[0x80] BE32 audioPort（客户端监听）
[0x84] BE32 txBuffer（0xF0）
[0x88] u8  1
```

电台 → 客户端（**布局与客户端发的包不同，不能共用一个构造函数**）[A]：

```
[0x2A] 6B  MAC                      ← main.cpp:333  memcpy(rigMac, buf.data() + 0x2a, 6)
[0x40] 32B rigName（ASCII，不足补 0） ← main.cpp:335  memcpy(nameBuf, buf.data() + 0x40, 32)
[0x60] u8  busy（非 0 = 已被其它客户端占用） ← main.cpp:331  bool busy = buf[0x60] != 0
[0x70] ... 0x88 与客户端包相同的音频参数区
```

⚠ 陷阱：客户端包的 `passCode` 正好也落在 `0x60`（96 字节处）。若把电台来的包按客户端
布局解析，就会把 passcode 首字节当 busy（实测踩到 `busy=92`＝`'\\'`，被误判成“电台忙”而
拒绝连接）。解析电台包一律走上面这张表。回复电台主动下发的 0x90 时，字节 `32..63` 需原样
从电台包复制（保留电台 GUID/MAC 标识）[A `icom_protocol.hpp:224-253` + C 真机实测]。

### 2.5 Status（0x50）[A]

`BE32 error @0x30`，`busy @0x40`，`BE16 rigCivPort @0x42`，`BE16 rigAudioPort @0x46`。
**后续 CI-V 与音频必须发往这两个端口**，不是 50001。

### 2.6 能力包（0xA8）

CI-V 地址位于 `0x42 + 0x52 = 0x94`（单字节）[A]。IC-705 默认 `0xA4`，控制器地址 `0xE0` [C]。

## 3. CI-V 封装（0x15 0x00 系列）

CI-V 帧不能裸发，必须包在 UDP 包里 [A]：

```
[0x00] LE32 len = 0x15 + civLen
[0x04] LE16 type = 0x00   （与登录包同 type，靠长度区分）
[0x06] LE16 seq
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x10] u8 0xC1            ← CI-V 数据标志
[0x11] LE16 civLen
[0x13] BE16 civSeq        ← CI-V 层序号，独立自增
[0x15] ... CI-V bytes ... （FE FE A4 E0 <cmd> ... FD）
```

> 注意：`civLen` 是 **LE16**，`civSeq` 是 **BE16**，两者字节序不同，实测最容易写反 [A]。

开/关 CI-V 流（总长 0x16）[A]：

```
[0x10] u8 0xC0
[0x15] u8 0x04   ← 0x04 开流；0x00 关流
```

> **开流与读回应的因果关系未经真机验证** [C]：示例程序在发读请求前确实先发了开流，
> 但这只证明“示例这么做”，不能证明“不开流就一定没有回应”。本项目保守地**总是先开流**
> 再发读请求；若真机上发现不开流也能读，属于可省步骤，实测后回填本段，不要凭感觉删。

## 4. 音频包

```
[0x00] LE32 len
[0x04] LE16 type
[0x06] LE16 seq
[0x08] LE32 local_id
[0x0C] LE32 remote_id
[0x10] 2B  0x00 0x80       ← 音频包标志（实测 IC-705 50003 端口下发与期望均为 00 80）[C 真机实测]
[0x12] BE16 sendseq      ← 大端递增音频帧序号（wfview 实测注释 `THIS IS BIG ENDIAN`）[B `wf_icomudpaudio.cpp:143`]
[0x14] 2B  0x00 0x00
[0x16] BE16 pcmLen        ← 大端；参考实现用 readBe16(d,0x16) 判定 [A]
[0x18] PCM 数据（LPCM 16bit 小端，单声道，12000 Hz）
```

判定音频包：`len - 0x18 == BE16@0x16` [A]。**这个字段是大端**，写反会在 480 字节帧上算出
0xE001，从而把每一帧音频都当坏包丢掉（20ms 帧 / 12000Hz / 16bit = 480 字节，跨两个字节，
字节序真的会暴露）。IC-705 的 PCM 帧长与采样率以 ConnInfo 协商值为准（本项目固定
12000 Hz / 16bit / mono）。

**发送方向**：客户端把麦克风 PCM 按同样的 0x18 头打包发往 `rigAudioPort`，seq 自增 [A]。

> **电台侧 `MOD INPUT` 必须选 `WLAN`，否则音频被静默丢弃** [C]：这是手册与社区经验，
> 未在真机上验证。实现里不能依赖它做错误判定（电台不会报错），只能在界面上给出
> 一次性提示，并如实告诉用户“收不到声音可能是电台这项设置”。

## 5. 握手时序（必须严格按序）[A]

1. 客户端把全部 UDP socket 绑定到 Wi-Fi 网卡（`Network.bindSocket(socket)`，本项目采用
   per-socket 绑定，避免 `bindProcessToNetwork` 的进程级副作用），向 `rig:<控制端口>` 发
   `ARE_YOU_THERE`，重发直到收到 `I_AM_HERE`；从该包 `sent_id` 取得 `remote_id`。
2. 发 `ARE_YOU_READY`，等 `I_AM_READY`。
3. 发登录包（len 0x80）。等 len 0x60 响应；`error != 0` 立即失败并上报（密码错/已占用）。
4. 发 token confirm（0x40，type 0x02），之后周期发 renewal（type 0x05）。
5. 发 ConnInfo（0x90）。等电台 0x90，读 `busy`；busy 表示有人在用，必须提示用户。
6. 回 0x90。
7. 等 status（0x50），取 `rigCivPort` / `rigAudioPort` 与 `error`。
8. 在 **rigCivPort** 上使用**独立的** `civ_local_id`：`ARE_YOU_THERE` → `I_AM_HERE`（取得独立的 `civ_remote_id`）→ `ARE_YOU_READY` → `I_AM_READY` → 受追踪发开 CI-V 流（0xC0 0x04）[A `main.cpp:153-155,271-275` + C 真机实测]。
9. 在 **rigAudioPort** 上使用**独立的** `audio_local_id`：`ARE_YOU_THERE` → `I_AM_HERE`（取得独立的 `audio_remote_id`）→ `ARE_YOU_READY` → `I_AM_READY` [A `main.cpp:155` + C 真机实测]。
10. 进入正常运行：控制包周期 PING 做心跳，CI-V 读写与音频双向收发。

> 第 10 步之后的**重发间隔、超时判定都是客户端策略，不是协议**。见第 6 节。

### 5.1 PING 是双向的 [A]

客户端不能只发心跳、不回电台的心跳。`reference/icom-udp-example/main.cpp:79-84`：

```cpp
static void handlePing(Stream& s, const std::string& rigIp, int rigPort, const uint8_t* d, size_t len) {
    if (len != PING_SIZE || packetType(d, len) != CMD_PING) return;
    if (readLe16(d, 6) == 0 && ...)                       // p[0x10] == 0：对方在请求
        sendUntracked(s, rigIp, rigPort, pingReply(d, s.localId, s.remoteId));
    else if (readLe16(d, 6) == s.pingSeq)                  // p[0x10] == 1：对方在回我们
        s.pingSeq++;
}
```

即：**收到 `p[0x10] == 0` 的 PING 必须回 `p[0x10] == 1` 的回复**，否则电台侧会认为客户端失联。
客户端自己的心跳则继续按第 6 节的间隔发。

实测验证方式（本仓库已做）：`tools/mock_ic705/` 每 500 ms 主动发 PING 请求，连续 2 s 收不到
客户端回复就不再回应客户端的心跳，`MockRadioIntegrationTest` 断言 4 s 后链路仍为 READY。
把 mock 的“记录客户端回复”逻辑去掉（负向对照）时该用例确实失败，报
`心跳超时：1538ms 没有 PING 回复`。

## 6. 客户端超时与重试策略（**项目策略，不是协议**）

以下数值全部是本项目的工程选择，`TxSafetyConfig` / 传输层配置可改，**不得当成协议规范**：

| 策略 | 取值 | 理由 |
|---|---|---|
| `ARE_YOU_THERE` 重发间隔 | 500 ms | 太密会刷爆电台的探测处理，太疏首次连接慢 |
| PING 间隔 | 500 ms | 心跳要能快速感知断链 |
| 连续无 PING 回应判链路失效 | 3 次（1.5 s） | 一次性丢包不能停发，连续丢失才算断 |
| PTT 命令未收到 FB | 重发 3 次，间隔 200 ms | 停发是安全动作，必须重试到确认 |
| 停发确认最终退出 | 断链后等 3 s 仍无 FB → 解除静音但保留告警 | 电台状态未知时既要能说话，也要让用户知道风险 |

**发射安全相关协议事实**（`[A]` 级别的只有第一条）：

- PTT 是 CI-V `0x1C 0x00 <00|01>`，走 CI-V 封装。**没有独立的 UDP “发射”包** [A]。
- 停发的可靠做法：发 PTT=0x00 后要求电台回 `FB`；收不到 `FB` 时重发，仍失败则标记链路故障
  并告警。不能只发一次就当停发成功（本项目策略，见上表）。
- 心跳基于控制包 PING 的往返；CI-V 层繁忙不能作为心跳依据（电台可能正在扫描）。

## 7. 待实测确认项（不猜，实测后回填）

1. ✅ **已真机实测确认**：IC-705 的控制端口确为 `50001`（局域网与自带热点模式均实测连接成功）。
2. 不开 CI-V 流时读请求是否真的没有回应 [C]（尚未专项负向测试）。
3. 电台 `MOD INPUT` 非 `WLAN` 时音频是否确实静默丢弃 [C]（尚未专项负向测试）。
4. ✅ **已真机实测确认**：IC-705 在 WLAN 下确实会发送 `RETRANSMIT (0x01)`，控制/CI-V/音频均须受追踪发送并维护发送历史响应重传。
5. ✅ **已真机实测确认**：TX 音频头 `[0x10..0x11]` 须为 `0x00 0x80`、`[0x12..0x13]` 须为 `BE16 sendseq`（与 `wf_icomudpaudio.cpp` 一致，见 §4；此前填 0 时 IC-705 无语音调制输出，修正后实机发射正常）。
6. 0xA8 能力包在 IC-705 上是否一定先于 status 到达（示例按顺序读 [A]，本项目按
   “收到即解析”实现，不强制顺序；尚未专项负向测试）。
