# 设备与运行观测记录

本目录存放两类东西：

- `*.log`：原始输出（后端、模型下载、全量抓取），体积大、不进 Git。
- `README.md`（本文件）：从日志里筛出来的**值得留证的观测**，按时间正序，新增追加到末尾。

只记能复现、或能在原始 `.log` 里找到的观测。分析结论写在各正式文档里，这里只留证据与它当时的含义。

格式：**日期 / 场景 / 观测 / 含义 / 结论**；判断不了的写"推测"。

---

## 2026-12-08 V821 内存与网络接口实测

- **场景**：USB 登录 V821（Tina Linux，Linux 5.4.220 riscv32）。
- **观测**：
  - 系统可用总内存约 **22.4 MiB**（标称 SiP DDR2 64 MB，差额为 bootloader/内核/CMA/多媒体预留）。
  - 网卡只有 `lo`，没有 wlan0。
  - Wi-Fi 初始化日志出现 `no pair rpmsg endpoint`。
- **含义**：
  - 22.4 MiB 可用内存决定这台设备**跑不了任何模型**，模型必须在电脑上。
  - 只有 `lo` 说明当时 Wi-Fi 网卡没被拉起，必须先用 BLE 指令开 WiFi 网卡才出现。
  - `rpmsg` 是 Linux 核间通信通道；该行表示这条通道没配上对端。
- **结论**：三条都是**正常现象，不是故障**。V821 的 Linux 里看不到蓝牙 `hci` 打印同样正常——蓝牙协议栈跑在独立的杰理 JL7018 固件里，不在 V821 上；**不能用 V821 日志没有 `hci` 推断 BLE 未启动**。

## 2026-12-10 80 端口未监听

- **场景**：早期真机探测设备端口。
- **观测**：记录为 80 端口未监听。
- **含义**：当时无法通过 HTTP 取文件。
- **结论**：该记录已被 2026-12-18 实测覆盖——AP 模式下 httpd 确实在 80 提供 `/files/`；当时的失败原因是 AP 尚未真正启动，不是设备没有 httpd。判断以 12-18 为准。

## 2026-12-18 构建假错：`程序包 GlassesFlow 不存在`

- **场景**：`android-app` 增量编译。
- **观测**：编译报 `程序包 GlassesFlow 不存在` 一类错误，代码本身没改坏。
- **含义**：Gradle 增量缓存脏。
- **结论**：**必须带 `clean`**（`gradlew.bat clean assembleDebug`），否则会误判成源码问题。

## 2026-12-18 联调工程六个真因（原始报错）

- **场景**：华为 ELS-AN00 / Android 12，`android-app`（包名 `com.clj.blesample.hardwaredebug`）取回照片失败。
- **观测**：
  1. `IOException: Cleartext HTTP traffic to 192.168.31.1 not permitted`
  2. `E WifiNetworkFactory: Requesting specific frequency bands is not yet supported. Rejecting`，约 20 ms 内回调 `onUnavailable()`
  3. 设备热点不起，或起了连不上（`0x36`/`0x37`/`0x39` 顺序问题）
  4. HTTP 通了仍 404 或 0 个文件（列表解析把 `?C=N;O=D`、`../` 当文件名）
  5. 下载卡死：`Content-Length` 是 4～8 GB 级乱值，且响应发完不关连接
  6. `GET /files/xxx.mp4` 一律 404
- **含义**：六个问题叠加，不是单一 bug。
- **结论**：对应修法（`network_security_config` 只放行、不指定频段、`0x36→0x37→0x39` 并等 `0x11` TLV `0x10=1`、JPEG 扫 `FF D9` 定界、录像请求裸目录名）见 `docs/TROUBLESHOOTING.md` 与 `app/android/android-app/README.md`。

## 2026-12-18 取回链路验收数据

- **场景**：全程不开 USB，BLE 指令 → 设备热点 → HTTP 取回。
- **观测**：照片 615,191 B（MD5 与设备一致）；录音 4,096 B（MD5 `E8F1DF053D67DC4B98BE5CFCF140C8E3` 一致）；录像 8,081,381 B。
- **含义**：三类文件取回均通。
- **结论**：链路成立。已知残留：录像尾部约 180 KB 是 `frame-<ts>.txt`/`gyro-<ts>.txt` 姿态文本；录音 `.opus` 头为 `4B 41`（KA）非 `OggS`。

## 2026-12-22 识别分数公式错误

- **场景**：同一张眼镜实拍，直接算余弦与经 Chroma 查询后代码算出的分数对不上。
- **观测**：直接算余弦 `0.7312`，代码给出 `0.4624`；`2 - 2×0.7312 = 0.5376`，`1 - 0.5376 = 0.4624`，完全吻合。
- **含义**：该 collection 为 `hnsw.space=l2` 且向量已 L2 归一化，返回的是**平方欧氏距离** `d² = 2 - 2·cos`，原代码按 `sim = 1 - dist` 换算错了。
- **结论**：`server/engine.py` 改为 `1 - dist/2.0`；`server/config.py` 本地阈值由 `0.75/0.55` 下调为 **`0.68/0.50`**。修后同一图返回 `confidence=0.731`。两份文件各留 `.bak`。

