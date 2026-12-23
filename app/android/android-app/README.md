# 硬件联调工具

由厂家 FastBle 示例改造，即“测试 APP”，用于验证 BLE 指令和拍照、录音、录像取回。不接后端，也不是正式 App。

## 构建与安装

```powershell
$env:JAVA_HOME = 'D:\Androidcstudio\jbr'
$env:ANDROID_HOME = 'D:\AndroidSDK'
cd D:\MuseumGlasses\app\android\android-app
.\gradlew.bat clean assembleDebug --offline --console=plain
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

必须带 `clean`，否则可能误报缺少 `GlassesFlow`。包名为 `com.clj.blesample.hardwaredebug`，不会覆盖厂家 App。

## 操作

1. 眼镜接电池并长按开机，拔掉 USB，打开手机蓝牙。
2. 扫描并连接 `SZ-AIglass_281C`。
3. 显示「蓝牙就绪」后，点「同步手机时间」。
4. 拍照、录音或录像，然后取回文件。
5. 等流程结束再退出，否则眼镜 Wi-Fi 可能没有关闭。

文件保存在 `Android/data/com.clj.blesample.hardwaredebug/files/AIGlasses/`，请在 App 内查看。

历史测试热点为 `AIAP` / `12345678`，仅限联调。

## 专项测试

| 按钮 | 作用 | 看什么 |
|---|---|---|
| 测试 1：蓝牙传小图 | `0x33` 拍照，图片经 `FFF3` 返回，不开热点 | 是否成功、总耗时、清晰度 |
| 测试 2：记录眼镜按键 | 记录 60 秒内眼镜主动上报的数据 | 按键后是否有上报、文件数是否增加 |
| 发送测试记录 | 分享本次记录和蓝牙图片 | — |

记录文件为 `testlog-<时间>.txt`，图片为 `ble-<时间>.jpg`；图片不完整时另存 `.bin` 原始数据。两项测试均未经真机验证。

## 核心代码

位于 `app/src/main/java/com/clj/blesample/glasses/`。

| 文件 | 职责 |
|---|---|
| `GlassesProtocol` | 帧、TLV、指令 |
| `GlassesBleClient` | BLE 收发和重试 |
| `GlassesApDownloader` | 热点与下载 |
| `GlassesFlow` | 完整流程 |
| `BleImageReceiver` | `FFF3` 组包与校验 |
| `GlassesReportText` / `TestLog` | 上报翻译 / 测试记录 |

## 验证结果（2026-12-18，华为 ELS-AN00）

| 类型 | 大小 | 校验 |
|---|---|---|
| 照片 | 615,191 B | MD5 一致 |
| 录音 | 4,096 B | MD5 一致 |
| 录像 | 8,081,381 B | 未记录 MD5 |

本工具默认保留眼镜上的文件。协议细节见 [通信协议](../../../docs/PROTOCOL.md)。
