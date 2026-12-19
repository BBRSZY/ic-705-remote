#requires -Version 5.1
<#
.SYNOPSIS
    DSJ-HECH1A1 摸底采集脚本：把能通过 adb 直接读到的项一次性抓下来，写成 Markdown。

.DESCRIPTION
    只读操作：不装东西、不改设置、不 root。输出文件默认写到
    docs/dsj_hech1a1_probe_<yyyyMMdd-HHmmss>.md，然后人工把结论填进
    docs/dsj_hech1a1_device.md 的“实测值”列。

    实体按键那两项必须人手按键，脚本会把 getevent 原始输出存成单独文件，
    并提示你在窗口里按 PTT。

.PARAMETER OutDir
    报告输出目录，默认仓库的 docs/。

.PARAMETER KeyCaptureSeconds
    按键采集时长（秒）。0 表示跳过（无人在设备前时用）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\dsj_probe\adb_probe.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\dsj_probe\adb_probe.ps1 -KeyCaptureSeconds 10
#>
param(
    [string]$OutDir = (Join-Path $PSScriptRoot '..\..\docs'),
    [int]$KeyCaptureSeconds = 0,
    [string]$AdbPath = ''
)

$ErrorActionPreference = 'Stop'

function Find-Adb {
    if ($AdbPath -and (Test-Path $AdbPath)) { return (Resolve-Path $AdbPath).Path }
    $candidates = @(
        (Join-Path $PSScriptRoot '..\..\.toolchain\android-sdk\platform-tools\adb.exe'),
        'adb.exe'
    )
    foreach ($c in $candidates) {
        $cmd = Get-Command $c -ErrorAction SilentlyContinue
        if ($cmd) { return $cmd.Source }
    }
    throw 'adb 未找到：请装 platform-tools，或用 -AdbPath 指定 adb.exe'
}

# adb 会把日志写到 %TEMP%\adb.log；某些机器上该文件无权限，导致 daemon 起不来。
if (-not $env:TMP -or -not (Test-Path $env:TMP)) { $env:TMP = [System.IO.Path]::GetTempPath() }
$adbTmp = Join-Path $env:TMP 'adb-ic705'
New-Item -ItemType Directory -Force -Path $adbTmp | Out-Null
$env:TMP = $adbTmp
$env:TEMP = $adbTmp

$adb = Find-Adb
Write-Host "adb: $adb"

# 注意必须用 @() 包住：只有一台设备时管道输出是标量字符串，
# $devices[0] 会变成第一个字符（'9'），随后 adb -s 9 直接报 device not found。
$devices = @((& $adb devices) | Select-Object -Skip 1 | Where-Object { $_ -match '\sdevice$' })
if (-not $devices) {
    Write-Host '没有已授权的设备。请：1) USB 连上执法仪；2) 打开“USB 调试”；3) 在设备上点“允许调试”。' -ForegroundColor Yellow
    Write-Host '然后重跑本脚本。' -ForegroundColor Yellow
    exit 2
}

$serial = ($devices[0] -split '\s+')[0]
Write-Host "device: $serial"

function Sh {
    param([string]$Command)
    # 设备上的 getevent/dumpsys 会往 stderr 写无害提示（例如 "could not get driver version"），
    # 在 $ErrorActionPreference='Stop' 下会被当成终止错误，所以这里局部放宽并丢弃 stderr。
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $adb -s $serial shell $Command 2>$null
        return (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    } finally {
        $ErrorActionPreference = $prev
    }
}

function GetProp([string]$Name) { return (Sh "getprop $Name") }

$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }
$report = Join-Path (Resolve-Path $OutDir).Path "dsj_hech1a1_probe_$timestamp.md"
$keyLog = Join-Path (Resolve-Path $OutDir).Path "dsj_hech1a1_keys_$timestamp.txt"

$rows = New-Object System.Collections.Generic.List[string]

function Add-Row([string]$Item, [string]$Value, [string]$Command) {
    $v = ($Value -replace "`r?`n", '<br>').Trim()
    if (-not $v) { $v = '（空）' }
    $rows.Add("| $Item | ``$v`` | ``$Command`` |")
}

