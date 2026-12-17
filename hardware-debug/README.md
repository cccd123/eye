# V821 AI 眼镜：拍照 → 取回文件 链路调试记录

> 目标：不用 USB，通过 BLE 指令把拍照/录音/录像文件取到手机（设备开 AP → 手机连 AP → HTTP 下载）。
> 最新实测（2026-12-10）：华为 ELS-AN00 与 V821 同时 USB/ADB 在线。联调 APK 真机安装、启动、位置与附近设备授权、BLE 扫描通过；尚未识别眼镜广播，未连接 BLE、未发拍摄或开 AP 指令。V821 当前只有 `lo`，80 端口未监听。2026-12-08 曾记录 `no pair rpmsg endpoint` 并在六分钟内未捕获 `/files/` HTTP 200；历史日志不能据此认定独立 JL7018 未启动，也不能把 `XRADIO WIFI OPEN` 当作 Wi-Fi 初始化成功。

---

## 一、结论：不是一个 bug，是三个叠在一起

| # | 问题 | 后果 | 证据（例程源码） |
|---|---|---|---|
| **1** | **明文 HTTP 被系统拦截** | 请求根本没发出去，`httpGet` 抛 `IOException: Cleartext HTTP traffic to 192.168.31.1 not permitted`，被 `catch` 后当成"网络不通"，于是提示"无法连接设备" | `config.gradle` 里 `targetSdk: 35`；`app/src/main/AndroidManifest.xml` 没有 `android:usesCleartextTraffic`，也没有 `networkSecurityConfig` |
| **2** | **WiFi 指令时序错**：下载启动实际发 `0x37`，`0x36` 未在正确状态下开启；`0x39` 一收到响应就去连热点 | 设备热点可能压根没起；手机在热点还没就绪时去连，`onUnavailable`/超时 | `AIGlassesActivity.startFileDownload()` 注释写"步骤1: 发送 0x36"，实际发的是 `0x37`；`handleWifiModeResponse()` 里 `downloadState = DOWNLOADING; startWifiDownload();` 直接跳过"等 0x11 热点就绪" |
| **3** | **列表解析把垃圾当文件名**：纯文本兜底对任何非空 body 都返回非空列表 | 即使 HTTP 通了，也会拿 HTML 里的 `/files/?C=N;O=D`、`../` 去拼下载 URL，结果 404 / 0 个文件 | `WifiFileDownloader.parseFileList()` 最后一段 `body.split("\r\n")` 无条件加入；`downloadFile()` 用 `"http://" + DEVICE_IP + "/" + filename`，丢了 `/files/` 前缀、没做 URL 编码 |

另外还有 4 个会在下一步咬人的小问题：

- `WifiFileDownloader.start()` 在 API 21–28 分支里，**发完连接请求立刻** `postError("当前手机系统版本过低")`，界面必然报错。
- `fetchFileList()` 把 **HTTP 404** 和 **连接不上** 混为一谈，都归到"无法连接设备"，把排查方向带偏。
- `httpGet()` 用 `new String(buf, 0, n)` 逐块拼字符串，中文/多字节文件名会被切坏；应整段读出后按 UTF-8 解码。
- `handleDeviceReport()` 把 `0x11` 的 **TLV type 0x01 当成 AP SSID**，但协议表 74 里 `0x01` 是**电量**；AP 账号要用 `0x10` 查询的 TLV `0x14`。

---

## 二、正确时序（照这个顺序发，一步都不能省）

```
手机                                  眼镜(BLE)                    眼镜(V821)
 |  0x2F 时间同步  ------------------->  |  写 RTC                       |
 |  0x30 拍照      ------------------->  |  --------------------------->  拍一张
 |  等响应 0x00 + 等 1.2s 落盘           |                              |  (文件写入 /mnt/UDISK)
 |  0x39 切 AP 模式 ------------------->  |                              |
 |  0x37 设 SSID/PWD(立即生效) -------->  |                              |
 |  0x36 打开 WiFi -------------------->  |  --------------------------->  起热点
 |  <------------------ 0x11 TLV 0x10=1  |  热点就绪上报（关键！）        |
 |  连热点 AIAP → 等 DHCP 拿到 IPv4       |                              |
 |  GET /files/  ---------------------->  |  --------------------------->  httpd
 |  逐个 GET /files/xxx.jpg  ----------->  |  --------------------------->  读文件
 |  调试阶段保留设备文件                 |                              |  不发删除/清空
 |  0x36 关 WiFi  --------------------->  |                              |
```

