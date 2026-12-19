# DSJ-HECH1A1（和成视讯 4G 执法记录仪）实机摸底记录

## 现状（2026-11-23 阶段 5 收口实测现状）

- **已接入真实设备并完成阶段 1~5 实机摸底与验证**：序列号 `91059a3d`，原始采集见
  `docs/dsj_hech1a1_probe_20261122-202635.md`（静态基线）及 `docs/dsj_hech1a1_keys_live_20261122-203000.txt`。
- **最新实测通过项（含 `16:48:41` 去电话权限终版 APK 回归）**：
  - Wi-Fi 控制/多用表/频谱/双向语音/防啸叫、IC-705 自带无外网热点 + 4G 共存、断开与划掉后台重连；
  - 实体 PTT `KEYCODE_PTT`（真实整数 `keyCode=286`）厂商广播 + 前台按键双路去重真机生效，Wi-Fi 亮屏/熄屏发射及蓝牙 SPP 实体 PTT 均通过；
  - `PARTIAL_WAKE_LOCK` (`ic705:link_keepalive`) 与省电白名单引导实测生效；已摸底 4 颗阶段 6A 候选侧键。
- **未完成 / 不阻塞结项的待测项**：
  - `#12`（15~30 分钟拔线熄屏防杀）已于 **2026-11-25 阶段 7B 真机实测通过**（App 保活、电台在线、`PARTIAL_WAKE_LOCK` 持有及盲按 `286` 发射正常）；
  - `#16`（`PROPERTY_OUTPUT_FRAMES_PER_BUFFER` 音频缓冲帧数）为不阻塞结项的待量化项。
- **实体 PTT 键值约束**：代码已通过 `"KEYCODE_PTT"` 名称匹配及运行期录键兼容，绝不硬编码厂家整数值。

## 一键采集

```powershell
# 1. 装好 platform-tools，USB 连设备，开 USB 调试，设备上点“允许”
# 2. 采集（-KeyCaptureSeconds 10 会提示你在设备上按 PTT）
powershell -ExecutionPolicy Bypass -File tools\dsj_probe\adb_probe.ps1 -KeyCaptureSeconds 10
# 3. 产物：
#    docs/dsj_hech1a1_probe_<时间戳>.md      ← 原始采集
#    docs/dsj_hech1a1_keys_<时间戳>.txt      ← 按键原始事件
```

> 脚本文件是 **UTF-8 with BOM**。用 Windows PowerShell 5.1（`powershell.exe`）跑没问题；
> 若另存成无 BOM 的 UTF-8，5.1 会按 ANSI 读，中文全变乱码并报语法错误——这是本机实测
> 踩过的坑，不是猜测。

## 逐项命令与判读