## 2026-12-23 `cublas64_12.dll` 缺失（易误判 GPU 不可用）

- **场景**：单独运行 whisper 测试脚本。
- **观测**：`Library cublas64_12.dll is not found`。
- **含义**：进程里没先 `import torch`，CUDA 运行时 DLL 未载入，ctranslate2 找不到 cublas。
- **结论**：**不是 GPU 不可用**。服务里 torch 最早导入，因此不受影响；不要用裸脚本测 ASR，否则会误判。

## 2026-12-23 本地 ASR 从未可用 → 已修

- **场景**：`local` 模式语音提问。
- **观测**：`~/.cache/huggingface/hub` 不存在；`data/models` 只有 bge-m3 / clip-vit-base / qwen3-1.7b；首次调用需联网下 484 MB 而 HF 不可达；`engine.py` 失败后把 `_asr_error` 缓存住，不重启永不重试。
- **含义**：不是参数问题，是**模型从未下载成功**。
- **结论**：改走 hf-mirror 下载到 `data/models/faster-whisper-small`（`model.bin` 461.1 MB，共 463.7 MB，89 秒），`start_server.bat` 增加 `set MUSEUM_ASR_MODEL=...`（未改 Python 代码，`config.py` 本就支持本地路径）。实测：加载 3.8 s；2.4 s 音频纯推理 1.04 s；`/api/asr` 4 s 音频 4.0 s 出字；`/api/ask` 带音频全链路 8.39 s（asr 3.7 + llm 1.98 + tts 2.71）；`/api/health` 显示 `asr=loaded`。

## 2026-12-23 两个模式不能同时启动

- **观测**：`OSError: [Errno 10048]`，8000/8443 被占用。
- **含义**：两模式端口相同，互斥。
- **结论**：切换模式必须先停当前后端。当天 gateway 的 banner、隧道、Key、索引均已通过，仅因端口被 local 占用而 bind 失败。

## 2026-12-23 产品 App 四个根因

- **场景**：`product-app`（`com.museumglasses.guide.demo`）首轮真机。
- **观测**：
  1. 扫描一直 0 个设备。
  2. 设备对象里名字全为 null。
  3. `0x36` 频繁超时。
  4. 时间同步失效，取回的照片在 `media.config` 里是 `197001010800xxxxx.jpg`。
- **含义**：
  1. `BLUETOOTH_SCAN` 缺 `usesPermissionFlags="neverForLocation"`，系统直接丢弃扫描结果——`dumpsys bluetooth_manager` 的 `AppScanStats` 结果数为 0，补上后为 2106。
  2. 眼镜广播只有 AD `0xFF` + 厂商 ID `0xB822`，不含名字字段，`getName()` 恒为 null，需要 MAC 兜底 + 三重识别。
  3. 超时 8 秒不够，改 18 秒 + 一次重试。
  4. 眼镜电量 8% 时时间同步失效、拍照不落盘；另拍照后 `delay(1200)` 不足，需 2500 ms。
- **结论**：这四条与 12-18 那六个根因**不是同一批**，`android-app` 的经验不能直接套到产品 App。

## 2026-12-23 华为 logcat 可用窗口只有约 25 分钟

- **观测**：手机 logcat 缓冲仅保留约 25 分钟；且产品 App 自身 `Log.*` 完全不入缓冲（`CaptureSession`、`GlassesBle` 标签 0 条）。
- **含义**：事后无法从 logcat 复原业务过程。
- **结论**：端到端结果只能靠 `history.json` 的时间戳与字段推断；需要过程证据时必须在现场同步抓取。

## 2026-12-23 端到端全链路成功（产品 App）

- **观测**：`history.json` 最新一条 `createdAt=1797991779402`，照片 `20261223100831991.jpg`，`glassesPhotoDeleted=true`；识别为「竹根雕牧童臥牛」，讲解、音频、文字追问、语音追问均正常。
- **含义**：拍照 → BLE → 热点 → HTTP 取回 → 上传后端 → 识别 → 生成 → 播放 → 语音追问，全链路无失败。
- **结论**：产品 App 侧链路成立。已知体验限制：无取景框（盲拍）、每轮 15–25 秒、第一版无后台保活。

## 2026-12-23 Gradle 构建冲突

- **观测**：
  - 直接跑 `gradlew.bat` 撞 `C:\Users\Mr right\.gradle\init.d\mirrors.init.gradle` 与工程 `settings.gradle.kts` 的 `RepositoriesMode.FAIL_ON_PROJECT_REPOS` 冲突。
  - 把 `D:\_gradle_home\caches` 做成 junction 复用时报 `FileExistsException ... instrumented\classes already exists`。
- **含义**：全局 init 脚本注入了仓库配置，与工程"禁止项目级仓库"策略互斥。
- **结论**：必须给独立 `GRADLE_USER_HOME`（真实空目录，不能 junction），命令见 `docs/DEPLOYMENT.md`。增量编译约 25–36 秒。