Write-Host '采集静态属性…'
Add-Row '型号' (GetProp 'ro.product.model') 'getprop ro.product.model'
Add-Row '品牌/厂商' ("$(GetProp 'ro.product.brand') / $(GetProp 'ro.product.manufacturer')") 'getprop ro.product.brand'
Add-Row '设备代号' (GetProp 'ro.product.device') 'getprop ro.product.device'
Add-Row 'Android 版本' (GetProp 'ro.build.version.release') 'getprop ro.build.version.release'
Add-Row 'API level' (GetProp 'ro.build.version.sdk') 'getprop ro.build.version.sdk'
Add-Row 'CPU ABI' (GetProp 'ro.product.cpu.abi') 'getprop ro.product.cpu.abi'
Add-Row 'ROM 指纹' (GetProp 'ro.build.fingerprint') 'getprop ro.build.fingerprint'
Add-Row '屏幕尺寸' (Sh 'wm size') 'wm size'
Add-Row '屏幕密度' (Sh 'wm density') 'wm density'
Add-Row '已启用无障碍服务' (Sh 'settings get secure enabled_accessibility_services') 'settings get secure enabled_accessibility_services'
Add-Row '无障碍总开关' (Sh 'settings get secure accessibility_enabled') 'settings get secure accessibility_enabled'
Add-Row '输入设备列表' ((Sh 'getevent -pl' | Select-String -Pattern 'add device|name:' | Select-Object -First 40) -join "`n") 'getevent -pl'
Add-Row '音频设备' ((Sh 'dumpsys audio' | Select-String -Pattern 'Devices:|device:|src:|dst:' | Select-Object -First 40) -join "`n") 'dumpsys audio'
Add-Row '默认网络' ((Sh 'dumpsys connectivity' | Select-String -Pattern 'Active default network|NetworkAgentInfo' | Select-Object -First 10) -join "`n") 'dumpsys connectivity'
Add-Row '电池优化是否忽略本机' (Sh 'dumpsys deviceidle whitelist') 'dumpsys deviceidle whitelist'

$keySection = ''
if ($KeyCaptureSeconds -gt 0) {
    Write-Host ''
    Write-Host "现在请在设备上**按下并松开 PTT 键**（$KeyCaptureSeconds 秒内，可多次按）。" -ForegroundColor Cyan
    $job = Start-Job -ScriptBlock {
        param($adb, $serial, $sec)
        & $adb -s $serial shell getevent -lt
    } -ArgumentList $adb, $serial, 0
    Start-Sleep -Seconds $KeyCaptureSeconds
    Stop-Job $job
    Receive-Job $job | Out-File -Encoding utf8 $keyLog
    Remove-Job $job -Force
    $keyLines = (Get-Content $keyLog -ErrorAction SilentlyContinue | Select-String -Pattern 'KEY_|ABS_' | Select-Object -First 40) -join "`n"
    Add-Row '实体键（按下/松开原始事件）' $keyLines "getevent -lt（详见 $(Split-Path -Leaf $keyLog)）"
    $keySection = @"

## 实体键原始采集

完整输出见 [$(Split-Path -Leaf $keyLog)]($(Split-Path -Leaf $keyLog))。

``````
$((Get-Content $keyLog -ErrorAction SilentlyContinue | Select-Object -First 60) -join "`n")
``````
"@
} else {
    Add-Row '实体键（按下/松开原始事件）' '未采集（本机无人在设备前按键）' 'getevent -lt'
}

$md = @"
# DSJ-HECH1A1 adb 摸底采集（自动生成）

- 采集时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss zzz')
- 设备序列号：``$serial``
- adb 版本：$((& $adb version | Select-Object -First 1))
- 采集脚本：``tools/dsj_probe/adb_probe.ps1``
- 说明：本文件是**原始采集**，不是结论。结论请人工填进 ``docs/dsj_hech1a1_device.md``
  的“实测值”列，并在那边注明本文件名作为证据。

| 项目 | 实测值 | 取证命令 |
|---|---|---|
$($rows -join "`n")
$keySection

## 还需要人测的项（adb 拿不到）

- 熄屏/后台是否仍收 KeyEvent：脚本采集完按键后，锁屏再按几次，观察 logcat。
- 厂家私有广播 action/extra：``adb logcat | findstr Broadcast`` 边按键边看。
- 低延迟音频缓冲帧数：App 里读 ``AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER``（阶段 4 才有）。
- 连电台热点时是否被切回 4G：``adb shell dumpsys connectivity`` 对比绑定前后。
"@

$md | Out-File -FilePath $report -Encoding utf8
Write-Host ''
Write-Host "报告已写入：$report" -ForegroundColor Green
Write-Host '下一步：把上面的值填进 docs/dsj_hech1a1_device.md 的“实测值”列。'