| # | 项目 | 命令 | 实测值 | 判读要点 |
|---|---|---|---|---|
| 1 | 型号/品牌 | `adb shell getprop ro.product.model`、`ro.product.brand`、`ro.product.manufacturer` | `DSJ-HECH1A1` / `DSJ-HECH1A1` / `DSJ-HECH1A1` | 与 DSJ-HECH1A1 对上 |
| 2 | Android 版本 | `adb shell getprop ro.build.version.release`、`ro.build.version.sdk` | `7.1.2` / `25` | 与规格一致，`minSdk=25` 正确 |
| 3 | ABI | `adb shell getprop ro.product.cpu.abi` | `arm64-v8a` | Oboe/原生库只需 `arm64-v8a` |
| 4 | ROM 指纹 | `adb shell getprop ro.build.fingerprint` | `Android/msm8953_64_c350/msm8953_64_c350:7.1.2/N2G47H/server11191655:user/release-keys` | 记录同批次复现 |
| 5 | 屏幕尺寸/密度 | `adb shell wm size`、`adb shell wm density` | `640x960` / `240`（hdpi，1dp=1.5px） | 精简模式按 640x960@hdpi 排大字号 |
| 6 | 输入设备 | `adb shell getevent -pl` | 共 8 个节点：实体功能键在 `/dev/input/event1`（`matrix_keypad`：PTT=`0x00fa`/250、DVR=156、CAMERA=212、MEDIA_REWIND=167、SOS=248）；电源/音量在 `event0`（`qpnp_pon`）；触摸在 `event2`（`goodix-ts`）；`event7 Button Jack` 等其余节点不响应 PTT | 实体 PTT 只走 `event1` (`matrix_keypad`)；`event7` 实测不上报，此前猜测已否决 |
| 7 | **PTT 键值** | `adb shell getevent -lt`（按一下 PTT，Ctrl+C 停） | **实测**：内核 `/dev/input/event1`（`matrix_keypad`）`EV_KEY 00fa`（250），`.kl` 为 `key 250 PTT`；Android 层 `KeyEvent` 名为 **`KEYCODE_PTT`**，**2026-11-23 日志实测真实整数 `keyCode=286`** | 采集件 `dsj_hech1a1_keys_live_20261122-203000.txt` 与 `[实体PTT]` 日志；代码按名称匹配且支持运行期录键，不硬编码整数 |
| 8 | 键是按下/松开两态还是单击 | 同 #7，看是否成对出现 `DOWN`/`UP` | **实测：是两态**。4 次按键均成对，其中 3 次按住 2.0~2.6s、1 次短按 0.23s | 支持“按住发射/松开停”，无需退回点按切换 |
| 9 | 熄屏是否仍收 KeyEvent | `adb shell input keyevent 26` 熄屏，按 PTT 后查 `dumpsys activity broadcasts` | **实测：熄屏（`mWakefulness=Dozing`）时按 3 次，仍产生 6 条 `KEY_EVENT` 广播，屏幕没有被点亮**；时间戳 20:30:53/20:30:58/20:31:32/20:31:35…均晚于熄屏时刻 20:30:48 | 广播路径在熄屏下可用，精简模式不必依赖无障碍；但**收广播不等于能持续收音频**，音频仍需前台服务 + WakeLock |
| 10 | 厂家广播 action/extra | `adb shell logcat -v time \| findstr /i broadcast`（边按键边看） | **实测有，且是双路径**：系统进程（uid 1000）在每次按下/松开都发 `act=android.intent.action.KEY_EVENT`，extra 为 `android.intent.extra.KEY_EVENT`，值是 `KeyEvent{action=ACTION_DOWN/UP, keyCode=KEYCODE_PTT, scanCode=0, deviceId=-1}`；manifest 接收器可收（出厂录音 App `com.xigu.uct.ui` 的 `com.ptyt.recorder.receiver.KeyBroadCastReceiver` 就收了，exported=true，无 receiverPermission） | 采集件 `dumpsys activity broadcasts` 历史记录；广播 **down/up 都发**，可直接做按住发射 |
| 11 | 无障碍可用性 | `adb shell settings get secure enabled_accessibility_services`、`accessibility_enabled` | `null` / `0` | 出厂未启用无障碍；实测厂商广播+前台双路径已稳定覆盖亮/熄屏实体 PTT，阶段 5 无需开启无障碍 |
| 12 | 服务是否被系统杀 | `adb shell dumpsys activity services \| findstr /i ic705` | **未完成（2026-11-23 第 4 步 15~30 分钟拔线熄屏防杀先略过，标记未完成）** | 阶段 5 省电白名单与 `PARTIAL_WAKE_LOCK` 已生效，拔线长时防杀留待后续补测 |
| 13 | 省电白名单 | `adb shell dumpsys deviceidle whitelist` | 出厂仅 downloads 与 `com.kylindev.totalk`；**2026-11-23 实测**：通过 App 内“白名单”引导加入后显示“已豁免” | 实机允许自加白名单，阶段 5 白名单引导已验收通过 |
| 14 | 音频路由 | `adb shell dumpsys audio \| findstr /i "device: src: dst:"` | `STREAM_MUSIC` 当前走 `speaker`（另有 headset 10 / headphone 10 档）；`STREAM_VOICE_CALL` 走 `earpiece`；`STREAM_BLUETOOTH_SCO` 存在 | 防啸叫必须靠“发射时静音喇叭”而不是依赖路由；耳机插入会切 headset |
| 15 | 网络共存 | `adb shell dumpsys connectivity \| findstr /i "Active default network"` | **2026-11-22**：`Active default network: 100` = WIFI（SSID `<HOME_WIFI_SSID>`，`192.0.2.x/24`）；<br>**2026-11-23 户外AP实测**：连接 IC-705 自带无外网热点（`SSID="IC-705"`，`wlan0 192.168.59.10/24`，网关 `192.168.59.1`，`Active default network: 101`，`explicitlySelected{true}`），手机同时开启 4G 移动数据 | `AndroidWifiSocketBinder` 显式绑 `TRANSPORT_WIFI` 有效：建链、读频、瀑布图、语音收听、假负载按 PTT 发射、断连重连均实测通过 |
| 16 | 音频缓冲帧数 | App 内读 `AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER` | **未实测（不阻塞阶段 5 结项的待量化项）** | 已实际在真机跑通 12kHz/48k→12kHz 语音收发与半双工防啸叫；精确硬件延迟帧数留待后续补充量化 |
| 17 | 唤醒锁是否生效 | `adb shell dumpsys power \| findstr /i wake_lock` | **2026-11-23 实测生效**：`PARTIAL_WAKE_LOCK 'ic705:link_keepalive' ACQ=-2m14s831ms LONG (uid=10073 pid=8823)`（同步见 `AudioMix` 活跃） | 阶段 5 实测确认保活唤醒锁已长持生效 |
| 18 | **麦克风是否被系统/厂家进程长期占用** | `dumpsys media.audio_flinger`（看 `No input streams` / `Input thread`）＋ `cat /proc/asound/card0/pcm*c/sub0/status`（看 `RUNNING`） | **实测：空闲时没有被占用**。2 分 42 秒内 10 次采样（20:45:09~20:47:51），每次都是 `No input streams.`=1、`Input thread`=0、所有采集 pcm 状态 `closed`、`captureRunning=0`；同一份 dump 里同时有 4 个 `Output thread`，说明采样方法有效而非 dump 缺段 | 空闲无录音会话；但**不代表不会被抢占**，见下方“麦克风占用”小节的三条限制 |

## 实体 PTT 实测证据（2026-11-22，原始数据）

### 1）内核层：`/dev/input/event1`（`matrix_keypad`），code 250

```
[ 1181.440459] /dev/input/event1: EV_MSC  MSC_SCAN 00000004
[ 1181.440459] /dev/input/event1: EV_KEY  00fa     DOWN
[ 1184.090661] /dev/input/event1: EV_MSC  MSC_SCAN 00000004
[ 1184.090661] /dev/input/event1: EV_KEY  00fa     UP
```

