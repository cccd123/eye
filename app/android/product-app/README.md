# 正式 App（MuseumGuide）

Kotlin + Jetpack Compose。已在华为 ELS-AN00（Android 12）跑通拍照、取图、识别、讲解和追问；其他机型未验证。

## 功能

| 功能 | 说明 |
|---|---|
| 配对眼镜 | 扫描、连接、记住设备 |
| 拍照讲解 | 手机触发拍照，经热点取回并识别 |
| 相册讲解 | 不连接眼镜也可使用 |
| 识别确认 | 不确定时由用户确认或手动选择 |
| 追问 | 文字，或按住说话（手机麦克风） |
| 我的参观 | 仅保存在本机 |
| 设置 | 讲解风格、后端地址、热点兼容模式、清空眼镜文件 |

未实现：BLE 传图、眼镜按键触发、眼镜录音提问、录像、后台运行、账号。

年代、材质和展品介绍为模拟数据，界面已标注“模拟”。

## 构建

需要 JDK 17、Android SDK 35，手机为 Android 10 及以上。

```powershell
$env:GRADLE_USER_HOME = 'D:\_gradle_home'
cd D:\MuseumGlasses\app\android\product-app
.\gradlew.bat assembleDemoDebug --no-daemon
.\gradlew.bat testDemoDebugUnitTest --no-daemon
```

`GRADLE_USER_HOME` 必须是独立的真实目录。

APK 位置：`app/build/outputs/apk/demo/debug/app-demo-debug.apk`

| 变体 | 用途 | 网络 |
|---|---|---|
| `demo` | 本地演示，可修改后端地址 | 允许 HTTP |
| `prod` | 正式发布，域名目前是占位值 | 后端仅 HTTPS |

## 代码结构

源码位于 `app/src/main/java/com/museumglasses/guide/`。

| 位置 | 职责 |
|---|---|
| `glasses/GlassesProtocol` | 组帧、解帧、指令 |
| `glasses/GlassesBleClient` | 收发、匹配、重试 |
| `glasses/GlassesManager` | 扫描、连接、状态 |
| `glasses/GlassesApDownloader` | 连接热点、下载 |
| `glasses/CaptureSession` | 拍照取图流程 |
| `data/BackendClient` | 后端接口 |
| `data/GuideService` | 讲解、追问、保存记录 |
| `ui/` | 页面与组件 |

取图流程见 [通信协议](../../../docs/PROTOCOL.md#4-热点取图流程正式-app)。

## 限制

- 没有取景画面，拍摄范围无法提前确认。
- 取图期间手机会切换 Wi-Fi，App 必须保持在前台。
- 每次热点取图耗时波动较大，尚无分段计时。
- 正式版只放行 `192.168.31.1` 的明文访问；设备地址变化时需修改 `network_security_config.xml`。
- 正式发布前需要签名证书、HTTPS 域名和用户鉴权。

待修问题见 [故障排查](../../../docs/TROUBLESHOOTING.md#5-待修问题)。
