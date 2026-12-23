# 博物馆导览 App（MuseumGuide）第一版

智能博物馆导览 Android 应用：手机通过蓝牙让 V821 眼镜拍照，经眼镜热点取回照片，交给后端识别并生成讲解，在手机上阅读和收听。

> 本工程**没有在交付环境中编译过**（交付环境没有 Android SDK，也无法访问 Google/Maven 仓库）。
> 纯逻辑部分（协议帧、SDP 解析、`media.config` 选图、热点账号帧长）已用 2026-12-18 真机 logcat 的原始字节跑过 12 个 JUnit 测试，全部通过。
> 其余 Kotlin/Compose 代码只做过静态检查。第一次在 Android Studio 里同步和编译时，如有报错请把报错原文发回来。

## 一、怎么打开和运行

1. 用 Android Studio（Ladybug 2024.2 或更新版本）选择 **Open**，打开本目录。
2. 首次同步会下载 Gradle 8.14.3、Android Gradle Plugin 8.7.3、Kotlin 2.0.21 和依赖，需要能访问 `services.gradle.org`、`dl.google.com`、`repo.maven.apache.org`。
3. 左下角 **Build Variants** 选择构建变体：
   - `demoDebug`：本地演示版。后端地址在 App 的「设置 › 讲解服务」里填写，例如 `http://192.168.1.10:8000`。允许局域网明文 HTTP。
   - `prodDebug` / `prodRelease`：正式版。只允许 HTTPS。上线前把 `app/build.gradle.kts` 里的 `https://guide.example.com` 换成真实域名。
4. 手机需要 Android 10 及以上，并已开启蓝牙。点 Run 安装即可。
5. 命令行：`./gradlew :app:assembleDemoDebug`，单元测试：`./gradlew :app:testDemoDebugUnitTest`。

## 二、第一版包含什么

| 功能 | 说明 |
| --- | --- |
| 首次引导与授权 | 3 页介绍；蓝牙 / 附近设备权限；隐私说明 |
| 配对眼镜 | 按名称前缀 `SZ-AIglass` 过滤（可切换显示全部设备）；记住设备，下次自动重连 |
| 拍照讲解 | 手机触发眼镜拍照 → 取回照片 → 从眼镜删除 → 等网络恢复 → 识别讲解；分步进度、失败可重试 |
| 相册照片讲解 | 不连眼镜也能体验，便于演示和开发 |
| 识别确认 | 后端返回 `uncertain` 时让游客确认"是不是这件"；也可从展品列表手动选择 |
| 展品讲解页 | 游客照片、名称、年代 / 材质 / 介绍（模拟，带标注）、讲解文字；播放 / 暂停 / 进度 / 倍速 |
| 追问 | 文字或「按住说话」（手机麦克风） |
| 浏览展品 | `/api/artifacts` 列表与搜索，标出"可拍照识别" |
| 我的参观 | 只存本机，可在设置里清除 |
| 设置 | 讲解风格、清空眼镜文件（0x35）、忘记眼镜、热点兼容模式、开始新的参观、后端地址（演示版） |

第一版**不做**：眼镜端播放、按键拍照自动同步、`0x33` BLE 传图、录像、眼镜录音提问、账号体系。

## 三、拍照主流程（按 2026-12-18 真机日志调整）

```
0x2F 同步时间 → 0x30 拍照（记录发出时刻 T）→ 等 1.2 s
→ 0x36 开 Wi-Fi（单次 8 s 超时、不重发；实测约 7 s）
→ 0x37 设置热点账号 → 0x39 切 AP
→ 0x10/13 确认 Wi-Fi 已开（不再等 0x11 TLV10：设备不发，原流程白等 15 s）
→ 连接热点并等 IPv4（约 6 s，由系统完成，确认弹窗会自动关闭）
→ 用 0x11 TLV 0x11（SDP）给出的地址 / 端口 / 路径（不再硬编码 192.168.31.1:80）
→ GET media.config → 选出文件名时间戳落在 [T−5 s, T+30 s] 的照片 → 按名下载
→ 0x34 从眼镜删除这张照片
→ finally：0x36 关 Wi-Fi、注销热点网络请求
→ 等后端 /api/health 可达（最多 25 s）→ POST /api/ask
```

关键代码：`glasses/CaptureSession.kt`、`glasses/GlassesApDownloader.java`、`glasses/SdpInfo.java`、`glasses/MediaConfig.java`。

不再使用 `GET /files/`：实测它返回的不是本次照片。也不再调用 `bindProcessToNetwork`：设备请求用 `network.openConnection()` 走热点，后端请求走系统默认网络。

## 四、复用了什么

