# 正式产品 Android App

**本目录是已落地的正式产品 App 工程（Kotlin + Compose），不是规划稿。** 已编译出 APK，并在真机（华为 ELS-AN00 / Android 12）跑通端到端链路：拍照 → BLE 控制 → 设备热点 → HTTP 取回 → 上传后端 → 识别 → 讲解 → 语音追问。

工程现状、构建命令与已知限制见文末。

## 与现有联调工程的关系

- 现有 `app/android/android-app/` 是由厂家 FastBle demo 改造的**硬件联调工具**，用于验证 JL7018 ↔ BLE ↔ V821 热点/HTTP 取文件链路与抓取设备媒体，不是正式产品 App。
- 产品 App 已是独立工程（本目录），**不继承**联调工具的项目结构、UI、页面设计、按钮流程或业务设计；联调工程只作协议参照，不要把联调工程直接改名为产品工程作为起点。
- 只参考联调工程中四个核心协议类及其已验证结论：
  - `GlassesProtocol`（帧/TLV/命令构造）
  - `GlassesBleClient`（订阅、MTU、分包重组、Cmd+Seq 配对与重试）
  - `GlassesApDownloader`（热点连接、DHCP、列表解析、JPEG `FF D9` 定界、超时兜底）
  - `GlassesFlow`（时间同步、拍摄、AP 启动、取回编排）
- 协议细节见 [docs/PROTOCOL.md](../../../docs/PROTOCOL.md)。特别保留：Android 12 不能 `setBand`；AP 真机成功实现顺序为 `0x36 → 0x37 → 0x39` 并等 `0x11` TLV `0x10=1`（`0x37` 早于 `0x39` 有厂家 2026-08-07 日志支持；`0x36` 必要性未做控制变量验证；当前联调源码 `startAp` 与该顺序一致）；`Content-Length` 不可信；录像请求裸目录名；`/media/` 仅下载模式 mode 2。

## 产品定位边界

- 手机是眼镜与电脑后端之间的必经中转，产品 App 不得绕过或删除该链路。眼镜 V821 只拍照/录音/放音和提供文件服务，不运行 AI 模型。
- 产品 App 需要对接电脑后端统一 HTTP 接口（见 [docs/ARCHITECTURE.md](../../../docs/ARCHITECTURE.md)）；后端两种模式接口一致，App 不感知 `local`/`gateway` 切换。
- 手机网页 `/app/` 与原生 App 并存；网页走电脑后端，原生 App 负责 BLE 控制、热点下载与将媒体/提问交给后端。
- 正式产品设计需补齐：用户/设备鉴权与数据隔离、可信 HTTPS 证书分发、隐私与留存策略、文件管理/删除确认、异常恢复等；当前后端接口没有完整鉴权，不能直接暴露公网。
- 安全要求：BLE 与 AP 参数不写死历史测试密码；只允许连接确认的眼镜热点地址（联调环境为 `192.168.31.1`）并限制明文范围；凭据不进源码/日志。
- 开发环境约束（后续正式立项时）：不擅自升级当前联调工程的 Gradle/AGP/依赖；正式工程版本策略单独评审。

## 工程现状（2026-12-23）

- 包名 `com.museumglasses.guide.demo`（namespace / applicationId `com.museumglasses.guide`）；minSdk 29、compileSdk 35、targetSdk 35；AGP 8.7.3、Kotlin 2.0.21、Gradle 8.14.3。
- 源码在 `app/src/main/java/com/museumglasses/guide/`：
  - `data/` 后端客户端、展品仓库、讲解服务、历史、数据模型、设置；
  - `glasses/` BLE 客户端与协议、AP 下载、拍照会话、凭据与媒体配置；
  - `ui/screens/` 首页、拍照、浏览、展品、历史、配对、设置；
  - `test/java/.../glasses/RealDeviceSamplesTest.java` 真机样本用例。
- 构建（**必须给独立 Gradle 主目录**，否则会撞全局 `init.d/mirrors.init.gradle` 与本工程的 `RepositoriesMode.FAIL_ON_PROJECT_REPOS`）：

```powershell
$env:GRADLE_USER_HOME="D:\_gradle_home"
cd D:\MuseumGlasses\app\android\product-app
.\gradlew.bat assembleDemoDebug --no-daemon
```

- 产物 `app/build/outputs/apk/demo/debug/app-demo-debug.apk`。flavor 为 `backend`，分 `demo`（默认 `http://192.168.1.10:8000`，可在设置页修改）与 `prod`。
- 已知限制：无取景框，构图只能盲拍；每轮「拍照 → 开热点 → 连 AP → 下载 → 切回网络」约 15–25 秒；第一版无后台保活，取回期间必须留在前台；后端无用户/设备鉴权，仅限受控网络使用。
- 详情与四个真因见 [logs/README.md](../../../logs/README.md) 与 [docs/TROUBLESHOOTING.md](../../../docs/TROUBLESHOOTING.md)。
