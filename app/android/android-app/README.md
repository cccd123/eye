# V821 AI 眼镜：拍照 / 录音 / 录像 取回链路（已打通）

> **状态：2026-12-18 打通并真机验收。**
> 手机（华为 ELS-AN00，Android 12）不开 USB、全程走 BLE 指令 + 设备热点 + HTTP，成功取回：
> 照片 615,191 B（MD5 核对一致）、录音 4,096 B、录像 8,081,381 B。
>
> 链路：`BLE 下命令` → `设备起热点` → `手机连热点` → `HTTP GET /files/` → `手机本地保存`。
> 两条通道互不替代：BLE 只负责下命令，文件本身走 WiFi + HTTP。

---

## 一、六个真因（不是一个 bug，是六个叠在一起）

| # | 问题 | 表现 | 根因 |
|---|---|---|---|
| **1** | **明文 HTTP 被系统拦** | 请求根本没发出去，`IOException: Cleartext HTTP traffic to 192.168.31.1 not permitted`，被 catch 后当成"网络不通" | `targetSdk 35`，Android 9+ 默认禁明文。必须加 `networkSecurityConfig` 且只放行 `192.168.31.1` |
| **2** | **指定频段被系统直接驳回**（最致命） | 连接请求 **20 毫秒**就失败，压根没开始扫描 | App 里 `specBuilder.setBand(ScanResult.WIFI_BAND_24_GHZ)`。安卓 Wi-Fi 框架不保证支持指定频段，不支持时直接 `Rejecting` 并回调 `onUnavailable()`。系统日志原文：`E WifiNetworkFactory: Requesting specific frequency bands is not yet supported. Rejecting`。SSID + 密码已足够匹配，**不要指定频段** |
| **3** | **WiFi 指令时序错** | 设备热点没起，或起了但手机连不上 | ① 真机成功实现顺序为 `0x36` 开 Wi-Fi → `0x37` 设 AP 账号 → `0x39` 切换 AP 模式；② `0x37` 必须早于 `0x39`（有厂家 2026-08-07 日志支持），`0x36` 虽包含在成功实现中但必要性未做控制变量验证；③ `0x39` 一收到 Response 就去连热点，而 Response 只代表"模式切换被接受"，不代表热点能连 |
| **4** | **列表解析把垃圾当文件名** | HTTP 通了也 404 或 0 个文件 | 纯文本兜底对任何非空 body 都返回非空列表，把 `/files/?C=N;O=D`、`../` 当文件名拼下载 URL；且丢了 `/files/` 前缀 |
| **5** | **`Content-Length` 不可信 + 连接不关** | 下载卡死或永远收不完 | 设备返回的 `Content-Length` 是 4~8 GB 级的乱值，且响应发完不关连接。**不能按 Content-Length 收尾**，改用扫 JPEG 结束符 `FF D9` 定界，超时兜底 |
| **6** | **录像在设备上是目录，不是文件** | `GET /files/xxx.mp4` 一律 404 | 录像存为 `video-<时间戳>/` 目录，内含 `<ts>.mp4` + `frame-<ts>.txt` + `gyro-<ts>.txt`。必须请求**裸目录名**，走 `fileser_send_dir` 服务整体发出。另外 `/media/` 是下载模式（mode 2）专用，**AP 模式下根本不监听** |

三个次要的坑：

- `WifiFileDownloader.start()` 在 API 21–28 分支里发完连接请求立刻 `postError("当前手机系统版本过低")`。
- `fetchFileList()` 把 HTTP 404 和连接不上混为一谈，都会报"无法连接设备"，把排查方向带偏。
- `handleDeviceReport()` 把 `0x11` 的 TLV `0x01` 当成 AP SSID，但协议表里 `0x01` 是**电量**；AP 账号要用 `0x10` 查询的 TLV `0x14`。

---

## 二、正确时序（真机成功实现顺序）