三个容易踩的点：

1. **`0x37` 必须在 `0x36` 之前**。先开 WiFi 再设账号，"立即生效"也可能被忽略；先设账号再开 WiFi 才稳。
2. **必须等 `0x11` 的 TLV `0x10 = 0x01`**（上报热点启动成功）。收到 `0x39` 的 Response 只代表"模式切换指令被接受"，不代表热点已经能连。
3. **连上热点还要等 DHCP**。`onAvailable` 回调时通常还没拿到 IP，立刻发 HTTP 会 `ConnectException`。

---

## 三、USB 只读取证（不刷固件）

设备插 USB、开机，然后：

```powershell
cd D:\MuseumGlasses\hardware-debug
powershell -File .\scripts\adb_probe.ps1 -Adb D:\AndroidSDK\platform-tools\adb.exe -Serial 20080411
```

脚本会依次确认：文件落在 `/mnt/UDISK` 哪里 → 80 端口有没有 httpd → 分配本次独立 ADB 转发端口后在电脑上 `GET /files/`，原始返回写入 `report/files_index_<时间>.html`。多设备时必须用 `-Serial` 指定 V821，结束仅移除自己的转发，不覆盖旧报告。

这一步能直接回答"到底是没连上，还是连上了但格式不认识"：

| 现象 | 含义 | 下一步 |
|---|---|---|
| 本次 USB 转发获取的目录里能看到文件名 | 仅证明 Linux 文件服务和 USB HTTP 通，不证明 BLE 或 AP 正常 | 继续分别验证 BLE 指令、AP、DHCP 和手机 HTTP；已有 `files_index.html` 可能是旧报告 |
| 返回 404 / 空白 | 路径不是 `/files/`，或 httpd 根目录指向别处 | 看 `ls -la /www`、`/etc/init.d` 里 httpd 配置 |
| 80 端口没监听 | httpd 没起 | 先 `0x36` 开 WiFi 再试；仍不行要在固件里查 httpd 启动脚本 |
| `ls /mnt/UDISK` 没有新文件 | 拍照没落盘（但 BLE 回了成功） | 检查 `/mnt/UDISK` 挂载、存储是否满 |

> 提示：`adb shell "wget -qO- http://127.0.0.1/files/"` 也能在设备本地自测，能排除手机/网络因素。

---

## 四、代码怎么用

`android-app/app` 通过 `sourceSets` 直接编译 `src/android/` 的四层实现，按钮已接入，无需再复制。其他项目接入时可复制这四个 Java 文件：

| 文件 | 职责 |
|---|---|
| `GlassesProtocol.java` | 组帧/解帧、TLV、所有指令构造（补了 `0x34` 删除、`0x35` 清空、`0x10` 查询、`0xA0` 上电） |
| `GlassesBleClient.java` | `FFF2` 订阅与 MTU 串行就绪、分包重组、严格 `Cmd + Seq` 配对、写失败及超时取消 |
| `GlassesApDownloader.java` | 连 AP、等待 IPv4、列表解析和下载校验；联调仅允许 `192.168.31.1:80`，不同网关明确报错；同名本地文件保留 |
| `GlassesFlow.java` | 同步、拍摄、探测列表、取回已有文件和拍摄后取回；默认不删除设备文件 |

接入三行：

```java
GlassesFlow flow = new GlassesFlow(this, bleDevice);   // bleDevice 来自 FastBle 连接回调
flow.deleteAfterDownload = false;
flow.maxFiles = 1;
flow.open(stateListener);
```

收到 `onReady()` 后再在点击事件中调用：

