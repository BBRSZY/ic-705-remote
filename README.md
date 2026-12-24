# IC705 remote

面向 **Icom IC-705** 便携短波/UV 电台的 Android 远程控制与双向语音客户端，原生支持 **Wi-Fi UDP（Icom RS-BA1 协议）** 与 **蓝牙 SPP（CI-V 控制）**，采用纯 Kotlin + 原生 XML 视图构建，兼容低至 Android 7.1.2（API 25）的户外执法仪/便携终端与现代通用 Android 手机。

## 直接下载安装（v0.4.2）

- **通用 Android 手机版**：[IC705_remote-generic.apk](releases/IC705_remote-generic.apk)（`com.ic705.app.generic` · `0.4.2-generic` · Android 7.1+ / API 25–34）
- **执法记录仪专用版（DSJ-HECH1A1）**：[IC705_remote-bodycam.apk](releases/IC705_remote-bodycam.apk)（`com.ic705.app.bodycam` · `0.4.2-bodycam` · Android 7.1+ / API 25–34）

---

## 核心特性

- **双链路接入**
  - **Wi-Fi UDP（RS-BA1）**：完整实现控制流（Discovery / Login / Token / ConnInfo / Status）、CI-V 数据流与 12 kHz PCM 双向语音流，支持无外网 IC-705 热点与 4G 移动数据共存（`AndroidWifiSocketBinder` 显式绑定 `TRANSPORT_WIFI`）。
  - **蓝牙 SPP**：低功耗纯控制链路，自动隐藏频谱与 Wi-Fi 语音模块；在 `bodycam` Root 模式下支持蓝牙 HFP SCO 音频联动与 `DATA OFF MOD` 自动切换/恢复。
- **电台操控、仪表与扫描**
  - 实时频率、模式、滤波、中继差频与哑音（CTCSS / DTCS）、发射功率、静噪、RF/AF 电平、NR / NB / 前放 / 衰减控制。
  - 实时频谱瀑布图（Scope）、多用表（S 表 / 功率 / SWR / ALC / COMP / Vd / Id）、自动 SWR 扫频绘图。
  - 频率扫描与收藏信道扫描，支持完整/精简视图切换与模块显隐停流联动。
- **半双工语音与发射安全**
  - 本地防啸叫半双工语音引擎（发射前静音清缓冲、发射超时 TOT 保护、停发确认告警）。
  - 支持 Wi-Fi 链路下的 QSO 录音回放与 T1–T6 本地音频槽位播报。
- **实体按键与双版本架构**
  - 原生支持实体 PTT 与 1–3 号自定义侧键录制绑定，双风味隔离执法仪专用硬件适配与通用手机体验。

---

## 双风味（Product Flavors）说明与构建

项目通过 `edition` 维度提供两个独立风味，可并存安装：

| 维度 | `bodycam`（DSJ-HECH1A1 执法仪专用版） | `generic`（通用 Android 手机版） |
| --- | --- | --- |
| 包名（`applicationId`） | `com.ic705.app.bodycam` | `com.ic705.app.generic` |
| 应用名（`app_name`） | `IC705 remote` | `IC705 remote` |
| 硬件键策略 | 锁定 `KEYCODE_PTT(286)`，注册厂商按键广播，支持 1–3 号推荐侧键与 Root 底层事件监听 | 不锁定 `286`，支持触屏按住/锁定 PTT、音量键/线控/蓝牙外接 PTT 快捷绑定 |
| 硬件渲染与布局 | 关闭主界面/设置页硬件加速（规避 Adreno 506 花屏），适配 640×960 小屏 | 开启硬件加速，启用全面屏安全边距（WindowInsets） |
| 专属扩展能力 | FM2018 麦克风激活引导、Root 盲操三色灯/震动反馈、CPU 省电限频、蓝牙 HFP 联动 | 通用音频输出路由（默认/外放/听筒）、外接 PTT 一键预设 |

### 环境要求

> **注意**：当前仓库的 `android-app/` 目录未内置 `gradlew` / `gradle/wrapper`，请在本地安装对应版本的 Gradle 与 JDK 后直接调用 `gradle` 命令构建。

- **JDK**：JDK 17（例如 Eclipse Temurin 17）
- **Gradle**：Gradle 8.7（兼容 AGP `8.4.2` / Kotlin `1.9.24`）
- **Android SDK**：`compileSdk = 34`，`minSdk = 25`（在 `android-app/local.properties` 中配置 `sdk.dir` 或设置环境变量 `ANDROID_HOME`）

### 常用构建与测试命令

在 `android-app/` 目录下执行：

```bash
# 运行全部 5 个模块的离线单元测试（含 bodycam 与 generic 双风味）
gradle :core-protocol:test :core-audio:test :core-hardware:testDebugUnitTest :core-transport:testDebugUnitTest :app-ui:testBodycamDebugUnitTest :app-ui:testGenericDebugUnitTest

# 构建执法仪专用版 Debug APK
gradle :app-ui:assembleBodycamDebug

# 构建通用手机版 Debug APK
gradle :app-ui:assembleGenericDebug
```