- `00fa` = 250；`getevent` 打不出名字，因为 **250 在 AOSP 的 KEY_* 表里没有定义**，是厂家自定义。
- `/system/usr/keylayout/matrix_keypad.kl` 关键内容（`cat` 实测）：

```
key 248    SOS
key 250    PTT
key 156    DVR
key 212    CAMERA
key 167    MEDIA_REWIND
```

- **注意**：`event7`（`Button Jack`）虽然声明了 `KEY_VOICECOMMAND`、`BTN_4~7`，但按 PTT 时
  **它一个事件都没上报**。之前的候选判断被实测否掉，PTT 只在 `matrix_keypad` 上。

### 2）Android 层：`KEYCODE_PTT`

`dumpsys activity broadcasts` 历史记录原文：

```
Intent { act=android.intent.action.KEY_EVENT flg=0x10 (has extras) }
extras: Bundle[{android.intent.extra.KEY_EVENT=KeyEvent { action=ACTION_DOWN, keyCode=KEYCODE_PTT,
        scanCode=0, metaState=0, flags=0x0, repeatCount=0, eventTime=0, downTime=0, deviceId=-1, source=0x0 }}]
caller=android 1652:system/1000
Deliver #0: (manifest)
  name=com.ptyt.recorder.receiver.KeyBroadCastReceiver
  packageName=com.xigu.uct.ui
  enabled=true exported=true
```

结论与影响：

1. 这台 ROM 把 **`PhoneWindowManager.interceptKeyBeforeQueueing` 改成在按键 down/up 时补发
   `android.intent.action.KEY_EVENT`**（logcat 里能看到 `PhoneWindowManager.sendKeyBroadcast:5932/6038`
   的调用栈）。**2026-11-23 实机复核证实**：`KEY_EVENT` 广播（`路径=厂商广播`）与前台 Window `dispatchKeyEvent`（`路径=前台按键`）均会到达，`HardwarePttDispatcher` 跨路径去重在真机生效（每次按放仅触发 1 次按下与 1 次松开）。
2. **2026-11-23 实测确认 `KEYCODE_PTT` 整数键码为 `286`**（日志 `[实体PTT] 按下 KEYCODE_PTT(keyCode=286)`）。代码仍坚持不硬编码整数，默认按 `KeyEvent.keyCodeToString(code).equals("KEYCODE_PTT")` 匹配并兼容录制持久化自定义键码。
3. 广播同时带 DOWN 与 UP，且 `deviceId=-1 / scanCode=0`（是重新构造的 KeyEvent，不是原始输入设备事件），
   **只能用来判断按下/松开，不能拿来算长按计时用的原始时间戳**（`eventTime=0`）。
4. 出厂录音 App `com.xigu.uct.ui` 用 **manifest 接收器 + exported=true** 就能收，说明没有
   receiverPermission 限制；我们的接收器同样可静态注册（需 `android:exported="true"`）。
5. 机器上虽有 `com.nawensoft.nsptt`（注册 `MEDIA_BUTTON`，未跑后台），但 **2026-11-23 `diag_ptt.txt` 实测纠正**：`/system/bin/ptt_socket_app` 运行用户是 `wifi`（高通 Wi-Fi 射频产测守护进程），**并非对讲抢键进程**；全机只有 `com.xigu.uct.ui` 静态注册了 `android.intent.action.KEY_EVENT`（同时注册 `PTT.down` / `ACTION_PTTKEY_DOWN`），且其在退出后不会在后台拉起或拦截按键；`com.nawensoft.nsptt` 与 `com.kylindev.totalk` 亦均未在后台运行。
6. **2026-11-23 实体 PTT 实测复核**：亮屏 3 次 + 熄屏 3 次按下/松开实体 PTT，系统精确发出 12 次 `PhoneWindowManager.sendKeyBroadcast:5932`（行 `6037` DOWN / `6038` UP），熄屏状态下屏幕保持熄灭不被点亮。

### 3）熄屏验证（已完成）

熄屏（`mWakefulness=Dozing`）状态下按 3 次 PTT，`dumpsys activity broadcasts` 仍新增 6 条
`KEY_EVENT`（3 组 DOWN/UP），时间戳 20:30:53 / 20:30:58 / 20:31:32 / 20:31:35，均晚于熄屏时刻
20:30:48，且屏幕**未被按键点亮**。结论：**2026-11-23 阶段 5 已真机实测确认 App 在亮屏、熄屏下均稳定收到 `KEYCODE_PTT(286)` 触发发射与语音调制，且蓝牙 SPP 模式下实体 PTT 发射/停发无异常通过**（但 15~30 分钟拔线熄屏防杀尚标记未完成）。音频持续保活仍依赖前台服务 + `PARTIAL_WAKE_LOCK`。

### 4）麦克风占用（2026-11-22 20:45:09 ~ 20:47:51，10 次采样）

命令：

```powershell
adb shell dumpsys media.audio_flinger      # 找 "No input streams." / "Input thread"
adb shell cat /proc/asound/card0/pcm*c/sub0/status   # 找 "RUNNING"
```

实测输出（每次采样一致）：

```
No input streams.          ← AudioFlinger 明确声明当前没有任何输入流
Input thread 计数 = 0
Output thread 计数 = 4     ← 输出线程存在，证明这份 dump 是完整的
/proc/asound/card0/pcm*c/sub0/status = closed   （全部采集节点）
captureRunning = 0
```