```java
flow.captureAndFetch(GlassesFlow.Media.PHOTO, 0, listener);
```

录音/录像换枚举即可。`durationSec` 传 0 默认录 3 秒；流程里会**自动补一条停止指令**（不发停止，mp4/wav 不封头，目录里根本看不到文件）：

```java
flow.captureAndFetch(GlassesFlow.Media.AUDIO, 10, listener);  // 录 10 秒再取回
flow.captureAndFetch(GlassesFlow.Media.VIDEO, 5,  listener);
```

**必须同步改清单**（否则问题 1 原样复现）：

- 可安装联调工程 `android-app/` 已合入权限和网络安全配置，要求 Android 10 及以上；Android 12+ 先请求蓝牙权限再访问适配器，Android 13+ 请求附近 Wi-Fi 权限。
- 不要把旧配置片段的全局明文 HTTP 放行直接用于正式 APP。联调工程只放行设备文档地址 `192.168.31.1`，不自动跟随重定向。

---

## 五、本地已验证的部分

```powershell
cd D:\MuseumGlasses\hardware-debug\tests
python test_list_parser.py   # 11/11：JSON / HTML / 纯文本 / 空目录 / 404 页 / 大小写后缀
python test_protocol.py      # 13/13：0x30 与文档表34 逐字节一致、0x37 长度、0xA1 校验和、Seq 回绕
```

`test_protocol.py` 的输出同时说明了一件事：`0x37` 整帧 **26 字节**，MTU=23 时单包上限只有 **20 字节**——所以"先协商 MTU 再发指令"不是可选项。

---

## 六、还需要你确认的三处（协议文档自相矛盾/没写）

1. **`0x30` 缩略图 TLV 长度**：表 32 写 `Length=4`，表 34 的实测示例却是 `Length=2`（`640 → 80 02`）。当前实现：
   - 默认 `takePhoto()` **不带参数**（最稳，取原图不需要 BLE 缩略图）；
   - 需要缩略图时用 `takePhotoWithThumb(w,h)`，按表 34 的 2 字节发。
2. **`0x34` 的"文件唯一标识"**：文档只写"路径文件名等"。实现里先用文件名，失败自动改试 `/files/文件名`，两种都记日志——跑一次就能确定哪种对。
3. **AP 网段**：文档写 `192.168.31.1`。联调会读取 DHCP/路由；若实际网关不同则明确报错，不自动扩大明文 HTTP 白名单，应先记录真实设备网关并核实。
## 七、目录结构

按 Doculens 的分法（`src / tests / scripts`）落位，一个文件夹只干一件事：

```
hardware-debug/
├─ README.md                 技术结论（为什么这么改）
├─ 先看这个.md               一页速览（现在该干什么）
├─ android-app/              可安装联调工程，直接引用共享 Java 源码
├─ _ref/                     厂家参考工程，保留不改
├─ report/                   ADB 取证、编译和测试产物
├─ src/android/              联调工程共享代码（无需再复制）
│   ├─ GlassesProtocol.java      组帧/解帧/TLV/指令
│   ├─ GlassesBleClient.java     BLE 连接、MTU、请求-响应配对
│   ├─ GlassesApDownloader.java  连 AP、HTTP 列表、下载、解析
│   ├─ GlassesFlow.java          编排（唯一入口）
│   └─ res/xml/network_security_config.xml
├─ config/
│   └─ AndroidManifest.snippet.xml   清单要补的权限片段
├─ scripts/
│   └─ adb_probe.ps1          取证工具（产物写回 report/）
└─ tests/
    ├─ test_protocol.py       帧字节回归
    ├─ test_list_parser.py    列表解析回归
    ├─ ParseCheck.java        Java 语法检查，不等同 APK 构建
    └─ ProtocolCheck.java     直接编译执行 Java 协议实现，20 项校验
```

对应关系：`src` 是要交付的代码，`config` 是要粘贴的配置，`scripts` 是一次性工具，
`tests` 是回归，根目录两个 md 是给人看的。`_ref/` 保留厂家参考，`android-app/` 是独立可构建工程，`report/` 存本次取证、编译日志及测试产物；不要把缓存或旧报告当作最新验收结果。