---

## 5 模块架构概览

```text
android-app/
├── core-protocol/   # 纯 Kotlin JVM：Icom UDP 帧编解码、CI-V 指令/应答、频谱、信道扫描、SWR 扫频引擎
├── core-transport/  # Android Library：Wi-Fi UDP 传输与重传状态机、Wi-Fi Socket 绑定、蓝牙 SPP 传输
├── core-audio/      # Android Library：12 kHz 半双工语音引擎、QSO 录音/回放、本地音频发射源
├── core-hardware/   # Android Library：实体 PTT 分发与去重、厂商按键广播接收器
└── app-ui/          # Android App：主界面、频谱瀑布图/多用表/SWR 视图、设置页与 bodycam/generic 双风味实现

tools/
├── mock_ic705/      # 本地 Python 模拟 IC-705 UDP 服务器（离线联调与自测）
├── probe_real_radio.py  # 真机 IC-705 握手与读频诊断探针
└── dsj_probe/       # DSJ-HECH1A1 设备信息与按键探测脚本

docs/
├── icom_udp_protocol.md              # Icom Wi-Fi UDP 协议笔记
├── civ_commands.md                   # CI-V 指令整理
├── dsj_hech1a1_device.md             # DSJ-HECH1A1 硬件实测档案
└── DSJ_HECH1A1_ROOT_AND_ENV_GUIDE.md # DSJ-HECH1A1 Root 与环境配置指南
```

---

## 硬件与联调说明

### 1. IC-705 Wi-Fi UDP 联调

1. 在 IC-705 开启 WLAN（可连接局域网路由器，或使用电台自带 AP 热点，默认网关 `192.168.59.1`，控制端口 `50001`）。
2. 在电台 `SET > WLAN Set > Network User1` 设置你的用户名与密码。
3. 真机联调测试与诊断脚本支持通过 **JVM 系统属性 / 环境变量** 或 `android-app/local.properties` 注入参数（切勿将真实密码提交到仓库）：

```properties
# android-app/local.properties（已加入 .gitignore）
real.host=192.168.59.1
real.port=50001
real.user=ic705
real.password=<YOUR_PASSWORD>
real.btMac=00:11:22:33:44:55
```

- 运行真机握手探针：
  ```bash
  python -X utf8 tools/probe_real_radio.py --host 192.168.59.1 --port 50001 --user ic705 --password <YOUR_PASSWORD>
  ```
- 运行真机只读集成测试（不触发 PTT）：
  ```bash
  gradle :core-transport:testDebugUnitTest -Dreal.host=192.168.59.1 -Dreal.port=50001 -Dreal.user=ic705 -Dreal.password=<YOUR_PASSWORD>
  ```

### 2. IC-705 蓝牙 SPP 联调

1. 先在 Android 系统蓝牙设置中与 IC-705 完成配对。
2. 在 App「连接设置」页选择已配对的 IC-705 设备即可建立蓝牙 CI-V 控制链路。

### 3. DSJ-HECH1A1 执法记录仪适配

详见 [docs/dsj_hech1a1_device.md](docs/dsj_hech1a1_device.md) 与 [docs/DSJ_HECH1A1_ROOT_AND_ENV_GUIDE.md](docs/DSJ_HECH1A1_ROOT_AND_ENV_GUIDE.md)（包含 Android 7.1.2 API 25 约束、Adreno 506 花屏规避、FM2018 麦克风激活及 Root 扩展说明）。

---

## 参考资料与致谢

- **Icom UDP 协议上游参考**：Jouni OH3CUF 的 `icom-udp-example`（MIT License，用于对照验证 RS-BA1 UDP 握手、保活与重传机制）。
- **Icom 官方文档**：Icom Inc. 官方发布的 *IC-705 CI-V Reference Manual*（可在 Icom 官网支持页面下载）。

---

## 开源协议

本项目基于 **GNU General Public License v3.0 (GPL-3.0)** 开源，详见 [LICENSE](LICENSE)。

---

## 业余无线电合法合规与安全免责声明

1. **合法合规发射**：使用本软件控制无线电收发信机进行任何发射操作前，操作者必须持有当地无线电管理机构颁发的有效业余无线电台执照与操作证，严格遵守所在国家或地区的无线电频率划分、发射功率限制及通联规范。
2. **假负载测试与天线安全**：在首次联调 PTT、音频增益或 SWR 扫频功能时，请务必先接入合规的 **50 Ω 假负载** 或确认天线驻波比正常，避免因驻波过高或误触发导致电台功放损坏。
3. **免责条款**：本软件按“现状（AS IS）”提供，不附带任何明示或暗示的担保。因网络延迟、链路中断、软件缺陷、硬件异常或操作不当导致的电台持续发射、设备损坏、电磁干扰或其他直接/间接损失，作者及贡献者不承担任何责任。