结论：**空闲状态下，系统进程与厂家进程（录音 App `com.xigu.uct.ui`、公网 PTT `com.nawensoft.nsptt`）都没有长期占着麦克风**。
`com.nawensoft.nsptt` 只有一个 `com.qq.e.comm.DownloadService` 在跑，不碰音频输入。

**限制与已证实结论：**

1. 空闲态无录音会话不等于运行时不会被抢占：Android 无 root 时 MIC 为互斥资源。
2. **2026-11-23 已实测确认**：出厂执法记录仪（`com.xigu.uct.ui`）在前台或后台持麦时与本 App 互斥，会导致本 App `AudioRecord.startRecording()` 失败；必须退出记录仪释放麦克风后再使用本 App 试麦/发射。
3. 本 App 采集路径已加底噪门槛（`MIN_VALID_VOICE_PEAK=300`）与异常显式告警，不会将仅电路底噪误判为有效拾音或静音糊过去。

#### 2026-11-23 实机音频硬件取证补充（FM2018 开关与 `persist.sys.mic.modle`）

- 主板音频 HAL（`/system/lib/hw/audio.primary.msm8953.so`）带有 FM2018 硬件语音处理开关（`/sys/class/fm2018/function/hec_main_mic_switch`、`fm2018_media_mic_switch`、`fm2018_sub_mic_switch`）及持久化属性 `persist.sys.mic.modle`。
- 实测当 `persist.sys.mic.modle=0` 时，所有标准 `AudioRecord` 通道（含自带录音/滔滔对讲）虽可正常打开且 ALSA 处于 `RUNNING`，但仅采到 `3~74` 的本底电路底噪（接近 `0`）；打开出厂执法记录仪（`com.xigu.uct.ui`，以 `16000 Hz` 单声道 `AudioSource.MIC` 录音）后属性变为 `persist.sys.mic.modle=2` 且在退出记录仪后保持持久化，此时机身内置麦恢复正常拾音并可向 IC-705 正常调制发射。
- **2026-11-23 重启与 HAL `wsl/` 机制实测结论**：
  - 彻底重启 DSJ-HECH1A1 前后，实测 `persist.sys.mic.modle` 均保持为 `2`，但内核重启会重置 FM2018 硬件状态，开机后直接打开本 App 试麦仍会失败；
  - `audio.primary.msm8953.so` 内的原厂 `wsl/` 逻辑控制上述三个 `/sys/class/fm2018/function/*` 节点（实测 SELinux `permissive=0` 禁止普通进程/shell 直接读写该 sysfs），仅在出厂记录仪触发录音打开 `fm2018_media_mic_switch` 后，播放流才因日志 `wsl/media mic is still open,cannot disable main mic!!` 保持主麦不断开。
  - 因此 **DSJ-HECH1A1 每次重启后，需先打开一次出厂记录仪触发录音并关闭释放，本 App 试麦与发射即可正常使用**。
- 实测同时确认：**出厂执法记录仪处于录音/后台持麦时与本 App 互斥**，本 App `AudioRecord.startRecording()` 会因麦克风被占而失败，需退出记录仪释放麦克风后再试麦/发射。

### 5）实体 PTT 与待核实项（更新至 2026-11-23）

- **前台 `KeyEvent` 与双路径去重（已实测确认）**：前台 `dispatchKeyEvent`（`路径=前台按键`）与厂商广播（`路径=厂商广播`）均会触发，`HardwarePttDispatcher` 在真机上正常去重，无重复起发或误松开。
- **`KEYCODE_PTT` 整数值（已实测确认）**：实机 `[实体PTT]` 日志确认真实键码为 **`286`**（Wi-Fi 与蓝牙 SPP 双模均实测通过）。
- **15~30 分钟拔线熄屏防杀（#12，未完成）**：2026-11-23 第 4 步先略过，标记为**未完成**，留待后续补测长时后台/熄屏与被杀重连表现。

### 6）阶段 6A 候选快捷通道侧键实测（2026-11-23）

实机运行 `getevent -lt` 并读取 `/system/usr/keylayout/matrix_keypad.kl` 后测出 4 颗物理侧键：

| 序号 | 内核设备 | `getevent` 上报名 | `.kl` 配置行 | 实测备注 / 风险提示 |
|---|---|---|---|---|
| 1 | `/dev/input/event1` (`matrix_keypad`) | `EV_KEY KEY_BOOKMARKS` | `key 156 DVR` | `diag_ptt.txt` 曾实测系统发 `KEYCODE_DVR` 广播 |
| 2 | `/dev/input/event1` (`matrix_keypad`) | `EV_KEY KEY_CAMERA` | `key 212 CAMERA` | 来自 `matrix_keypad`，`.kl` 映射为 `CAMERA` |
| 3 | `/dev/input/event0` (`qpnp_pon`) | `EV_KEY KEY_VOLUMEDOWN` | 未在 `matrix_keypad.kl` | 标准音量减键，系统默认调节媒体/通话音量且熄屏广播行为与厂家侧键不同，选作快捷通道需注意拦截与副作用 |
| 4 | `/dev/input/event1` (`matrix_keypad`) | `EV_KEY KEY_RECORD` | `key 167 MEDIA_REWIND` | `.kl` 写 `MEDIA_REWIND`，但此前 `diag_ptt.txt` 广播实测为 `KEYCODE_MEDIA_RECORD`，阶段 6A 须以运行时实际收到的 `KeyEvent` 名称/录键为准，禁止仅凭 `.kl` 猜测 |