回归命令（改了协议或解析就跑）：

```powershell
cd D:\MuseumGlasses\hardware-debug\tests
python test_protocol.py
python test_list_parser.py
javac -encoding UTF-8 -d . ParseCheck.java
java -cp . ParseCheck ..\src\android\*.java
```

## 八、可安装联调 APP 操作

工程在 `D:\MuseumGlasses\hardware-debug\android-app`；实际 Studio 程序为 `D:\Androidcstudio\bin\studio64.exe`，桌面快捷方式指向的旧目录并不存在，本次未改快捷方式。SDK 为 `D:\AndroidSDK`，构建用 JBR 17 和 Gradle 8.10，AGP 保持厂家版本 8.5.0。只在联调副本调整仓库策略兼容本机全局镜像脚本，不改全局 Gradle 配置。

构建命令：

```powershell
cd D:\MuseumGlasses\hardware-debug\android-app
$env:JAVA_HOME = 'C:\Users\Mr right\.jdks\jbr-17.0.14'
$env:ANDROID_HOME = 'D:\AndroidSDK'
.\gradlew.bat :app:assembleDebug
```

成功后 APK 为 `app\build\outputs\apk\debug\app-debug.apk`，应用名“眼镜联调（保留文件）”，独立包名 `com.clj.blesample.hardwaredebug`，不会替换原厂家 APP。最低 Android 10；本机 SDK 路径写在此副本 `local.properties`，换电脑须修改，不要提交个人环境路径。

真机步骤：

1. 安卓手机用 USB 数据线接电脑，开启开发者选项 → USB 调试，解锁并确认授权。V821 的 `20080411` 不是安卓手机；模拟器也不能代替实体 JL7018/AP 验收。
2. 运行 `D:\AndroidSDK\platform-tools\adb.exe devices -l`，找到手机序列号；下面的 `手机序列号` 必须替换成该值。
3. 安装并启动（签名冲突时停下检查，不卸载或清空旧数据）：

```powershell
& D:\AndroidSDK\platform-tools\adb.exe -s 手机序列号 install -r .\app\build\outputs\apk\debug\app-debug.apk
& D:\AndroidSDK\platform-tools\adb.exe -s 手机序列号 shell am start -n com.clj.blesample.hardwaredebug/com.clj.blesample.MainActivity
```

4. 手机打开蓝牙，点“开始扫描”，授权附近设备和精确位置。只连接已确认的眼镜广播名或 MAC；`SZ-AIglass_281C` 是厂家源码里的样例，不保证是本机名字。FFF0 是厂家定义的 GATT 服务，不保证写入广播包，UUID 扫描无结果不能单独判定眼镜没开机。
5. 眼镜连接成功后点对应行的“AI眼镜”入口，等界面显示“蓝牙就绪”；FFF2 通知订阅成功且 MTU 处理完成后按钮才启用。副本 FastBleLib 已取消连接时自动并发请求 MTU，由会话层串行订阅后协商，避免 GATT 操作撞车。`0x2F` 时间帧 29 字节，MTU=23 时明确报错，不冒险发超长单包。
6. 先点“同步手机时间”，再点“拍照（先同步时间）”。在 V821 上用只读 ADB 检查时间及 `/mnt/UDISK` 新文件，不用历史照片当本次拍照证据。
7. 开启手机 Wi-Fi，再点“探测设备文件列表”或“取回最新 1 张照片”，按系统提示授权附近 Wi-Fi（Android 13+）并确认连接眼镜热点，等待 DHCP 和 HTTP。未收到热点上报时查询 Wi-Fi 开关只作为较弱证据，最终仍需实际 AP/HTTP 成功。热点开不起来则记录 BLE 收发与 V821 日志，不刷固件、重载驱动或猜内存根因。
8. 下载后在 APP 的已保存文件区打开并确认内容。手机文件在 APP 专属的 `Android/data/com.clj.blesample.hardwaredebug/files/AIGlasses/`，不是系统“下载”；设备文件不删，同名手机文件另存，不要用卸载或清空 APP 数据作为排障步骤。正常完成或失败会尝试关设备 Wi-Fi 并解绑手机 AP，关闭响应失败会写日志。正在操作时不要直接退出控制页：退出会取消请求并解绑手机网络，不再发 BLE 指令，因此不能保证设备 Wi-Fi 已关闭；需要重新进入并检查设备状态。
9. 录像 5 秒、录音 3 秒均自动补停止指令；可以分别取回最新一份。APP 此版不做模型上传，不把“拍照并取回”当作后端识别已贯通；模型端后续通过 `/api/ask` 接照片/短音频，视频不支持直接理解。