- `glasses/GlassesProtocol.java`、`glasses/GlassesBleClient.java`：调试 App 已真机验证的实现，原样复用（只改了包名、加了 SDP 常量）。
- `fastble/`：调试 App 的 FastBleLib 源码（含已验证的 `writeNoSplit` / `getEffectiveMtu` 改动）。
- `glasses/GlassesApDownloader.java`：保留入网、等 IPv4、FF D9 定界、`.part` 落盘；删掉了进程级绑定、信任全部证书的 HTTPS、`/media/`、`/files/filelist`、`/files/` 取图。

## 五、字体兼容

- **不打包字体文件，也不用 Google 可下载字体**。华为等没有 GMS 的手机拿不到可下载字体。
- 标题用系统衬线字体 `FontFamily.Serif`。有中文衬线字体的手机（多数原生 Android 自带 Noto Serif CJK）显示宋体风格；没有的手机（如部分华为 / 鸿蒙机型）自动回落到系统中文字体，不会出现方块字。
- 只用 Normal / Medium 两档字重，避免系统中文字体缺少 Light / Thin 时被替换或发虚；衬线标题只用 Normal，不会出现"假粗体"。
- 中文不加字距；行高 1.5–1.75 倍；全部用 `sp`，跟随系统字号放大。文字容器只设最小高度，不设固定高度，系统字号调大时不会被裁切。
- 如果希望所有手机上标题都统一显示宋体：把思源宋体 SC 放进 `app/src/main/res/font/`，并在 `ui/theme/Theme.kt` 里替换 `Serif`。注意单个字重的字体文件约 8–12 MB，会让安装包明显变大。

## 六、模拟数据

- 年代、材质、展品介绍、展品标准图：后端目前没有接口，用 `app/src/main/assets/mock/exhibits_mock.json` 补齐。界面上每个这样的字段都标「（模拟）」，图片标「模拟图片」。
- 真实数据（名称、讲解、语音、游客照片）只来自后端；两者在 `data/ExhibitRepository.kt` 里合并，真实优先。
- 后端补上 `GET /api/artifacts/{name}` 后，只需在 `ExhibitRepository` 里加远程来源，界面不用改；然后删除模拟文件即可。

## 七、多人隔离

App 每次"开始新的参观"会生成一个随机 `session_id`，作为 `device_id` 发给 `/api/ask`。后端本来就按 `device_id` 隔离追问上下文。App 不使用后端的 `/api/history` 和 `/ws`，因为它们是所有游客共享的。

## 八、需要你确认或提供的

| # | 事项 | 影响 |
| --- | --- | --- |
| 1 | 首次编译的报错（如有） | 交付环境无法编译 Kotlin/Compose 代码 |
| 2 | 正式后端的 HTTPS 域名 | 替换 `app/build.gradle.kts` 中 prod 的 `DEFAULT_BACKEND_URL` |
| 3 | 独立热点账号（`AIAP_xxxx` + 12 位密码）能否被眼镜接受 | 原厂文档没给长度和字符集；如果不行，在设置里打开「热点兼容模式」，会改用已验证的 AIAP / 12345678 |
| 4 | `0x34` 删除是否生效、文件标识用文件名还是路径 | 现按文件名发送。删除失败时界面会提示，可在设置里用 0x35 清空 |
| 5 | 眼镜广播的 CID / BID / PID | 拿到后把配对页按名称过滤改成按型号过滤（`PairingScreen.kt` 的 `NAME_PREFIXES`） |
| 6 | `media.config` 完整原文 | 用于补充单元测试 |
| 7 | 正式图标 | 现在用的是矢量占位图标（展柜轮廓） |
| 8 | 签名证书 | release 包需要你的签名配置 |

## 九、已知限制

- 拍照取回期间请保持 App 在前台。第一版没有做前台服务；切到后台后系统可能中断热点连接（流程会在 finally 中关闭眼镜 Wi-Fi）。
- 眼镜与手机时钟不同步时（例如设备重启后没有先同步时间），照片名会以 `1970` 开头，时间窗选不到，流程会明确报错，不会退回去拿"最新一张"。每次拍照前都会先发 `0x2F` 同步时间。
- `network_security_config` 只放行 `192.168.31.1` 的明文访问。如果某版固件通过 SDP 给出其他地址，需要把新地址加进 `res/xml/network_security_config.xml`。
- 只在华为 ELS-AN00（Android 12）上验证过眼镜链路，其他机型待测。

## 目录

```
app/src/main/java/com/museumglasses/guide/
  glasses/   眼镜协议与流程（GlassesProtocol / GlassesBleClient 复用；SdpInfo、MediaConfig、ApCredentials 为纯 Java，可单测）
  data/      后端客户端、设置、本地参观记录、展品资料（真实 + 模拟）
  ui/        主题、通用组件、各页面
app/src/test/  RealDeviceSamplesTest：真机日志原始字节测试
fastble/       FastBle（Apache-2.0）源码
```