- **是否拉起出厂应用情况**：暂未专项验证连续按下上述 4 颗侧键时是否会拉起出厂录音/相机等应用（此前退出出厂记录仪 `com.xigu.uct.ui` 后按实体 PTT 未被拉起，阶段 6A 正式录键集成时一并复测这 4 颗键的前后台行为）。

### 7）Root、开机自启 FM2018 麦与蓝牙从机改造封存（2026-12-09）

#### A. 已完成（已真机实测验收封存）

1. **底层摸底与 9008 救砖底包**：
   - 实测 `ro.boot.verifiedbootstate=orange`、`secure: no`（无硬件签名锁）、标准 `MSM8953 QRD eMMC`；`/system` 挂在 `dm-0`（`dm-verity enforcing`），`/data` 挂在 `dm-1`（强制加密）；精简版 Fastboot 禁用 `flash`/`boot`/`reboot`/`oem edl`。
   - 已通过 `adb reboot edl` + `QFIL 2.0.3.5` + `prog_emmc_firehose_8953_ddr.mbn` 只读备份 8 个原厂分区（`boot`、`recovery`、`aboot`、`modem`、`modemst1`、`modemst2`、`fsg`、`persist`）及原厂 GPT 表与 `sha256sums.txt` 至仓库外目录 `<BACKUP_DIR>/stock_partitions/`。
2. **纯净 Root（`Magisk v25.2`）**：
   - 使用官方 `Magisk v25.2` 修补原厂 `boot.img`（勾选保留强制加密与 AVB/dm-verity，不改 `/system`）并尾部补零对齐至完整 64 MB（`67,108,864` 字节 = `131,072` 扇区），经 QFIL 9008 写入 `boot` 分区一次点亮。
   - 实测 `adb shell su -c id` 返回 `uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0`，`magisk -v` 返回 `25.2:MAGISK:R`，SELinux 保持 `Enforcing`，原有数据、Wi-Fi、蓝牙与 `IC705 remote` 无退化。
3. **阶段 5A：FM2018 麦克风开机自动激活**：
   - 实测激活前后 4 个 sysfs 节点（`fm2018_vdd`、`fm2018_reset`、`fm2018_mic_gpio_switch`、`fm2018_media_mic_switch`）由 `0 → 1`。
   - 已部署 Magisk 无系统开机脚本 `/data/adb/service.d/99_fm2018_mic.sh`（`chmod 755`），设备彻底重启后无需再打开出厂记录仪，直接在 `IC705 remote` 试麦通过。
4. **阶段 5B：可逆屏蔽系统 OTA 升级**：
   - 通过 `pm disable-user --user 0` 禁用 `com.ptyt.systemupdate`、`com.adups.fota.sysoper`、`com.qrd.omadownload`（未变动其他出厂软件，随时可 `pm enable` 还原）。
5. **阶段 5C-1：蓝牙音箱 + 蓝牙手咪从机模式**：
   - 核实原厂 `/system/app/Bluetooth/Bluetooth.apk` 已内置 `A2dpSinkService` / `HeadsetClientService`，`/etc/audio_policy.conf` 已包含 `AUDIO_DEVICE_IN_BLUETOOTH_A2DP`，底层 `bluetooth.default.so` 支持动态开关 `persist.service.bt.a2dp.sink`。
   - 设置 `persist.service.bt.a2dp.sink=true` 与 `persist.service.bt.hfp.client=true` 重启蓝牙后，`A2dpSinkService`、`HeadsetClientService`、`AvrcpControllerService` 全部激活；主力手机连接 `<BT_DEVICE_NAME>` 实测蓝牙音箱放歌（A2DP Sink）与蓝牙手咪双向语音通话（HFP Client）全部通过。
   - 随时将上述两项属性设回 `false` 并开关一次蓝牙即可切回普通主机模式（不影响 IC-705 蓝牙 SPP 连接）。

6. **阶段 R1：硬件盲操 LED/震动反馈 + 户外 CPU 省电限频（`bodycam`）**：
   - 在 `src/bodycam/` 新增 `BodycamRootShell`（常驻 `su` 写入与 API 25 兼容线程超时读取）、`BodycamHardwareFeedbackController`、`BodycamCpuPowerController`、`BodycamRootPrefs` 与默认折叠的功能设置卡片 `BodycamFeatureQuickActions`。
   - 真机实测全部通过：发射中红灯常亮且**不震动**、连接待机亮蓝灯、收到信号（`rxPeak >= 300` 或蓝牙多用表 S 表）亮绿灯、意外断线/TOT/告警时红灯快闪 3 次 + 3 次震动，断开连接全灭；户外 CPU 省电三档（标准 `2.21G` / 均衡 `1.40G` / 极致 `1.04G`）写入并读回真实频率生效，频谱与语音流畅，无花屏与无裁切。
   - **与 `dsj-toolbox/` 共存透底边界**：电台 App 运行期间自动接管 `/sys/class/leds/{red,green,blue}/brightness`，工具箱此时不手动常亮三色灯；主 PTT `286` 独占归属 `IC705 remote`，`173`/`27`/`89` 侧键由两 App 明确错开归属。