`report/` 下保留构建日志、实际 Java 协议 20 项校验、设备取证和模型联通检查。Python 13/13、11/11 是行为规格测试；Java 语法检查不等同 Android APK 编译，模拟器检查也不等同实体眼镜联调。

2026-12-08 已实际编译调试 APK 并通过签名校验；只读 Android 16 模拟器安装、启动、拒绝权限、允许权限、扫描超时回到空闲均通过。根据本机 SDK API 数据把 `setBand` 限定为 Android 12+，不是 Android 11；补齐扫描提示英文翻译后，最终源码已重新执行 `:app:assembleDebug :app:lintDebug`，结果 `BUILD SUCCESSFUL`，lint 为 0 错误、82 警告（包含旧布局嵌套滚动、废弃 API、未用资源等，未创建 baseline 或屏蔽检查）。最终 APK 已重新安装并实点扫描，正常超时回到空闲，APP 日志没有 `FATAL EXCEPTION` 或 `SecurityException`。

最终 APK SHA-256 为 `af18d1792b7e8b7010a433ccf9c9c2b579c6208ee4745c0ef93b7440b8405b44`；构建记录见 `report/android-release-check.log`，签名和包信息见 `report/android-apk-verification.json`，最终模拟器结果见 `report/emulator-final-check.json` 及 `report/emulator-final.png`。英文系统中“开始扫描”显示为 `Start scanning`，“展开搜索设置”为 `Expand search settings`。

### 2026-12-10 真机实测与下一步

| 阶段 | 实测结果 |
|---|---|
| 手机安装/启动/扫描 | 华为 ELS-AN00（Android API 31）安装成功，真机授予蓝牙和精确位置权限；无筛选实见 23 个设备，扫描正常结束，APP 仍运行，未在该进程日志中见崩溃或权限异常 |
| 目标身份 | 眼镜已开机且 V821 USB 在线；厂家样例广播名筛选 0 个，FFF0 广播筛选 0 个，无筛选列表中也没有可确认的眼镜；未连接未知设备 |
| V821 状态 | `/mnt/UDISK` 已挂载，`ai_glass_photo` 在运行；只有 `lo`，没有 80 端口监听。这是发 AP 指令前的读数，不证明 AP 硬件损坏 |
| 待验收 | 识别 JL7018 后再验证 GATT/FFF2/MTU、时间同步、照片与录音录像落盘、热点与 HTTP、手机打开文件 |

[真机汇总](report/phone/real-device-check-20261210.json) · [V821 只读取证](report/v821-readonly-20261210-063251.log)。若扫描仍看不到眼镜，按厂家操作让 **JL7018** 进入可配对状态，确认它没有连接另一台手机；V821 的 USB 在线只证明拍摄板可调试。优先从设备标签、已配对记录或厂商处核对实际广播名/BLE 地址，再按确认的标识复扫。已记录的 12-08 模拟器结果不等于真机验收。

2026-12-08 后端 `/api/health` 曾返回 `200、mock=false、gateway`，真实讲解、短音频 ASR 和 TTS 均返回 200。2026-12-10 检查本机 HTTP 8000 连接被拒绝，请按[项目总说明](../README.md)启动后端并重新看健康检查；后端是否运行不影响 BLE 扫描，此 APK 不接入模型上传，也不包含研究院 Key。
