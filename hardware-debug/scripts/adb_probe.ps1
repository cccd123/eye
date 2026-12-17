# V821 AI 眼镜 —— USB/ADB 侧一次性取证脚本
# 用法（眼镜插在电脑上、已开机）：
#   powershell -ExecutionPolicy Bypass -File .\adb_probe.ps1
# 产物：report\adb_probe_<时间>.txt + report\files_index_<时间>.html
#
# 目的：在改 APP 之前，先确认三件事
#   1. 拍照文件到底落在哪个目录、叫什么名字；
#   2. 设备上 80 端口有没有 httpd 在监听；
#   3. GET /files/ 到底返回什么（HTML / JSON / 纯文本 / 404）。

param(
    [string]$Adb = "",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent $here
$outDir = Join-Path $root 'report'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$log = Join-Path $outDir ("adb_probe_$stamp.txt")
$htmlOut = Join-Path $outDir ("files_index_$stamp.html")

function Say([string]$text) {
    Write-Output $text
    Add-Content -LiteralPath $log -Value $text -Encoding utf8
}

function Section([string]$title) {
    Say ""
    Say ("=" * 72)
    Say $title
    Say ("=" * 72)
}

function Sh([string]$cmd) {
    Say (">& " + $cmd)
    $r = & $script:adb -s $script:serial shell $cmd 2>&1 | Out-String
    Say $r.TrimEnd()
}

Section "0. 定位 adb"
if (-not $Adb) {
    $candidates = @(
        (Join-Path $root '..\MuseumGlasses-v2\glasses\platform-tools\adb.exe'),
        (Join-Path $here '..\..\MuseumGlasses-v2\glasses\platform-tools\adb.exe'),
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
        "C:\platform-tools\adb.exe"
    )
    foreach ($c in $candidates) {
        $p = [System.IO.Path]::GetFullPath($c)
        if (Test-Path -LiteralPath $p) { $Adb = $p; break }
    }
    if (-not $Adb) {
        $cmd = Get-Command adb -ErrorAction SilentlyContinue
        if ($cmd) { $Adb = $cmd.Source }
    }
}
if (-not $Adb -or -not (Test-Path -LiteralPath $Adb)) {
    Say "找不到 adb.exe。请用 -Adb <路径> 指定，或把 platform-tools 放到 PATH。"
    return 1
}
$script:adb = $Adb
Say "adb = $Adb"

Section "1. 设备列表"
$devices = & $Adb devices 2>&1 | Out-String
Say $devices
$lines = @((& $Adb devices) -split "`r?`n" | Where-Object { $_ -match '^\S+[ \t]+device$' })
if (-not $lines) {
    Say "没有处于 device 状态的设备。"
    Say "排查：① USB 线是否插在板子的『调试USB/烧录』口；② 板子是否上电；"
    Say "      ③ 设备管理器里是否出现未知设备（缺全志 USB 驱动）；④ adb kill-server 后重试。"
    Say "报告：$log"
    return 2
}
$serials = @($lines | ForEach-Object { ($_ -split '\s+')[0] })
if ($Serial) {
    if ($serials -notcontains $Serial) {
        Say "指定设备未连接或未授权: $Serial"
        return 2
    }
    $script:serial = $Serial
} elseif ($serials.Count -eq 1) {
    $script:serial = $serials[0]
} else {
    Say "同时连接多个设备，请用 -Serial 指定 V821，不能自动选择手机。"
    return 2
}
Say "使用设备: $script:serial"

Section "2. 系统信息"
Sh "getprop ro.product.model"
Sh "getprop ro.build.version.release"
Sh "uname -a"
Sh "df -h"

Section "3. 拍照文件实际落盘位置"
Sh "ls -la /mnt/UDISK"
Sh "ls -la /mnt/UDISK/DCIM 2>/dev/null"
Sh "find /mnt/UDISK -maxdepth 3 -type f 2>/dev/null | head -60"
Sh "ls -lR /mnt/UDISK 2>/dev/null | head -120"

Section "4. HTTP 服务是否在跑"
Sh "netstat -ltnp 2>/dev/null"
Sh "netstat -ltn 2>/dev/null"
Sh "ps 2>/dev/null | grep -i -E 'http|boa|goahead|lighttpd|uhttpd'"
Sh "ls -la /www 2>/dev/null"
Sh "ls -la /etc/init.d 2>/dev/null"

Section "5. 本机回环访问（排除网络因素，只看服务本身）"
Sh "wget -qO- http://127.0.0.1/files/ 2>&1 | head -40"
Sh "curl -s -m 3 http://127.0.0.1/files/ 2>&1 | head -40"
Sh "ls -la /mnt/UDISK/files 2>/dev/null"

Section "6. 端口转发到电脑，直接看原始响应"
$forwardOk = $false
try {
    $forwardResult = & $Adb -s $script:serial forward tcp:0 tcp:80 2>&1
    if ($LASTEXITCODE -ne 0) { throw ($forwardResult | Out-String) }
    $forwardPort = [int](($forwardResult | Out-String).Trim())
    $forwardOk = $true
    Say "本次转发端口: $forwardPort"
} catch {
    Say "端口转发失败: $_"
}

if ($forwardOk) {
    foreach ($path in @('/files/', '/files', '/')) {
        $url = "http://127.0.0.1:$forwardPort$path"
        Say ""
        Say "GET $url"
        try {
            $resp = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 6 -ErrorAction Stop
            Say ("HTTP " + [int]$resp.StatusCode + "  Content-Type=" + [string]$resp.Headers['Content-Type'] + "  Length=" + $resp.RawContentLength)
            $body = $resp.Content
            if ($body -is [byte[]]) { $body = [System.Text.Encoding]::UTF8.GetString($body) }
            if (-not $body -or $body.Length -eq 0) {
                Say "  (body 为空)"
            } else {
                $preview = $body.Substring(0, [Math]::Min(800, $body.Length))
                Say $preview
                if (-not (Test-Path -LiteralPath $htmlOut)) {
                    Set-Content -LiteralPath $htmlOut -Value $body -Encoding utf8
                    Say "  → 已保存完整响应: $htmlOut"
                }
            }
        } catch {
            $code = ""
            if ($_.Exception.Response) { $code = " (HTTP " + [int]$_.Exception.Response.StatusCode + ")" }
            Say ("请求失败: " + $_.Exception.Message + $code)
        }
    }
    & $Adb -s $script:serial forward --remove "tcp:$forwardPort" 2>&1 | Out-Null
}

Section "7. 最近日志（找 http / wifi / capture 关键词）"
Sh "logcat -d -t 400 2>/dev/null | grep -i -E 'http|wifi|hostapd|udhcp|capture|v821|sdv' | tail -80"

Section "完成"
Say "报告：$log"
Say ""
Say "把 report 目录整个发回来，就能确定 /files/ 的真实返回格式。"
return 0