7. **独立工具箱 `dsj-toolbox/` 光学、夜视与硬件节点真机实测封存（2026-12-09）**：
   - **激光辅助瞄准**：`/sys/class/leds/laser/brightness`（`255` 开 / `0` 关）真机点亮通过。
   - **红外补光 + IR-Cut 夜视滤光片**：`/sys/devices/virtual/imx291/infrared/infrared_onoff`（只写节点，`1` 开 / `0` 关；原厂记录仪另通过系统服务 `device_manager` 调用 `setCameraMode(0)`/`setInfraredBrightness(50)`/`setIRCutEnabled(true)`）与 `/sys/class/leds/ir_cut/brightness`（`255` 切换 / `0` 复位）真机联动与单控均通过。
   - **白光手电筒 / 闪光灯**：高通 `qpnp-flash-led` 两段式控制真机实测通过——开启先写 `/sys/class/leds/led:torch_0/brightness` 与 `led:torch_1/brightness` 为 `200`，再写 `/sys/class/leds/led:switch/brightness` 为 `1` 导通；关闭先写 `led:switch` 为 `0`，再将 `led:torch_0/1` 归 `0`。（实测单独写 `aw3644_torch_work`、`led:torch_0/1` 或 `torch-light0/1` 均无亮起反应。）
   - **三色指示灯**：`/sys/class/leds/{red,green,blue}/brightness` 在 `dsj-toolbox` 内改为同一时间仅亮一色的互斥写入。
   - **已排除无效节点**：`/sys/class/leds/button-backlight/brightness` 实机多次写入 `20` 均无亮起表现，已从 `dsj-toolbox` UI 移除。
   - **验证状态**：独立工程 `dsj-toolbox/`（`com.dsj.toolbox`）`:app:testDebugUnitTest` **6 passed / 0 failed / 0 skipped**，`:app:assembleDebug` `BUILD SUCCESSFUL`，真机全项点按验收通过；暂停留在独立 App 阶段，待与 `IC705 remote` 对齐后再决定整合或提交。

#### B. 后续开发方向与可选计划

- **R2（底层 `/dev/input/event1` 全局物理按键接管与组合键）**：
  - 在熄屏或任意界面下接管全部物理侧键，避免音量减/SOS 被系统抢占，支持组合键一键切功率、切波段或触发 T1–T6 语音槽位。
- **R3（主线 5C-2：通用电台蓝牙手咪与主从快捷切换）**：
  - 将机身实体 PTT（`KEYCODE_PTT(286)`）做成可配置触发器（支持 HFP 语音按键/AT 指令、厂商 BLE/SPP 协议或对讲 App 联动），并增加桌面“蓝牙主机/从机一键切换”小开关，探寻适配其他带蓝牙功能的电台作为通用蓝牙手咪。
- **R4（突破 Android 7.1.2 限制的底层双向音频桥接）**：
  - 摸底 `tinymix` / ALSA 混音与蓝牙 SCO/A2DP 音频回环路径，实现本机对讲软件/蓝牙从机语音/数字模式音频与 IC-705 Wi-Fi UDP 语音通道的双向桥接。
- **可选计划（留档）**：
  - 蓝牙 HID 键盘从机（将实体侧键/PTT 模拟为蓝牙键盘按键）。

#### C. 关键红线与已知限制

- **严禁升级 Magisk**：锁定 `25.2 (25200)`，绝不点击 Magisk App 内的 `30.6` 更新按钮（已实测高版本兼容风险，保持 `25.2` 稳定运行）。
- **严禁直接修改 `/system` 分区**：因系统开启 `dm-verity enforcing`，任何软件精简或系统级调整一律采用可逆冻结或 Magisk 无系统模块。
- **物理按键与 9008 退路**：实测【PTT + 音量减】开机进原厂 Recovery（`No command`），无物理按键直接进 9008（误触可能进入 `900E` 诊断口，拔线长按电源键 15~20 秒硬复位即可退出）；若未来异常无法开机执行 `adb reboot edl`，需用高通 9008 工程线或主板短接进入 9008 刷回 `<BACKUP_DIR>/stock_partitions/boot.img`。

## API 25 通用约束（与本机实测无关，但写代码前必须知道）

- `startForegroundService` 是 API 26 才有，25 上必须 `startService` + 尽快 `startForeground`。
- `NotificationChannel` 是 API 26 才有，25 上直接构造通知。
- `android:foregroundServiceType` 只有 API 29+ 认，manifest 里写了对 25 无副作用（29+ 必须写）。
- Android 无 root 没有全局硬按键拦截 API：只有前台 Activity、无障碍服务、厂家广播三条路。
  所以“任何界面都能按 PTT”不能承诺，UI 必须写清当前是哪条路在生效。

## 回填流程

1. 跑脚本 → 得到 `docs/dsj_hech1a1_probe_<时间戳>.md`。
2. 把该文件里的值抄进上表“实测值”列，并在本文件顶部写上“采集时间 + 证据文件名”。
3. 若与预期不符（例如 SDK 不是 25、PTT 只有单击），**先改设计再写代码**，并把结论写进
   本文件“结论”小节，不许悄悄按旧假设继续。

## 结论

（2026-11-23 阶段 5 收口终版）