```
手机                                  眼镜(BLE)                    眼镜(V821)
 |  0x2F 时间同步  ------------------->  |  写 RTC                       |
 |  0x30 拍照      ------------------->  |  --------------------------->  拍一张
 |  等响应 0x00 + 等 1.2s 落盘           |                              |  (文件写入 /mnt/UDISK)
 |  0x36 打开 WiFi -------------------->  |                              |
 |  0x37 设 SSID/PWD(立即生效) -------->  |                              |
 |  0x39 切 AP 模式 ------------------->  |  --------------------------->  起热点
 |  <------------------ 0x11 TLV 0x10=1  |  热点就绪上报（关键！）        |
 |  连热点 AIAP → 等 DHCP 拿到 IPv4       |                              |
 |  GET /files/  ---------------------->  |  --------------------------->  httpd
 |  逐个 GET /files/xxx.jpg  ----------->  |  --------------------------->  读文件
 |  录像：GET /files/video-<ts>  ------->  |  --------------------------->  fileser_send_dir
 |  调试阶段保留设备文件                 |                              |  不发删除/清空
 |  0x36 关 WiFi  --------------------->  |                              |
```

三个容易踩的点：

1. **`0x37` 必须在 `0x39` 之前**（有厂家 2026-08-07 日志支持）。`0x36` 包含在 2026-12-18 真机成功实现中，但其是否不可缺少没有控制变量实验验证；当前源码在 `0x36` 失败时捕获异常并继续。
2. **必须等 `0x11` 的 TLV `0x10 = 0x01`**（热点启动成功上报）。收到 `0x39` 的 Response 只代表指令被接受。
3. **连上热点后还要等 DHCP**。`onAvailable` 回调时通常还没拿到 IP，立刻发 HTTP 会 `ConnectException`。

设备实测参数（历史测试配置）：SSID `AIAP`、2.4 GHz、信道 2412、密码 `12345678`、设备 IP / 网关 `192.168.31.1`、BLE 名 `SZ-AIglass_281C`。该密码仅是历史测试值，不是真实用户凭据，不要直接用于正式环境。

> **源码一致性**：当前 `GlassesFlow.startAp` 的实际顺序为 `0x36 → 0x37 → 0x39`，与真机成功实现一致；提交 `fdc8f5a` 已采用该顺序，`fa9f387` 仅执行 `git mv`，未改变实现。

---

## 三、代码位置与用法

四个类已合并进工程内部，路径 `android-app/app/src/main/java/com/clj/blesample/glasses/`，与 `MainActivity` 同源一处，不再有外部引用。

| 文件 | 职责 |
|---|---|
| `GlassesProtocol.java` | 组帧/解帧、TLV、所有指令构造（含 `0x34` 删除、`0x35` 清空、`0x10` 查询、`0xA0` 上电） |
| `GlassesBleClient.java` | `FFF2` 订阅与 MTU 串行就绪、分包重组、严格 `Cmd + Seq` 配对、写失败及超时取消 |
| `GlassesApDownloader.java` | 连 AP、等 IPv4、列表解析、下载校验；只允许 `192.168.31.1:80`，不同网关明确报错；JPEG 靠 `FF D9` 定界 |
| `GlassesFlow.java` | 编排（唯一入口）：同步、拍摄、探测列表、取回文件 |

调用三行：

```java
GlassesFlow flow = new GlassesFlow(this, bleDevice);   // bleDevice 来自 FastBle 连接回调
flow.deleteAfterDownload = false;
flow.maxFiles = 1;
flow.open(stateListener);
```

收到 `onReady()` 后在点击事件里：

```java
flow.captureAndFetch(GlassesFlow.Media.PHOTO, 0, listener);
flow.captureAndFetch(GlassesFlow.Media.AUDIO, 3, listener);  // 0 默认 3 秒
flow.captureAndFetch(GlassesFlow.Media.VIDEO, 5, listener);  // 5 秒
```

流程会**自动补一条停止指令**——不发停止，mp4/opus 不封头，目录里根本看不到文件。

**清单与网络安全配置**（这就是问题 1，否则原样复现）：`android-app` 已合入全部权限与 `network_security_config`，要求 Android 10+；Android 12+ 先请求蓝牙权限再访问适配器，Android 13+ 请求附近 Wi-Fi 权限。只放行 `192.168.31.1`，不要给正式 App 开全局明文 HTTP。

---

## 四、构建与装机

```powershell
$env:JAVA_HOME = 'D:\Androidcstudio\jbr'
$env:ANDROID_HOME = 'D:\AndroidSDK'
cd D:\MuseumGlasses\app\android\android-app
.\gradlew.bat clean assembleDebug --offline --console=plain
```

