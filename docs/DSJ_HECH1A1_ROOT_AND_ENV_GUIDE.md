# DSJ-HECH1A1（和成视讯 4G 执法记录仪）Root 与底层环境配置复现指南

> **文档说明**：本指南基于 **DSJ-HECH1A1** 真机实测记录整理，覆盖 **9008 救砖底包只读备份 → Magisk v25.2 无系统 Root → 开机自启 FM2018 硬件麦（5A）→ 可逆禁用原厂 OTA（5B）→ 开启蓝牙音箱/手咪从机服务（5C-1）** 完整流程。  
> **脱敏说明**：文中所有设备序列号、本地路径与蓝牙设备名均已替换为通用占位符（如 `<BACKUP_DIR>`、`<DEVICE_BT_NAME>`、`COMx`），可直接用于对外分享与跨机复现。

---

## 目录

1. [适用机型与前置说明](#1-适用机型与前置说明)
2. [PC 端环境与工具清单](#2-pc-端环境与工具清单)
3. [第一步：进入 9008 模式并只读备份 8 个原厂分区（救砖底包）](#3-第一步进入-9008-模式并只读备份-8-个原厂分区救砖底包)
4. [第二步：提取修补 boot 镜像、64MB 对齐与刷入 Root](#4-第二步提取修补-boot-镜像64mb-对齐与刷入-root)
5. [第三步：Root 后底层环境配置（5A / 5B / 5C-1 一键复现）](#5-第三步root-后底层环境配置5a--5b--5c-1-一键复现)
6. [（可选）第四步：开关机画面、声音与第一屏 Splash 定制](#6-可选第四步开关机画面声音与第一屏-splash-定制)
7. [救砖回退与常见坑位排障](#7-救砖回退与常见坑位排障)
8. [给 AI Agent 协助操作的使用说明（人机协作约束与提示词模板）](#8-给-ai-agent-协助操作的使用说明人机协作约束与提示词模板)

---

## 1. 适用机型与前置说明

### 1.1 目标硬件与系统基线

动手前请先用 `adb shell getprop` 核对目标设备是否与以下实测基线一致（不同批次固件或主板硬件请先完整备份再评估）：

| 项目 | 实测基线值 | 核对命令 |
| :--- | :--- | :--- |
| 机型 / 品牌 / 厂商 | `DSJ-HECH1A1` / `DSJ-HECH1A1` / `DSJ-HECH1A1` | `adb shell getprop ro.product.model` |
| 芯片平台 / 设备代号 | 高通 `MSM8953`（标准 QRD eMMC） / `msm8953_64_c350` | `adb shell getprop ro.product.device` |
| CPU 架构（ABI） | `arm64-v8a` | `adb shell getprop ro.product.cpu.abi` |
| Android 版本 / API | `7.1.2` / API `25` | `adb shell getprop ro.build.version.release`、`ro.build.version.sdk` |
| 实测 ROM 指纹 | `Android/msm8953_64_c350/msm8953_64_c350:7.1.2/N2G47H/server11191655:user/release-keys` | `adb shell getprop ro.build.fingerprint` |
| 屏幕分辨率 / 密度 | `640x960` / `240 dpi`（hdpi） | `adb shell wm size`、`adb shell wm density` |
| 启动安全状态 | `ro.boot.verifiedbootstate=orange`、`secure: no`（无硬件签名锁） | `adb shell getprop ro.boot.verifiedbootstate` |
| 分区安全机制 | `/system` 挂在 `dm-0`（**`dm-verity enforcing`**）；`/data` 挂在 `dm-1`（**强制加密**） | `adb shell mount` |
| Fastboot 限制 | 精简版 Fastboot **禁用** `flash` / `boot` / `reboot` / `oem edl` | — |

> 因为原厂精简版 Fastboot 禁用了刷写与重启指令，本机 **不能** 通过 Fastboot 刷入镜像，全程采用 **高通 9008（EDL）+ QFIL** 通道完成只读备份与刷机。

### 1.2 高危红线前置警告（操作前必读）

> [!CAUTION]
> 以下三条为实机验证后的绝对红线，违反可能导致变砖、无法开机或数据丢失：
>
> 1. **严禁升级 Magisk**：本机锁定官方 **`Magisk v25.2 (25200)`**。安装完成后，**绝不点击** Magisk App 内弹出的任何高版本更新提示（如 `30.6` 更新按钮），高版本在 Android 7.1.2 老内核上已实测存在兼容风险。
> 2. **严禁直接修改 `/system` 分区**：`/system` 开启了 `dm-verity enforcing`，任何挂载读写并删改 `/system` 文件的行为都会破坏校验导致不开机。所有软件精简或系统调整，一律使用 `pm disable-user` 可逆冻结或 Magisk 无系统脚本/模块实现。
> 3. **必须先只读备份 8 个原厂分区再刷机**：未完成全部 8 个关键原厂分区的备份与哈希校验前，严禁向设备写入任何修补镜像。

---

## 2. PC 端环境与工具清单

以下工具与文件均为本流程必需的 **外部依赖**（不包含在代码仓库内），请提前在 Windows PC 上准备完毕：

| 序号 | 名称 | 版本 / 文件名要求 | 获取链接与准备说明 |
| :--- | :--- | :--- | :--- |
| 1 | **Android Platform-Tools（ADB）** | `adb.exe`（实测 `1.0.41` 或更新版） | 官方发布页：https://developer.android.com/tools/releases/platform-tools<br>Windows 官方直链：https://dl.google.com/android/repository/platform-tools-latest-windows.zip<br>解压后加入环境变量或用绝对路径执行；设备需提前开启「USB 调试」并点击「允许」。 |
| 2 | **高通 9008 USB 驱动** | `Qualcomm HS-USB QDLoader 9008` 驱动 | 高通未提供公开免登录直链；可在 [XDA Forums](https://xdaforums.com/) 搜索 `Qualcomm HS-USB QDLoader 9008 Driver` 获取签名版驱动安装包，或参考开源项目 [bkerler/edl](https://github.com/bkerler/edl) 的 Windows 驱动指引。安装后设备进 9008 时，设备管理器「端口 (COM 和 LPT)」中应出现 `Qualcomm HS-USB QDLoader 9008 (COMx)`。 |
| 3 | **QFIL 刷机工具** | 实测版本 **`QFIL 2.0.3.5`** | 高通官方仅面向合作伙伴开放 QPST；社区归档可在 https://qfiltool.com/ 查找 `Qualcomm_Flash_Image_Loader_v2.0.3.5.zip`，或在 XDA Forums 下载包含 QFIL 2.0.3.5 的 QPST 套件。 |
| 4 | **MSM8953 Firehose 引导文件** | **`prog_emmc_firehose_8953_ddr.mbn`** | 开源社区 Firehose 归档参考：<br>- https://github.com/OneLabsTools/Programmers<br>- https://github.com/haplik/Firehose-Finder<br>- https://github.com/thantoeaungat/firehose<br>对应高通 MSM8953（eMMC + DDR）平台（本机无硬件签名锁，`secure: no`）。 |
| 5 | **Magisk 安装包（锁定版本）** | **`Magisk v25.2`（版本码 `25200`）**，如 `Magisk-v25.2.apk` | 官方 GitHub Release：https://github.com/topjohnwu/Magisk/releases/tag/v25.2<br>下载该页面的 `Magisk-v25.2.apk`，安装前务必核对版本码为 `25200`，**严禁使用更高版本**。 |

> [!TIP]
> **第三方镜像安全提示**：第 2、3、4 项来自高通社区归档而非 Google/GitHub 官方二进制发布页，下载后请先查杀病毒，避免点击第三方站点广告下载按钮；第 4 项 Loader 放到 QFIL 后，必须先通过 `Partition Manager` 只读加载本机原厂 GPT 表验证兼容性，确认能正常列出分区后再进行备份与刷写。

### 建议的本地工作与备份目录结构

建议在 PC 本地非系统盘新建独立目录（下文统一用 `<BACKUP_DIR>` 表示，例如 `D:\dsj_root_backup`，**不要放在代码仓库目录内**），并额外异地留存一份底包：

```text
<BACKUP_DIR>\
├── tools\
│   ├── prog_emmc_firehose_8953_ddr.mbn     # MSM8953 9008 引导文件
│   └── Magisk-v25.2.apk                    # 锁定版本 Magisk v25.2 (25200)
├── stock_partitions\                       # 第一步只读备份的原厂 8 分区救砖底包
│   ├── boot.img                            # 完整 64 MB (67,108,864 字节)
│   ├── recovery.img
│   ├── aboot.img
│   ├── modem.img
│   ├── modemst1.img
│   ├── modemst2.img
│   ├── fsg.img
│   ├── persist.img
│   ├── gpt_backup\                         # 原厂 GPT 分区表留档
│   └── sha256sums.txt                      # 原厂 8 分区 SHA-256 校验清单
└── patched\                                # 第二步修补与 64MB 对齐产物
    ├── magisk_patched-25200.img
    └── boot_magisk_v25.2_64mb.img
```

---

## 3. 第一步：进入 9008 模式并只读备份 8 个原厂分区（救砖底包）

### 3.1 进入高通 9008（EDL）模式

1. 执法记录仪正常开机，通过数据线连接 PC（建议使用带数据传输功能的稳定 USB 线直连主板后置 USB 口）。
2. 在 PC 终端确认 ADB 已连通，然后下发命令重启至 EDL（9008）模式：

```powershell
adb devices
adb reboot edl
```

3. 执行后设备屏幕会彻底熄灭（黑屏无提示属正常现象）。打开 Windows **设备管理器 → 端口 (COM 和 LPT)**，确认出现：
   `Qualcomm HS-USB QDLoader 9008 (COMx)`（例如 `COM12`，实际端口号因电脑而异）。

> [!NOTE]
> **物理按键怪癖与 900E 诊断口排障（实机已验证）**：
> - **【PTT + 音量减】开机**：进入原厂 Recovery（屏幕显示 `No command`），**不能**用此组合进 9008。
> - **无物理按键直进 9008**：本机未发现可直接进 9008 的物理组合键；正常状态下统一用 `adb reboot edl`。若未来异常不开机无法使用 ADB，需通过高通 9008 工程线或拆机短接主板测试点进入。
> - **误入 `900E` 诊断口**：若设备管理器识别为 `Qualcomm HS-USB Diagnostics 900E`（而非 `9008`），**拔掉 USB 线，长按电源键 15~20 秒强制硬复位**即可退出并重新开机。

### 3.2 使用 QFIL 只读备份全部 8 个关键原厂分区

1. 打开 **`QFIL 2.0.3.5`**，按以下顺序配置（**切勿点击主界面的 `Download` 按钮**）：
   - 顶部端口栏点击 `Select Port...` → 选中 `Qualcomm HS-USB QDLoader 9008 (COMx)` → `OK`；
   - `Select Build Type` 选择 **`Flat Build`**；
   - `Select Programmer` 点击 `Browse...` → 选择 `<BACKUP_DIR>\tools\prog_emmc_firehose_8953_ddr.mbn`；
   - 右下角 `Storage Type` 确认为 **`eMMC`**。
2. 点击顶部菜单栏 **`Tools` → `Partition Manager`**（弹出确认框点 `OK`），等待 QFIL 加载并显示本机原厂 GPT 分区表。
   - **建议**：在 `Partition Manager` 窗口中先截图或导出原厂 GPT 分区表信息留档至 `<BACKUP_DIR>\stock_partitions\gpt_backup\`（不同批次设备分区 LBA 起始扇区可能不同，始终以本机实时读出的 GPT 表为准）。
3. 在分区列表中依次选中以下 **8 个关键原厂分区**，每次右键点击 **`Manage Partition Data`** → 点击 **`Read Data...`**（**严禁误点 `Erase` 或 `Load Image...`**）：

| 序号 | 分区名 | 作用说明 | 备注 |
| :--- | :--- | :--- | :--- |
| 1 | `boot` | 内核与 ramdisk（Root 修补与救砖核心） | 实测完整大小 **`67,108,864` 字节**（64 MB = `131,072` 扇区） |
| 2 | `recovery` | 原厂恢复分区 | 救砖留档 |
| 3 | `aboot` | Android Bootloader（LK） | 底层引导留档 |
| 4 | `modem` | 蜂窝基带固件 | 基带恢复留档 |
| 5 | `modemst1` | 射频 / IMEI 校准数据分区 1 | **极重要，丢失不可逆** |
| 6 | `modemst2` | 射频 / IMEI 校准数据分区 2 | **极重要，丢失不可逆** |
| 7 | `fsg` | 基带黄金校准备份 | 与 `modemst1/2` 配套留档 |
| 8 | `persist` | Wi-Fi / 蓝牙 MAC、传感器持久化分区 | 设备唯一校准数据留档 |

4. QFIL 日志窗口会打印每次 `Read Data` 导出的文件路径（默认位于 `%APPDATA%\Qualcomm\QFIL\COMPORT_<N>\ReadData_eMMC_...bin`）。每读完一个分区，立即将其复制/重命名并归档到 `<BACKUP_DIR>\stock_partitions\`（如 `boot.img`、`recovery.img`、`aboot.img`、`modem.img`、`modemst1.img`、`modemst2.img`、`fsg.img`、`persist.img`）。
5. 全部 8 个分区备份完成后，点击 `Close` 关闭 Partition Manager，拔掉 USB 线并长按电源键重启设备进入正常系统。

### 3.3 备份完整性校验

在 Windows PowerShell 中检查 8 个文件均存在且非空，核对 `boot.img` 精确大小为 `67,108,864` 字节，并生成 `sha256sums.txt` 永久留档：

```powershell
Set-Location "<BACKUP_DIR>\stock_partitions"

# 1. 检查 8 个原厂分区文件大小（重点核对 boot.img = 67108864）
Get-ChildItem *.img | Select-Object Name, Length | Format-Table -AutoSize

# 2. 生成 SHA-256 校验清单
Get-FileHash -Algorithm SHA256 *.img |
    ForEach-Object { "$($_.Hash)  $((Split-Path $_.Path -Leaf))" } |
    Out-File -Encoding UTF8 sha256sums.txt

Get-Content sha256sums.txt
```

确认 8 个分区全部在清单中且 `boot.img` 恰好为 `67108864` 字节后，将整个 `<BACKUP_DIR>\stock_partitions\` 额外拷贝一份到移动硬盘或网盘作为救砖保险。

---

## 4. 第二步：提取修补 boot 镜像、64MB 对齐与刷入 Root

### 4.1 使用 Magisk v25.2 修补原厂 `boot.img`

1. 设备正常开机并连接 ADB，安装锁定版本的 `Magisk v25.2 (25200)` APK，并将原厂 `boot.img` 推送至设备存储：

```powershell
adb install "<BACKUP_DIR>\tools\Magisk-v25.2.apk"
adb push "<BACKUP_DIR>\stock_partitions\boot.img" /sdcard/Download/boot.img
```

2. 在执法记录仪上打开 **Magisk** App（**忽略并严禁点击任何新版本更新提示**）：
   - 核对底部或首页「选项」勾选状态：
     - **保留强制加密（Keep force encryption）**：保持勾选；
     - **保留 AVB 2.0/dm-verity（Keep AVB 2.0/dm-verity）**：保持勾选；
   - 点击「Magisk」栏右侧的 **安装** → 选择 **选择并修补一个文件** → 选中 `/sdcard/Download/boot.img` → 点击 **开始**；
   - 等待日志显示 `All done!`，记下输出文件名（格式为 `/sdcard/Download/magisk_patched-25200_xxxxx.img`）。
3. 将修补后的镜像拉回 PC 端 `<BACKUP_DIR>\patched\`（将 `xxxxx` 替换为实际随机后缀）：

```powershell
adb shell ls -l /sdcard/Download/magisk_patched-25200_*.img
adb pull /sdcard/Download/magisk_patched-25200_xxxxx.img "<BACKUP_DIR>\patched\magisk_patched-25200.img"
```

### 4.2 关键步骤：尾部补零对齐至完整 64MB

Magisk 修补输出的镜像通常会小于原厂 `boot` 分区完整容量（64 MB）。通过 QFIL 9008 写回分区前，必须将修补镜像**尾部补零（`0x00`）对齐至完整的 `67,108,864` 字节（64 MB = `131,072` 扇区 × 512 字节）**，避免分区尾部残留旧数据或扇区边界不对齐。

在 Windows PowerShell 中执行以下精确对齐脚本：

```powershell
$src = "<BACKUP_DIR>\patched\magisk_patched-25200.img"
$dst = "<BACKUP_DIR>\patched\boot_magisk_v25.2_64mb.img"
$targetSize = 67108864  # 64 MB = 131,072 扇区 * 512 字节

$bytes = [System.IO.File]::ReadAllBytes($src)
if ($bytes.Length -gt $targetSize) {
    throw "修补镜像体积 ($($bytes.Length) 字节) 超过 64 MB ($targetSize 字节)，已中止！"
}

$padded = New-Object byte[] $targetSize
[Array]::Copy($bytes, 0, $padded, 0, $bytes.Length)
[System.IO.File]::WriteAllBytes($dst, $padded)

Write-Host "源镜像大小: $($bytes.Length) 字节"
Write-Host "对齐后大小: $((Get-Item $dst).Length) 字节 (预期: 67108864)"
```

> 核对输出 `对齐后大小: 67108864` 后再继续下一步。

### 4.3 通过 9008 刷入修补后的 `boot` 镜像

1. 执行 `adb reboot edl` 让设备重新进入 9008 模式，在设备管理器确认 `Qualcomm HS-USB QDLoader 9008 (COMx)` 出现。
2. 打开 **`QFIL 2.0.3.5`**，按 3.2 节相同参数配置（端口 `9008 (COMx)`、`Flat Build`、`prog_emmc_firehose_8953_ddr.mbn`、`eMMC`）。
3. 点击 `Tools` → `Partition Manager`，找到并选中 **`boot`** 分区（**务必反复核对名称是 `boot`，切勿选错其他分区**）。
4. 右键 `Manage Partition Data` → 点击 **`Load Image...`** → 选择 `<BACKUP_DIR>\patched\boot_magisk_v25.2_64mb.img`。
5. 等待 QFIL 日志提示写入成功（`Finish Send Image` / `Download Succeed`）后，关闭 `Partition Manager`，拔掉 USB 数据线，长按电源键开机。

### 4.4 开机后标准 Root 验收

设备一次点亮进入桌面（原有数据、Wi-Fi、蓝牙不受影响），插上数据线执行以下三条标准验收命令：

```powershell
adb shell su -c id
adb shell su -c "magisk -v"
adb shell getenforce
```

> 首次执行 `adb shell su -c id` 时，请在执法记录仪屏幕弹出的 Magisk 超级用户授权框中点击 **允许**。

**预期实测输出**：

| 验收命令 | 预期输出 | 说明 |
| :--- | :--- | :--- |
| `adb shell su -c id` | `uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0` | 成功获取 Magisk Root 权限 |
| `adb shell su -c "magisk -v"` | `25.2:MAGISK:R` | 确认锁定在 `Magisk v25.2` |
| `adb shell getenforce` | `Enforcing` | SELinux 保持强制模式，系统完整性未破坏 |

---

## 5. 第三步：Root 后底层环境配置（5A / 5B / 5C-1 一键复现）

以下三项配置均**不修改 `/system` 分区**，完全基于 Magisk 无系统启动脚本、`pm disable-user` 与持久化系统属性实现，随时可逆。

### 5.1 阶段 5A：开机自启 FM2018 硬件麦克风

#### 背景与原理
DSJ-HECH1A1 主板音频 HAL（`/system/lib/hw/audio.primary.msm8953.so`）带有 FM2018 硬件降噪/麦克风开关节点。未 Root 时，虽然 `persist.sys.mic.modle=2` 会持久化，但每次设备彻底重启后内核会重置 FM2018 硬件开关，导致第三方 App 仅采到 `3~74` 的电路底噪（需每次开机手动打开一次出厂记录仪 `com.xigu.uct.ui` 触发录音再退出）。

真机实测对比激活前后，以下 **4 个 sysfs 节点** 均由 `0 → 1`：
- `/sys/class/fm2018/function/fm2018_vdd`
- `/sys/class/fm2018/function/fm2018_reset`
- `/sys/class/fm2018/function/fm2018_mic_gpio_switch`
- `/sys/class/fm2018/function/fm2018_media_mic_switch`

#### 部署 `/data/adb/service.d/99_fm2018_mic.sh`

> [!NOTE]
> 以下脚本基于仓库已核实的脚本路径（`/data/adb/service.d/99_fm2018_mic.sh`）、权限（`chmod 755`）与上述 4 个实测 `0 → 1` sysfs 节点编写；仓库内未单独归档设备端原始脚本全文（如需与你当前实机逐行核对，可运行 `adb shell su -c "cat /data/adb/service.d/99_fm2018_mic.sh"` 导出比对）。

**脚本内容**（务必使用 **LF (`\n`)** 换行符，严禁使用 Windows CRLF）：

```sh
#!/system/bin/sh
# 阶段 5A：DSJ-HECH1A1 开机自动激活 FM2018 硬件麦克风（Magisk service.d）

# 等待系统开机完成
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 1
done
sleep 3

FM_DIR="/sys/class/fm2018/function"
for node in fm2018_vdd fm2018_reset fm2018_mic_gpio_switch fm2018_media_mic_switch; do
    if [ -e "${FM_DIR}/${node}" ]; then
        echo 1 > "${FM_DIR}/${node}"
    fi
done
```

**一键推送、设置权限（`chmod 755`）与防 CRLF 清理命令**：

在 PC 端 PowerShell 执行（直接通过 `adb` 写入 LF 换行版本，避免 Windows 换行符踩坑）：

```powershell
$script = @'
#!/system/bin/sh
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 1
done
sleep 3

FM_DIR="/sys/class/fm2018/function"
for node in fm2018_vdd fm2018_reset fm2018_mic_gpio_switch fm2018_media_mic_switch; do
    if [ -e "${FM_DIR}/${node}" ]; then
        echo 1 > "${FM_DIR}/${node}"
    fi
done
'@ -replace "`r`n", "`n"

[System.IO.File]::WriteAllText("$env:TEMP\99_fm2018_mic.sh", $script, (New-Object System.Text.UTF8Encoding($false)))

adb push "$env:TEMP\99_fm2018_mic.sh" /data/local/tmp/99_fm2018_mic.sh
adb shell su -c "mkdir -p /data/adb/service.d && cp /data/local/tmp/99_fm2018_mic.sh /data/adb/service.d/99_fm2018_mic.sh && chmod 755 /data/adb/service.d/99_fm2018_mic.sh && rm -f /data/local/tmp/99_fm2018_mic.sh"
adb shell su -c "ls -l /data/adb/service.d/99_fm2018_mic.sh"
```

#### 冷重启验收方法

1. 执行彻底重启：
   ```powershell
   adb reboot
   ```
2. 等待设备完全开机进入桌面（约等待 5~10 秒让 `service.d` 脚本跑完），**不要打开出厂记录仪**，运行命令检查 4 个节点状态：
   ```powershell
   adb shell su -c 'for n in fm2018_vdd fm2018_reset fm2018_mic_gpio_switch fm2018_media_mic_switch; do echo $n=$(cat /sys/class/fm2018/function/$n); done'
   ```
   预期 4 个节点全部输出 **`1`**。
3. 直接打开录音 App 或 `IC705 remote` 点击试麦，能够直接拾取正常人声（不再是接近 0 的本底电路噪），即验收通过。

> [!WARNING]
> **与出厂记录仪持麦互斥提示**：部署 5A 后虽不再需要开机手动拉起出厂记录仪（`com.xigu.uct.ui`），但运行期间 Android 麦克风仍为互斥资源——若出厂记录仪在前台或后台处于录音/持麦状态，其他 App 调用 `AudioRecord.startRecording()` 会因麦克风被占而失败，必须退出出厂记录仪释放麦克风后再使用。

---

### 5.2 阶段 5B：可逆禁用原厂 OTA 升级

为防止原厂 OTA 自动拉取升级包破坏 Root 或触发 `dm-verity` 异常，使用 `pm disable-user --user 0` 可逆冻结以下 **3 个原厂 OTA 系统包**（不触碰 `/system`，不改动其他出厂软件）：

**禁用命令**：

```powershell
adb shell pm disable-user --user 0 com.ptyt.systemupdate
adb shell pm disable-user --user 0 com.adups.fota.sysoper
adb shell pm disable-user --user 0 com.qrd.omadownload
```

**验收命令**：

```powershell
adb shell pm list packages -d
```

预期输出中包含上述 3 个包名：`package:com.ptyt.systemupdate`、`package:com.adups.fota.sysoper`、`package:com.qrd.omadownload`。

**日后恢复命令（完全可逆）**：

```powershell
adb shell pm enable com.ptyt.systemupdate
adb shell pm enable com.adups.fota.sysoper
adb shell pm enable com.qrd.omadownload
```

---

### 5.3 阶段 5C-1：开启蓝牙音箱（A2DP Sink）与蓝牙手咪（HFP Client）从机服务

#### 底层核实依据
实机逆向与系统核查已确认：
- 原厂 `/system/app/Bluetooth/Bluetooth.apk` 已内置 `A2dpSinkService` 与 `HeadsetClientService`；
- `/etc/audio_policy.conf` 已包含 `AUDIO_DEVICE_IN_BLUETOOTH_A2DP`；
- 底层 `bluetooth.default.so` 原生支持持久化属性动态开关 `persist.service.bt.a2dp.sink`。

因此 **无需刷入额外 Magisk 模块或修改 `/system` 叠加层**，仅通过 Root 写入两条持久化系统属性并重启蓝牙即可激活从机服务。

#### 开启命令

```powershell
adb shell su -c "setprop persist.service.bt.a2dp.sink true"
adb shell su -c "setprop persist.service.bt.hfp.client true"
```

写入完成后，**重启一次蓝牙**（推荐在执法记录仪「设置 → 蓝牙」手动关闭再打开，或直接 `adb reboot` 重启设备使蓝牙服务重新初始化）。

#### `dumpsys` 与实机功能验收

1. 核对属性已持久化生效：
   ```powershell
   adb shell getprop persist.service.bt.a2dp.sink
   adb shell getprop persist.service.bt.hfp.client
   ```
   预期两条均返回 **`true`**。

2. 检查系统蓝牙从机服务已全部拉起：
   ```powershell
   adb shell dumpsys bluetooth_manager | findstr /i "A2dpSinkService HeadsetClientService AvrcpControllerService"
   ```
   预期输出中 **`A2dpSinkService`**、**`HeadsetClientService`** 与 **`AvrcpControllerService`** 均已激活。

3. **实机联动测试**：用手机蓝牙搜索并配对执法记录仪蓝牙名（`<DEVICE_BT_NAME>`），测试手机播放音乐经记录仪喇叭外放（A2DP Sink），以及通过记录仪进行蓝牙双向语音通话（HFP Client）。

#### 随时切回普通蓝牙主机模式（完全可逆）

如需切回普通蓝牙主机模式（注意：开启从机属性本身实测不影响 IC-705 蓝牙 SPP 连接，但若需还原原厂主机状态可随时执行）：

```powershell
adb shell su -c "setprop persist.service.bt.a2dp.sink false"
adb shell su -c "setprop persist.service.bt.hfp.client false"
```

执行后在设备设置中开关一次蓝牙即可切回主机模式。

---

## 6. （可选）第四步：开关机画面、声音与第一屏 Splash 定制

本章节用于在 **不挂载读写、不改动 `/system` 分区（保持 `dm-verity enforcing` 完好）** 的前提下，完整替换 **开机第一屏 Logo（`splash`）、开机第二屏动画、开机声音、关机动画**，以及 **静音/替换关机声音**。

> [!NOTE]
> 下文涉及的本地素材转换、打包与校验工作目录统一记为 `<WORK_DIR>`（置于仓库外部）；原厂分区与底包备份统一存放在 `<BACKUP_DIR>\stock_partitions\`。

### 6.1 原厂媒体规格与打包硬约束（真机实测基线）

| 项目 | 载体 / 路径 | 负责进程 | 实测硬性规格 |
| :--- | :--- | :--- | :--- |
| **屏幕参数** | 物理屏 | `SurfaceFlinger` / LK | **`640 x 960`**（`240 dpi`），正向竖屏，原厂帧率 **`15 fps`**。 |
| **开机第二屏动画** | `/oem/media/bootanimation.zip`<br>（优先于 `/system/media/`） | `/system/bin/bootanimation` | 1. 必须 **`ZIP_STORED`（零压缩仅存储）**；<br>2. 包内显式包含 `part0/`、`part1/` 目录条目；<br>3. `desc.txt` 须为 **Unix `LF` 换行且末行带空行 `\n`**（例：`640 960 15\np 1 0 part0\np 0 0 part1\n`）；<br>4. 帧图片须为 `640x960`、8-bit `24-bit RGB` 非隔行 PNG。 |
| **开机声音** | 内嵌于 `bootanimation.zip` 的 **`part0/audio.wav`** | `/system/bin/bootanimation`<br>（内置 OpenSL ES） | 1. **无外部独立开机音文件**，须内嵌在 `part0/audio.wav`（`part1/` 禁止放音频，否则循环重播）；<br>2. 编码须为标准 RIFF/WAVE **`44100 Hz` / `16-bit 整数 PCM` / 双声道**（不支持 MP3/OGG 或 `32-bit IEEE_FLOAT` WAV）；<br>3. **验收注意**：桌面态执行 `start bootanim` 本身会抑制发声（仅创建 `audioplay` 队列而不触发 `playClip`），**必须冷重启真机验收开机声音**。 |
| **关机动画** | `/system/media/shutdownanimation.zip`<br>（Magisk 模块挂载） | `/system/bin/poweroffhandler` | **`ZIP_STORED`（零压缩）**，`640x960` 24-bit RGB PNG，显式 `part0/`、`part1/` 目录条目与 `LF` 结尾 `desc.txt`。 |
| **关机声音** | `/system/media/shutdown.wav`<br>（Magisk 模块挂载） | `/system/bin/poweroffhandler`<br>（调用 `MediaPlayer`） | 原厂为 `16000 Hz` / 双声道 / `32-bit IEEE_FLOAT`（`0.973s`）；标准 `16-bit PCM` 双声道 WAV 同样兼容。 |

---

### 6.2 开机第二屏与开机音（`/oem` 分区方案绕过 FDE 时序）

#### 为什么不能只靠 Magisk 模块替换开机第二屏
实机开机日志测得：本机 `/data` 开启 FDE 全盘加密，解密与 Magisk `post-fs-data` 挂载模块发生在 **`~15.76s`**，而 `init` 在 **`~11.79s`** 就已提前拉起 `bootanim` 并打开了原厂 `/system/media/bootanimation.zip` 的文件句柄，导致 Magisk 模块来不及接管开机动画（仅对后期的关机动画有效）。

同时实机核查确认：
- `/dev/block/bootdevice/by-name/oem`（`/dev/block/mmcblk0p30`，`256 MB`）原厂为 **100% 全零空置分区**；
- `/fstab.qcom` 中不含 `oem`（**无 `verify` / `dm-verity` 标志**）；
- `/init.target.rc` 在极早期 `on fs` 阶段（**`~9.77s`**，早于 `bootanim`）挂载 `/oem`（`mount ext4 /dev/block/bootdevice/by-name/oem /oem ro nosuid nodev barrier=1`），且 `/system/bin/bootanimation` 优先读取 `/oem/media/bootanimation.zip`。

#### 复现步骤

1. **只读前置核查（必须确认无 `verify` 且分区为空置）**：
   ```powershell
   adb shell su -c "ls -la /dev/block/bootdevice/by-name/oem"
   adb shell su -c "grep -i 'oem' /fstab* /init.target.rc"
   adb shell su -c "/data/adb/magisk/busybox tr -d '\000' < /dev/block/mmcblk0p30 | /data/adb/magisk/busybox wc -c"
   ```
   预期确认：`by-name/oem -> /dev/block/mmcblk0p30`、`fstab` 无 `oem` 校验项、`tr -d '\000'` 输出为 **`0`**（全零空置）。

2. **准备暂存目录并直接使用 `make_ext4fs` 注入 SELinux 上下文写入 `mmcblk0p30`**：
   > [!IMPORTANT]
   > 在 SELinux `Enforcing` 下，挂载空 `ext4` 后再对 `/oem` 运行 `restorecon` 会报 `Permission denied`。必须使用 `/system/bin/make_ext4fs -S /file_contexts.bin -a oem` 在制作文件系统时将 `u:object_r:oemfs:s0` 安全上下文直接写入镜像。

   将已按 6.1 节规格打好的新动画包 `<WORK_DIR>\bootanimation.zip` 推送至 `/data/local/tmp/bootanimation.zip` 后，在 Root Shell 中执行：
   ```sh
   set -e
   umount /oem 2>/dev/null || true
   rm -rf /data/local/tmp/oem_root
   mkdir -p /data/local/tmp/oem_root/media
   cp /data/local/tmp/bootanimation.zip /data/local/tmp/oem_root/media/bootanimation.zip
   chmod 0755 /data/local/tmp/oem_root /data/local/tmp/oem_root/media
   chmod 0644 /data/local/tmp/oem_root/media/bootanimation.zip

   /system/bin/make_ext4fs -S /file_contexts.bin -a oem -l 268435456 /dev/block/mmcblk0p30 /data/local/tmp/oem_root

   mount -t ext4 -o ro /dev/block/mmcblk0p30 /oem
   ls -laZ /oem /oem/media
   sync
   umount /oem
   /system/bin/e2fsck -fn /dev/block/mmcblk0p30
   rm -rf /data/local/tmp/oem_root /data/local/tmp/bootanimation.zip
   ```
   确认 `ls -laZ` 中 `/oem`、`/oem/media` 与 `/oem/media/bootanimation.zip` 标签均为 `u:object_r:oemfs:s0`，且 `e2fsck -fn` 零报错。

3. **冷重启验收**：配合 Magisk 模块 `system.prop` 写入 `persist.sys.bootanim.play_sound=1`，执行 `adb reboot` 冷重启，确认**开机第二屏新画面与开机新声音**同步生效。

---

### 6.3 关机画面与取消关机音（Magisk v25.2 无系统模块）

1. **模块结构（严禁直接写入 `/system`）**：
   在 `<WORK_DIR>\DSJ_HECH1A1_BootMedia_Magisk_v25.2.zip` 中按 Magisk v25.2 标准布局打包：
   - `module.prop`、`customize.sh`（核对 `DSJ-HECH1A1 / msm8953_64_c350`，并对 `$MODPATH/system` 执行 `set_perm_recursive ... 0755 0644 u:object_r:system_file:s0`）；
   - `system.prop`：写入 `persist.sys.bootanim.play_sound=1`；
   - `system/media/shutdownanimation.zip`（`ZIP_STORED`，`640x960`）；
   - `system/media/shutdown.wav`（`0644`）。
2. **安全取消关机提示音**：
   > [!TIP]
   > 不要直接删除或使用 0 字节空文件覆盖 `shutdown.wav`，以免 `poweroffhandler` 调用 `MediaPlayer` 时发生异常。应生成一个与原厂同规格（`16000 Hz`、双声道、标准 `16-bit PCM`）的 **`0.10s` 全零静音标准 WAV**（共 `6,444` 字节）替换 `/system/media/shutdown.wav`。

3. **刷入与完整关机流程验收**：
   ```powershell
   adb push "<WORK_DIR>\DSJ_HECH1A1_BootMedia_Magisk_v25.2.zip" /sdcard/Download/DSJ_HECH1A1_BootMedia_Magisk_v25.2.zip
   adb shell "su -c 'magisk --install-module /sdcard/Download/DSJ_HECH1A1_BootMedia_Magisk_v25.2.zip'"
   adb reboot
   ```
   重启进桌面后，核验挂载并触发完整系统关机流程（**普通 `adb reboot` 会跳过关机动画**，须用 `svc power reboot` 或长按电源键）：
   ```powershell
   adb shell "su -c 'ls -laZ /system/media/shutdown.wav'"
   adb shell "su -c 'svc power reboot'"
   ```
   确认 `shutdown.wav` 大小为 `6444` 字节、`u:object_r:system_file:s0`，且关机全程显示新画面并彻底静音。

---

### 6.4 第一屏开机 Logo（`splash` 分区 `mmcblk0p18`）

#### 门禁 A：全量只读备份与原厂格式解析（未过门禁严禁写入）
1. **备份原厂 `splash` 分区**：
   ```powershell
   adb shell "su -c 'cat /dev/block/mmcblk0p18 > /data/local/tmp/splash_stock.img && chmod 0644 /data/local/tmp/splash_stock.img'"
   adb pull /data/local/tmp/splash_stock.img "<BACKUP_DIR>\stock_partitions\splash_stock.img"
   adb shell "rm -f /data/local/tmp/splash_stock.img"
   Get-FileHash -Algorithm SHA256 "<BACKUP_DIR>\stock_partitions\splash_stock.img"
   ```
   确认本地 `splash_stock.img` 大小精确为 **`11,534,336` 字节**（`11 MB`），并将 SHA-256 归档留存。
2. **解析原厂格式核实**：
   - 全文件扫描确认仅存在 **1 个** `SPLASH!!` 图块（偏移 `0x0`，无多图块）；
   - `512` 字节头部格式为 `<8sIIII` + `488` 字节全 `0`：`magic=b'SPLASH!!'`、`width=640`、`height=960`、`type=1`（高通 LK RLE24 压缩）、`blocks` 为载荷占用的 512 字节扇区数；
   - 像素格式为 **BGR888**、从上到下正序，将原厂图块解码为 PNG 目视核验色彩与方向无误。

#### 门禁 B：编码、逐像素回读校验与刷入
1. 使用 `<WORK_DIR>` 编码脚本将 `640x960` 24-bit RGB PNG 转为 BGR888 并按 RLE24（`type=1`）压缩，写入 512 字节 `SPLASH!!` 头并尾部补 `0` 至精确 **`11,534,336` 字节**，生成 `<WORK_DIR>\splash_new.img`。
2. **硬性回读校验**：脚本写入后立即回读 `splash_new.img` 并解码为预览 PNG，断言解码后的像素数组与原输入 PNG **逐字节 100% 一致**且目视色彩方向无误，才允许进入刷写。
3. **写入 `mmcblk0p18`、校验头部并冷重启验收**：
   ```powershell
   adb push "<WORK_DIR>\splash_new.img" /data/local/tmp/splash_new.img
   adb shell "su -c 'set -e; SZ=$(wc -c < /data/local/tmp/splash_new.img); [ \"$SZ\" -eq 11534336 ]; dd if=/data/local/tmp/splash_new.img of=/dev/block/mmcblk0p18 bs=4096; sync; rm -f /data/local/tmp/splash_new.img; /data/adb/magisk/busybox hexdump -C -n 32 /dev/block/mmcblk0p18'"
   ```
   确认回读前 8 字节为 `SPLASH!!`（`53 50 4c 41 53 48 21 21`）且写入精确 `11,534,336` 字节后，执行 `adb reboot` 冷重启验收第一屏 Logo。

---

### 6.5 全链路一键回退原厂方法（完全可逆）

| 还原目标 | 可逆回退命令 | 说明 |
| :--- | :--- | :--- |
| **关机画面 & 静音关机音**<br>（Magisk 模块） | `adb shell "su -c 'magisk --remove-modules'"` | 卸载全部 Magisk 模块并自动重启，立刻恢复原厂 `shutdownanimation.zip` 与 `shutdown.wav`。 |
| **开机第二屏 & 开机音**<br>（`/oem` 分区） | `adb shell "su -c 'dd if=/dev/zero of=/dev/block/mmcblk0p30 bs=1048576 count=256 && sync'"` | 将 `mmcblk0p30` 重新置零恢复出厂未格式化空置状态，重启后立即退回原厂第二屏与开机音。 |
| **第一屏 `splash` Logo**<br>（`mmcblk0p18`） | 核对 `<BACKUP_DIR>\stock_partitions\splash_stock.img` 为 `11,534,336` 字节及 SHA-256 后，用 `dd if=... of=/dev/block/mmcblk0p18 bs=4096 && sync` 写回 | 重启后立即恢复原厂第一屏 Logo。 |

---

## 7. 救砖回退与常见坑位排障

### 7.1 刷入异常 / 卡开机 / 不开机救砖回退

若刷入修补镜像后出现卡开机 Logo、反复重启或无法进入桌面，利用第一步备份的原厂 `boot.img` 即可无损救回：

1. **先校验原厂底包完整性**：
   ```powershell
   Get-FileHash -Algorithm SHA256 "<BACKUP_DIR>\stock_partitions\boot.img"
   ```
   与 `<BACKUP_DIR>\stock_partitions\sha256sums.txt` 中原厂 `boot.img` 的 SHA-256 值逐位核对一致，且大小确认为 `67,108,864` 字节。
2. **重新进入 9008 模式**：
   - 若仍能连上 ADB：执行 `adb reboot edl`；
   - 若完全无法开机 / 无 ADB：使用 **高通 9008 工程线** 或 **拆机短接主板 9008 测试点** 进入 9008 模式（在设备管理器确认出现 `Qualcomm HS-USB QDLoader 9008 (COMx)`）。
   - 若误入 `Qualcomm HS-USB Diagnostics 900E`，拔线长按电源键 `15~20` 秒硬复位后再试。
3. **刷回原厂 `boot` 分区**：
   - 打开 `QFIL 2.0.3.5` → 选中 `9008 (COMx)` → `Flat Build` → 选择 `prog_emmc_firehose_8953_ddr.mbn` → 确认 `eMMC`；
   - 进入 `Tools` → `Partition Manager` → 选中 **`boot`** → 右键 `Manage Partition Data` → **`Load Image...`** → 选择 `<BACKUP_DIR>\stock_partitions\boot.img`；
   - 等待写入完成提示后关闭 `Partition Manager`，拔线长按电源键开机，即可恢复原厂未 Root 状态。

### 7.2 常见坑位与排障汇总

| 坑位 / 现象 | 真实根因 | 正确做法 / 解决方法 |
| :--- | :--- | :--- |
| **升级 Magisk 后异常或无法启动** | Android 7.1.2（API 25）老内核对高版本 Magisk（如 `30.6`）存在兼容风险 | 严格锁定 **`Magisk v25.2 (25200)`**，绝不点击 App 内更新提示。 |
| **删改 `/system` 文件后不开机** | `/system` 挂载于 `dm-0` 且开启 `dm-verity enforcing`，任何直接写入都会破坏哈希树校验 | 绝不挂载读写 `/system`；禁用应用用 `pm disable-user --user 0`，脚本放 `/data/adb/service.d/`。 |
| **Fastboot 刷机命令报错被拒绝** | 原厂精简版 Fastboot 已禁用 `flash`/`boot`/`reboot`/`oem edl` | 全部备份与刷写统一通过 **高通 9008 + QFIL** 完成。 |
| **电脑识别为 `900E` 而非 `9008`** | 误触物理按键或进入高通诊断口 | 拔掉 USB 线，长按电源键 **`15~20` 秒**硬复位即可退出。 |
| **按【PTT + 音量减】开机显示 `No command`** | 该组合键进入的是原厂 Recovery，不是 9008 | 正常开机状态下用 `adb reboot edl` 进 9008。 |
| **5A 脚本放进 `service.d` 后开机未生效** | 常见原因：① 权限未设 `chmod 755`；② 在 Windows 下编辑带入 CRLF（`\r\n`）换行符导致 `sh` 报错 | 用 LF 换行符重新写入并执行 `chmod 755 /data/adb/service.d/99_fm2018_mic.sh`，重启后检查 4 个 sysfs 节点是否为 `1`。 |
| **开机后仍提示录音失败或占用** | 出厂执法记录仪 `com.xigu.uct.ui` 在前/后台持麦时与第三方 App 互斥 | 彻底退出出厂记录仪释放麦克风后再试麦/发射。 |
| **蓝牙 HFP SCO 语音拉起后，对方听不到上行声音** | 拉起 HFP SCO（`mAudioState=2`）后，系统音频 HAL 会晚到重置混音器，把 `tinymix 27 (ADC1 Volume)` 归 `0` 且将 `fm2018_main_mic_switch` / `hec_main_mic_switch` 置 `0` | 在 SCO 连通（`mAudioState=2`）后延时约 `300ms` 通过 Root 恢复并读回校验：<br>`tinymix 27 4`<br>`echo 1 > /sys/class/fm2018/function/fm2018_main_mic_switch`<br>`echo 1 > /sys/class/fm2018/function/hec_main_mic_switch`<br>（注：`IC705 remote` 执法仪版 R4.2 已内置自动延时修复与防 HAL 覆盖读回校验）。 |
| **开关机动画放进 Magisk 模块后，关机生效但开机仍是原厂** | `/data` 开启 FDE 全盘加密，解密触发 Magisk 挂载（`~15.76s`）晚于 `bootanim` 启动（`~11.79s`） | 将开机 `bootanimation.zip` 放入早挂载的空置 `/oem` 分区（`/oem/media/bootanimation.zip`，`~9.77s` 挂载且无 `dm-verity`）。 |
| **桌面态 `start bootanim` 测试有画面无声音** | 桌面态（`sys.boot_completed=1`）下系统本身会抑制 `bootanimation` 触发 `playClip`（原厂包在桌面态同样不发声） | 不以此作为声音失败依据，确认 `audioplay` 队列创建无误后直接冷重启真机验收。 |
| **对 `/oem` 运行 `restorecon` 报 `Permission denied`** | SELinux `Enforcing` 下禁止运行时将 `unlabeled` 重标为 `oemfs` | 使用 `/system/bin/make_ext4fs -S /file_contexts.bin -a oem` 在构建 ext4 镜像时直接写入 `u:object_r:oemfs:s0` 标签。 |
| **开机音或关机音无声 / 报错** | `bootanimation.zip` 使用了 DEFLATE 压缩、内嵌了非 `16-bit PCM`（如 `32-bit IEEE_FLOAT`）WAV，或删空 `shutdown.wav` 导致 `MediaPlayer` 异常 | 动画包必须 `ZIP_STORED`；开机音须为 `44100 Hz / 16-bit PCM / 双声道` 且只放 `part0/audio.wav`；取消关机音改用 `0.10s` 全零静音标准 `16-bit PCM` WAV 替换。 |

---

## 8. 给 AI Agent 协助操作的使用说明（人机协作约束与提示词模板）

如果你希望让 AI 编程助手 / Agent（如 Antigravity、Claude Code、Codex、Cursor 等）协助你在另一台同型号 **DSJ-HECH1A1** 上复现本教程，请务必遵守以下**人机分工边界**与**停机门禁**，避免 Agent 凭通用安卓经验瞎改 `/system`、乱跑 `fastboot` 或跳过备份导致变砖。

### 8.1 人机分工边界

| 阶段 | 可由 AI Agent 自动执行（终端 / 脚本） | 必须由人工在物理设备或 GUI 完成 |
| :--- | :--- | :--- |
| **前置核验** | 执行 `adb shell getprop` 核对机型、Android 7.1.2/API 25、ROM 指纹、`dm-verity` 状态；检查 `<BACKUP_DIR>\tools\` 下工具文件是否齐备。 | 安装高通 9008 驱动、开启设备「USB 调试」、在设备屏幕点击「允许 USB 调试」。 |
| **第一步：9008 备份** | 执行 `adb reboot edl`；备份完成后在 PC 端核对 8 个 `.img` 文件存在且 `boot.img == 67,108,864` 字节；生成 `sha256sums.txt`。 | 在设备管理器确认 `9008 (COMx)`；在 QFIL 2.0.3.5 `Partition Manager` 中手动逐个对 8 个分区执行 `Read Data...` 并归档；拔线长按电源键重启（若误入 `900E`，拔线长按电源键 15~20 秒硬复位）。 |
| **第二步：修补与刷入** | `adb install` 锁定版 Magisk v25.2 APK、`adb push` 原厂 `boot.img`、`adb pull` 修补镜像；执行 64MB 尾部补零脚本并校验输出 `67,108,864` 字节；开机后跑 `su -c id` / `magisk -v` / `getenforce` 验收。 | 在设备端打开 Magisk App 勾选「保留强制加密」与「保留 AVB/dm-verity」并修补 `boot.img`（**绝不点升级**）；在 QFIL 中选中 `boot` 分区执行 `Load Image...` 刷入对齐镜像；开机后在设备屏幕点击 Magisk 超级用户「允许」。 |
| **第三步：5A / 5B / 5C-1** | 生成无 BOM + LF 换行的 `99_fm2018_mic.sh` 并推送至 `/data/adb/service.d/`、`chmod 755`；执行 `pm disable-user --user 0` 禁 3 个 OTA 包；写入蓝牙从机属性；冷重启后执行全部节点与 `dumpsys` 验收。 | 在设备端实测冷重启后不开记录仪直接试麦；手动开关一次蓝牙并用主力手机配对测试 A2DP 放歌与 HFP 通话。 |
| **第四步（可选）：开关机媒体与 Splash** | 只读核查 `/fstab.*` 与 `mmcblk0p30` 空置状态；生成 `ZIP_STORED` 动画包、`44100 Hz` 16-bit PCM 开机音、`0.10s` 静音 `shutdown.wav` 与 Magisk 模块包；全量备份 `splash_stock.img`（`11,534,336` B）并生成 SHA-256；编码 `splash_new.img` 并执行逐像素回读解码校验；执行 `make_ext4fs` 写 `/oem` 与 `dd` 写 `splash` 并回读头部。 | 提供定制图片与音频素材；人工目视核对解码预览图；冷重启与完整关机流程（`svc power reboot`）下人眼/人耳实测第一屏、第二屏、开机音与静音关机效果。 |

### 8.2 给 Agent 的硬性执行红线与停机门禁

> [!IMPORTANT]
> Agent 在协助操作本机型时，**必须无条件遵守以下 9 条禁令**：
>
> 1. **禁止偏离本文档参数**：禁止自行套用其他高通机型的 `fastboot flash` / `fastboot boot` / `fastboot oem edl` 命令（本机精简 Fastboot 已禁用）。
> 2. **禁止升级 Magisk**：若检测到 Magisk 提示更新（如 `30.6`），必须明确提醒用户忽略，严禁下载或安装高于 `25.2 (25200)` 的版本。
> 3. **禁止触碰 `/system`**：严禁执行 `adb remount`、`mount -o rw,remount /system` 或向 `/system` 写入/删除任何文件（含开关机动画与音频，一律走 Magisk 无系统模块或 `/oem`）。
> 4. **未过备份门禁严禁进入刷机**：在亲眼验证 `<BACKUP_DIR>\stock_partitions\` 下全部 8 个原厂分区（`boot`、`recovery`、`aboot`、`modem`、`modemst1`、`modemst2`、`fsg`、`persist`）均非空、`boot.img` 精确等于 `67,108,864` 字节且 `sha256sums.txt` 已落盘前，**必须停止并拒绝推进至第二步**。
> 5. **未过 64MB 对齐门禁严禁刷写**：刷入前必须通过命令输出实证对齐后的修补镜像精确等于 `67,108,864` 字节。
> 6. **写入 `/oem` 前必须先核查无校验且为空置**：格式化 `mmcblk0p30` 前必须先确认 `/fstab.*` 无 `oem` 的 `verify` 标志且分区全零空置；必须使用 `make_ext4fs -S /file_contexts.bin -a oem` 写入 `u:object_r:oemfs:s0` 标签。
> 7. **`splash` 分区未过双门禁严禁刷入**：写入 `mmcblk0p18` 前必须先完成原厂 `splash_stock.img`（`11,534,336` 字节 + SHA-256）全量备份与图块解析（门禁 A），且完成新镜像精确 `11,534,336` 字节编码与逐像素回读解码校验（门禁 B），刷入后须回读验证 `SPLASH!!` 头部。
> 8. **关键节点强制停住等人工确认**：每次进入 9008 前、QFIL 备份完、64MB 对齐完、QFIL 刷入开机后、5A 冷重启前，以及第四步中 `/oem` 写入前、`splash` 备份解析后与编码回读校验后，均须停下等待用户确认再走下一步，严禁跨阶段连续执行。
> 9. **严禁污染仓库与泄露隐私**：底包备份、素材工作目录 `<WORK_DIR>` 与临时镜像必须放在仓库外，严禁将 `.img`、`.zip`、设备序列号或个人蓝牙名提交至任何 Git 仓库。

### 8.3 可直接复制给 Agent 的开场提示词模板

将下方内容中的 `<BACKUP_DIR>` 替换为你电脑上的实际备份目录（如 `D:\dsj_root_backup`），连同本教程路径一起发给你的 AI Agent 即可开始分步人机协作：

```text
请严格按照 `docs/DSJ_HECH1A1_ROOT_AND_ENV_GUIDE.md` 协助我完成这台 DSJ-HECH1A1 执法记录仪的 9008 备份、Magisk v25.2 Root 以及阶段 5A / 5B / 5C-1 底层环境配置。

我的本地工具与备份目录为：<BACKUP_DIR>

你必须严格遵守以下规则：
1. 逐阶段推进，每到一个需要我在设备屏幕或 QFIL 图形界面操作的节点立即停下，给出清晰操作指引，等我回复“已完成”再进入下一步，严禁跨步抢跑。
2. 先核验本机 `adb shell getprop` 机型、Android 7.1.2 (API 25)、ROM 指纹与安全状态，确认与教程一致后再继续；若发现硬件/固件差异立即暂停提示风险。
3. 严禁使用 fastboot 刷机，严禁挂载读写或修改 `/system`（dm-verity enforcing），严禁升级或替换 Magisk v25.2 (25200)。
4. 在你亲手校验完 `<BACKUP_DIR>\stock_partitions\` 下 8 个原厂分区齐全、`boot.img` 精确等于 67,108,864 字节且生成 `sha256sums.txt` 之前，严禁进入第二步刷机。
5. 修补完 `boot` 后，必须由你执行 64MB 尾部补零脚本并验证字节数精确为 67,108,864，再指导我用 QFIL 刷入。
6. 5A 写入 `/data/adb/service.d/99_fm2018_mic.sh` 时必须确保无 BOM 且为 LF 换行符并执行 `chmod 755`，完成后带我逐项执行冷重启与 dumpsys 验收。

现在请先执行【前置核验】：检查 ADB 连接、设备基线属性，以及 `<BACKUP_DIR>\tools\` 中所需文件是否齐备。
```