1. 硬件/系统与规格一致：DSJ-HECH1A1、Android 7.1.2（API 25）、arm64-v8a、640x960@240dpi；`minSdk=25`、原生 XML 界面、主题 `windowBackground` 必须引用 `@color/...`（禁用字面量防 Adreno 506 花屏）。
2. 实体 PTT 走 `/dev/input/event1`（`matrix_keypad`），码 `250`（`.kl` `key 250 PTT`），Android 层 `KEYCODE_PTT` 实测整数 **`286`**；`event7` 已实测否决。
3. 实体 PTT 广播（`android.intent.action.KEY_EVENT`）与前台 Window `dispatchKeyEvent` 双路均到达且在 `HardwarePttDispatcher` 去重生效，Wi-Fi 亮/熄屏与蓝牙 SPP 实测发射正常（**无需无障碍服务**）；但 `#12`（15~30 分钟拔线熄屏防杀）先略过标记未完成。
4. 省电白名单引导（实测“已豁免”）与唤醒锁（`PARTIAL_WAKE_LOCK 'ic705:link_keepalive'` + `WifiLock`）已真机生效；已按用户决策放弃来电监听功能并彻底移除 `READ_PHONE_STATE`。
5. 音频当前 `STREAM_MUSIC` 走 speaker，防啸叫由 `HalfDuplexAudioEngine` 先静音清缓冲再发射完成；受主板 **FM2018 硬件麦开关**限制，**每次设备重启后须先打开一次出厂记录仪触发录音并关闭释放**（运行期记录仪持麦与本 App 互斥）。
6. 户外无外网场景实测确认：`AndroidWifiSocketBinder` 显式绑 `TRANSPORT_WIFI` 在连接 IC-705 热点（`192.168.59.1`）且开启 4G 时工作正常。

## 变更记录

- 2026-11-22 建立；同日补 `tools/dsj_probe/adb_probe.ps1` 一键采集与逐项命令；
  当时 `adb devices` 为空，故全部条目“未实测”。
- 2026-11-22 20:26 实机接入成功（序列号 `91059a3d`），静态项 #1~#6、#11、#13~#15 已填实测值，
  原始采集 `docs/dsj_hech1a1_probe_20261122-202635.md`；#7/#8 PTT 键值待按键实录。