- **必须带 `clean`**。增量编译会因缓存报假错（`程序包 GlassesFlow 不存在` 这类），看起来像代码问题，实际是缓存脏。
- 产物 `app\build\outputs\apk\debug\app-debug.apk`，约 11.9 MB。
- 包名 `com.clj.blesample.hardwaredebug`，入口 `com.clj.blesample.MainActivity`，应用名"眼镜联调（保留文件）"，不替换厂家原 App。

装机：

```powershell
& D:\AndroidSDK\platform-tools\adb.exe -s <手机序列号> install -r .\app\build\outputs\apk\debug\app-debug.apk
```

---

## 五、真机操作步骤

1. 眼镜接电池、长按按键开机；手机开蓝牙。
2. App 内点"开始扫描"，授权附近设备 + 精确位置，连 `SZ-AIglass_281C`。
3. 等界面显示"蓝牙就绪"（`FFF2` 订阅成功 + MTU 处理完成），按钮才可用。
4. 点"同步手机时间"，再点"拍照（先同步时间）"。
5. 点"探测设备文件列表"或"取回最新 1 张照片"，按提示授权附近 Wi-Fi 并确认连接 `AIAP`，等 DHCP 和 HTTP。
6. 播放/查看：文件在 **App 专属目录** `Android/data/com.clj.blesample.hardwaredebug/files/AIGlasses/`，系统"文件管理"里看不到，要用 App 内入口打开。
7. 录像 5 秒、录音 3 秒，各自自动补停止指令。
8. 正常完成或失败都会尝试关设备 Wi-Fi 并解绑手机 AP。**操作中不要直接退出控制页**——退出会取消请求并解绑，不再发 BLE 指令，无法保证设备 Wi-Fi 已关。

注意：插上 USB（白色夹子）时 BLE 扫不到设备，两者硬件互斥；电池必须接着才能开机；白色接插件是 USB / 烧录口，不是电源。

---

## 六、目录结构

```text
MuseumGlasses/
├─ app/
│  ├─ android/
│  │  ├─ android-app/             可安装硬件联调工程，唯一源码所在地（本目录）
│  │  │  ├─ app/src/main/java/com/clj/blesample/
│  │  │  │  ├─ MainActivity.java、AIGlassesActivity.java 等界面
│  │  │  │  └─ glasses/           四个链路核心类
│  │  │  ├─ FastBleLib/           BLE 基础库模块
│  │  │  └─ README.md             本文件（结论与操作）
│  │  └─ product-app/README.md    未来正式产品 App 说明，本次不创建产品工程
│  └─ web/                        手机网页（由后端 /app/ 提供）
├─ server/                        FastAPI 后端
├─ glasses/                       原眼镜实验客户端与模拟器
└─ docs/                          规范化工程文档
```

`android-app` 是独立可构建工程。原 `report/`、`_doc.txt` 等历史联调附件不在当前整理后的目录中，不要假设其存在，也不要当作构建产物清理。

---

## 七、已验证与已知限制

**已验证**（2026-12-18 真机）

- 照片 615,191 B，MD5 与设备端原件一致
- 录音 4,096 B，MD5 `E8F1DF053D67DC4B98BE5CFCF140C8E3`，与设备原件一致
- 录像 8,081,381 B
- 三者的 BLE 指令、热点建立、DHCP、HTTP 下载、手机端落盘全链路通过

**已知限制**

1. **录像尾部带姿态文本**——设备把 `frame-<ts>.txt`、`gyro-<ts>.txt` 拼在 mp4 数据后面（约 180 KB），播放器通常能忽略，但文件尾部不是干净的 MP4。App 内的自动截断尚未实现。
2. **录音 `.opus` 头是 `4B 41`（`KA`）而非标准 `OggS`**，手机自带播放器能否直接播放未验证。
3. **删除设备文件未实现**——设备有 `POST /files/deletefile`，App 侧走 BLE `0x34`，代码写了但没在真机验证过。当前默认"取回后不删"，设备文件会持续累积。
4. **不做模型上传**——本 App 不接后端 `/api/ask`，不要把它当作"拍照 + 识别"已贯通。