- 2026-11-23 实机音频与断连验证：定位主板 FM2018 语音降噪芯片开关 `persist.sys.mic.modle`（`0` 为电路底噪 `3~74`，出厂记录仪 `com.xigu.uct.ui` 激活为 `2` 并持久化后恢复正常拾音；与记录仪持麦互斥）；完成 IC-705 Wi-Fi 双向语音与断连重连真机验证。
- 2026-11-23 三项专项验收回填：最新 APK 复测试麦/双向语音/防啸叫通过；重启前后 `persist.sys.mic.modle` 虽保持 `2` 但内核重启重置 FM2018 状态（SELinux 限制普通进程直访 sysfs，须开机后先开再关一次记录仪激活 `fm2018_media_mic_switch`）；IC-705 自带无外网热点（`192.168.59.10/24`）+ 4G 共存全套功能实测通过。
- 2026-11-23 阶段 5 实体 PTT 取证：`diag_ptt.txt` 实测亮屏 3 次 + 熄屏 3 次精确触发 12 次 `PhoneWindowManager.sendKeyBroadcast:5932`（`6037` DOWN / `6038` UP），熄屏期间不点亮屏幕；纠正此前误判，`ptt_socket_app`（`wifi` 用户）非对讲抢键进程，`com.xigu.uct.ui` 退出后不抢键。
- 2026-11-23 阶段 5 真机验收：省电白名单引导、唤醒锁（`PARTIAL_WAKE_LOCK 'ic705:link_keepalive'`）、亮屏与熄屏实体 PTT 发射全部验收通过；按用户决策放弃第 5 项来电打断监听功能并移除 `READ_PHONE_STATE` 权限。
- 2026-11-23 阶段 5 复核与侧键摸底：去电话权限版 APK 复测第 1~3 步通过，日志确认 `KEYCODE_PTT` 整数为 `286`（厂商广播+前台按键双路径去重实测生效），蓝牙 SPP 模式实体 PTT 通过；第 4 步 15~30 分钟拔线熄屏防杀（#12）先略过标记未完成；第 5 步采集阶段 6A 候选侧键 4 颗（`KEY_BOOKMARKS`/`KEY_CAMERA`/`KEY_VOLUMEDOWN`/`KEY_RECORD`）。
- 2026-11-24 阶段 6A 四通道实体按键真机验收通过：DSJ-HECH1A1 实测通过 3 颗可用侧键及其实际到达路径——通道 1 `KEYCODE_DVR(173)`（前台按键）、通道 2 `KEYCODE_CAMERA(27)`（前台按键）、通道 3 `KEYCODE_MEDIA_REWIND(89)`（厂商广播）；主 PTT `KEYCODE_PTT(286)` 锁定不可改绑，1~3 号通道强杀冷重启后配置完整保留，控频连发与本地接收静音正常，全程未拉起出厂录像软件 `com.xigu.uct.ui`。
- 2026-11-25 阶段 7B 执法仪版真机验收全部通过：设置页「唤起记录仪激活麦」（拉起 `com.xigu.uct.ui` 激活 FM2018 后试麦正常）与「载入推荐侧键」（`173`/`27`/`89` 冷重启保留、主界面生效、`286` 锁定）实测通过；`#12` 15~30 分钟拔线熄屏防杀长测通过（未杀进程、电台在线、`PARTIAL_WAKE_LOCK` 持有、盲按 `286` 正常收发）；零花屏、无裁切、Wi-Fi 防啸叫及蓝牙隐藏频谱/试麦回归全部通过。
- 2026-12-09 完成 DSJ-HECH1A1 光学/夜视/手电硬件节点摸底与独立工具箱 `dsj-toolbox/` 真机验收：实测确认 `laser`（`255`/`0`）、`imx291/infrared_onoff`（`1`/`0`）+ `ir_cut`（`255`/`0`）、`led:torch_0/1` + `led:switch` 两段式白光手电筒、单色互斥三色指示灯、蓝牙主从切换及侧键绑定全部通过；确认 `button-backlight` 与直写 `aw3644`/`torch-light*` 无亮起反应。当前暂停于独立 App 阶段，待与 `IC705 remote` 对齐透底后再决定整合或提交。
- 2026-12-09 设备 Root、开机自动激活 FM2018 麦与蓝牙从机改造封存：打通高通 9008（`COM12`）并完整备份 8 个原厂分区至仓库外 `<BACKUP_DIR>/stock_partitions/`；通过 QFIL 刷入 `Magisk v25.2`（64 MB 对齐镜像）一次点亮并验证 `uid=0(root)`；完成 5A（`/data/adb/service.d/99_fm2018_mic.sh` 开机自动激活 FM2018 4 节点，彻底重启后免开记录仪试麦通过）、5B（可逆禁用 3 个系统 OTA 包）与 5C-1（开启 `A2dpSinkService` + `HeadsetClientService`，主力手机连接 `<BT_DEVICE_NAME>` 蓝牙音箱与蓝牙手咪双向语音实测通过）；锁定 5C-2 通用电台蓝牙手咪（`KEYCODE_PTT(286)` 可配置触发器 + 桌面主从切换开关）及 HID/IC-705 可选计划。
- 2026-12-09 补充锁定 Root 后续扩展路线图 R1~R4（R1 指示灯震动盲操反馈与底层省电策略、R2 底层全局物理按键与组合键、R3 5C-2 通用电台蓝牙手咪与主从切换、R4 突破 7.1.2 限制的底层双向音频桥接；蓝牙 HID 键盘留档可选）并封存。
- 2026-12-09 阶段 R1（`bodycam` 硬件盲操 LED/震动反馈 + 户外 CPU 省电限频）编码、5 模块离线全量回归（`--rerun-tasks --offline`）及 DSJ-HECH1A1 真机实测全部通过（兼容 API 25 Root Shell、发射红不震/待机蓝/收信绿/异常红闪3次+3震、CPU 三档读回生效、默认折叠无花屏），同步记录与 `dsj-toolbox/` 共存透底边界。
- 2026-12-09 阶段 R2（`bodycam` 底层 `/dev/input/event1` 全局物理按键与录键式 Fn 组合键）编码、5 模块离线全量回归（`--rerun-tasks --offline`）及 DSJ-HECH1A1 真机前后台/熄屏验收全部通过（动态内核映射自动关联 `KEYCODE_MEDIA_RECORD(130)`/`KEYCODE_SOS(284)`/`173`/`27`/`89`，线程局部旁路防递归 + 150ms 三路去重单次触发，主 PTT `286` 共存正常，0 崩溃）。
- 2026-12-09 阶段 R4.1（`bodycam` 只通过蓝牙 HFP + SPP 实现控制与双向语音手动验证）真机打通：实测 `BluetoothHeadsetClient(16)` `connect(IC-705)` + `connectAudio()` 成功与蓝牙 SPP 并存（`mAudioState=2`，8kHz，`hfp-sco` 4 项混音全 `On`），DSJ 喇叭收音及按实体 PTT `286` 上行调制语音被电台成功接收；同时锁定两条硬件边界：① HFP SCO 拉起后系统将 `tinymix 27 (ADC1 Volume)` 归 `0` 且 `fm2018_main_mic_switch`/`hec_main_mic_switch` 为 `0`，需恢复 `tinymix 27=4` 与对应 FM2018 主麦开关为 `1`；② 蓝牙 SPP CI-V 触发 PTT 时，IC-705 `SET > Connectors > MOD Input > DATA OFF MOD` 需设为 `BT` 或 `MIC,BT`。
- 2026-12-09 阶段 R4.2（`bodycam` 蓝牙 HFP 自动联动与上行麦延时读回修复）真机验收通过：蓝牙连台后自动建链并拉起 SCO、`mAudioState=2` 后延时 300ms 写 `tinymix 27=4` 与 FM2018 主麦开关并读回校验通过、断开/切 Wi-Fi/`onTaskRemoved` 自动释放 SCO、Wi-Fi 回归正常且小屏无花屏无裁切。
- 2026-12-09 阶段 R4.3（IC-705 `DATA OFF MOD` 真机锁定与自动切换编码）更新：实机核实 IC-705 `DATA OFF MOD` 无 `BT` 选项，仅有 `MIC (00)`、`USB (01)`、`MIC,USB (02)`、`WLAN (03)`；经只读探针 `probe_1a05_readonly.py` 实测锁定 `0x1A 0x05 01 18`（`WLAN=01 18 03`、`MIC,USB=01 18 02`，`changed_count=1`），并与官方 CI-V 手册 `A7560-8EX-6` 一致，蓝牙 HFP 发话需设为 `MIC,USB (02)`。已完成 `core-protocol` 编解码校验、`RadioSessionCoordinator` 断开前置钩子与 `bodycam` 自动切换/恢复逻辑的编码、5 模块离线全量回归及打包，**待真机复测验收**。
