# 观物 · 博物馆智能讲解眼镜

拍照识别展品 → 检索展品资料 → 生成中文讲解 → 播放语音，并支持语音追问和手机网页联动。

当前维护对象是本仓库内的 `MuseumGlasses-v2/server/` 和 `hardware-debug/android-app/`。根目录 `server/` 与仓库外的 `D:\MuseumGlasses-v2\` 是历史版本，保留不动；启动时不要选错目录。

## 先看这里：运行哪一部分

| 我要做什么 | 打开哪里 | 成功标准 |
|---|---|---|
| 在电脑上生成真实讲解、识图、转写和播报 | `MuseumGlasses-v2/server/start_gateway.bat` | `/api/health` 显示 `mock=false`、`models.backend=gateway`，网页能生成讲解 |
| 在手机浏览器看讲解、手选展品或自行上传 | 同一个电脑后端提供的 `/app/` | 手机与电脑在受控网络内，通过可信 HTTPS 访问；不要求连接眼镜 |
| 用安卓手机控制眼镜并取回媒体 | `hardware-debug/android-app/` 的调试 APK | 扫描并连接已确认的 JL7018 → 蓝牙就绪 → V821 新文件落盘 → 热点 HTTP → 手机能打开文件 |
| 无硬件、无模型凭据，仅预览旧网页流程 | `MuseumGlasses-v2/server/start_mock.bat`；需要时用 `glasses/glasses_sim.py` | `/api/health` 显示 `mock=true`；输出为模拟数据，不算真实识别或联调 |
| 保留原运行方案 | `MuseumGlasses-v2/server/start_server.bat` | `local`，需要本机模型、旧索引和依赖；原资产保留，未做全量实机复验 |

**网页和原生调试 APP 是两个入口。** 手机浏览器走电脑后端；调试 APP 走 `手机 → BLE → JL7018 → V821` 发指令，文件从 V821 热点通过 HTTP 取回。APK 不会自动把照片/录音提交给后端，也不承担讲解播放。旧 `glasses/` 脚本是另一条连电脑的实验路径，不能把它当成这套厂家固件和 BLE/AP 已经打通。

## 项目结构

```text
D:\MuseumGlasses\
├─ MuseumGlasses-v2/              正在维护的网页、后端和原眼镜实验客户端
│  ├─ app/                       网页（index.html、Web App manifest）
│  ├─ server/                    FastAPI，启动入口、配置和模型适配
│  │  ├─ main.py / config.py      API、静态网页、模式和数据路径
│  │  ├─ engine.py / qa.py        原引擎、展品资料与讲解逻辑
│  │  ├─ gateway_client.py        统一模型请求、重试、超时和响应限额
│  │  ├─ gateway_engine.py        统一识图检索、讲解、ASR 和 TTS
│  │  ├─ gateway_index.py         统一索引加载与验证
│  │  ├─ run_gateway.py / gateway_tunnel.py  本机运行与 SSH 隧道
│  │  └─ gateway_runtime/         gateway 正式运行缓存和证书，不是源资料
│  ├─ glasses/                   原设备 Shell 客户端、电脑桥接与模拟器
│  └─ docs/                      原硬件记录，推测项以实机为准
├─ hardware-debug/               安卓原生 APP 和厂商硬件联调
│  ├─ android-app/               Android Studio 工程；app/ 界面，FastBleLib/ BLE 库
│  ├─ src/android/               APP 编译共享的协议、BLE、AP 下载和流程 Java
│  ├─ _ref/                      原厂参考工程，只读保留
│  └─ scripts/、tests/、report/   V821 取证脚本、回归用例、测试证据
├─ knowledge_base/               raw_text/ 原文；chunks/ 文本块；images/ 展品图片
├─ models/                       原本地模型权重
├─ vector_db/                    旧 images/、sculptures/ 和独立的新 gateway 索引
├─ scripts/                      资料工具、建库和后端测试脚本
├─ test_output/                  后端测试产物，与正式运行数据分开
└─ server/                       根目录历史后端，不是当前启动入口
```

日常维护：改网页用 `MuseumGlasses-v2/app/`；改 API 或模型对接用 `MuseumGlasses-v2/server/`；改手机按钮用 `hardware-debug/android-app/app/`；改 BLE 帧或下载流程用 `hardware-debug/src/android/`（不是 `_ref/`）。新资料进知识源目录，先建候选索引、测试再激活，不手改旧库或正式索引。APK 输出位于 `hardware-debug/android-app/app/build/outputs/apk/debug/`；手机取回的文件在该 APP 专属存储，和 V821 的 `/mnt/UDISK`、后端缓存是三处不同位置。

## 日常使用

1. **后端**：从本仓库根目录按下方 [启动说明](#启动当前电脑的后端) 启动 `start_gateway.bat`，交互输入凭据，窗口保持开启。已有可用正式索引时日常启动**不用重建**。
2. **电脑/手机网页**：电脑打开 `http://localhost:8000/app/`；手机使用本机真实局域网地址及可信 HTTPS 的 `/app/`。先手选一个展品验证讲解与音频，再用公开样例图或短录音验证识别/追问。电脑开机不等于后端运行：`Invoke-RestMethod http://127.0.0.1:8000/api/health` 连接被拒绝时先检查启动窗口。
3. **眼镜联调**：用数据线接安卓手机并开启 USB 调试，V821 调试口也可同时接电脑。按 [硬件联调 APK 安装与操作](hardware-debug/README.md#八可安装联调-app-操作) 安装独立 APK。手机开蓝牙，眼镜的 JL7018 进入可连接状态；找到已确认的广播名或地址后连接，进入“AI眼镜”等待蓝牙就绪，再依次同步时间、拍摄、开启手机 Wi-Fi、请求并取回文件。开发联调不删除设备媒体、不刷固件。可用 USB 验证 V821 是否新增媒体，但这不代替 BLE 或热点验证。
4. **退出**：后端用启动窗口中的 `Ctrl+C` 正常停止；结束眼镜下载后等 APP 完成清理，再退控制页。不要按旧记录结束不明进程，不同时运行两个默认端口的后端。

### 接口速查

| 地址 | 用法 |
|---|---|
| `GET /api/health`、`GET /api/artifacts` | 运行模式/索引健康；浏览展品及是否有识别图库 |
| `POST /api/ask` | `multipart/form-data`。`image`（图片）、`audio`（短录音）可选；`question`（文字）或 `artifact_name`（手选展品）可按需传入。默认返回 JSON，部分响应含 `audio_url`；`response=audio` 可返回音频。不会直接理解视频 |
| `POST /api/asr` | multipart 文件字段为 `audio`，返回转写 |
| `POST /api/speak?format=wav` | JSON `{"text":"欢迎参观博物馆。","persona":"expert"}`，返回音频字节；省略 `format` 默认为 MP3 |
| `GET /api/history`、`/ws` | 网页历史和状态联动；目前不按用户隔离，不对公网开放 |

### 最新真机进度

**2026-12-18：V821 取文件链路已全部打通。** 照片、录音、录像三类都能在手机端取回，不依赖 USB/ADB。

| 类型 | 请求路径 | 设备行为 |
|---|---|---|
| 照片 | `GET /files/` | 直接返回最新一张 JPEG 原始字节 |
| 录音 | `GET /files/<文件名>.opus` | 按名字取根目录文件 |
| 录像 | `GET /files/video-<时间戳>` | `fileser_send_dir`，把整个目录发出来 |

关键点：`/files/` 才是设备在 AP 模式下的文件服务；`/media/` 是下载模式专用，AP 模式下根本不监听。设备 `Content-Length` 报的是假值且发完不关连接，图片靠扫 `FF D9` 收尾，音视频靠读超时收尾。设备 `media.config` 里的录像名是目录名 `video-<ts>`，不带扩展名。

历史记录（2026-12-10，已过时）：当时 APK 已装在华为 ELS-AN00，BLE 扫描通过，但拍摄、录音录像、AP 下载均未验收，设备 80 端口未监听。

## 两种运行模式

| 项目 | 原本地模式 `local` | 研究院统一服务模式 `gateway` |
|---|---|---|
| 图像嵌入 | CLIP | `qwen3-vl-embedding-2b` |
| 文本嵌入 | BGE-M3 | 同上，图文均为 2048 维 |
| 语音识别 | faster-whisper | `qwen3-asr-1.7b` |
| 讲解生成 | Qwen3-1.7B，或原有可选 API 配置 | `qwen3.8-27b` |
| 语音合成 | edge-tts（外部服务） | `qwen3-tts-1.7b`，统一 default 音色 |
| 启动入口 | `server/start_server.bat` | `server/start_gateway.bat` |
| 原权重与旧库 | 保留原路径 | 不加载或改写原权重、旧库 |
| 故障策略 | 原模式行为 | 明确报错，不静默回退到本地模型或第三方云 |

这里的“本地处理”是指数据在经批准的自管计算环境中处理，**不要求一定在同一台电脑，更不是让眼镜运行模型**。研究院自管模型可以承担这部分工作，前提是确认访问控制、传输保护和数据留存规则。

硬件分为全志 V821（Tiny Linux，拍摄与文件服务）和独立杰理 JL7018（手机 BLE 透传）；V821 没有 `hci` 不能证明独立 BLE 未启动。2026-12-08 USB 实测 V821 系统总内存约 22.4 MiB，仅有 `lo`，Wi-Fi 初始化日志提示 `no pair rpmsg endpoint`。原手机网页保留；厂家 FastBle 安卓 APP 的独立联调工程与操作见 [hardware-debug/README.md](hardware-debug/README.md)，原压缩包及 `_ref/` 不改动。

## 目录与数据隔离

| 路径 | 作用 |
|---|---|
| `MuseumGlasses-v2/server/` | FastAPI、原本地引擎、新网关客户端与引擎、启动入口 |
| `MuseumGlasses-v2/app/` | 原手机网页，本次未改动 |
| `MuseumGlasses-v2/glasses/` | 原眼镜客户端、模拟器与桥接脚本，本次未改动 |
| `models/` | 原 CLIP、BGE-M3、Qwen 权重，保留 |
| `vector_db/images/`、`vector_db/sculptures/` | 原 Chroma 库，重建工具仅通过 SQLite 只读读取 |
| `vector_db/gateway-qwen3-vl-embedding-2b/` | 新 2048 维索引，构建批次独立存放 |
| `MuseumGlasses-v2/server/gateway_runtime/` | 统一模式的照片、音频和证书，不混入本地模式缓存 |
| `knowledge_base/images/` | 用于重建的公开展品图片；不读取游客 captures 或 glasses/pulled |
| `scripts/rebuild_gateway_index.py` | 重新嵌入、断点恢复、验证与显式激活 |
| `scripts/test_gateway_*.py` | 离线回归与真实接口案例 |
| `test_output/gateway/` | 本次测试记录与原资产指纹，已忽略入 Git |

原数据为 672 个文本块、469 个不同文本展品名和 28 张图片。图像标签含“竹雕獸面紋貫耳壺证明”这一命名变体，新库将其明确对应到已有正文名称，原库不变。图库覆盖范围很小，不能把有文字资料的所有展品都当成可拍照识别的展品。

## 安全访问研究院模型

指南给出的公网 HTTP 入口不能保护明文密钥和请求内容。本项目统一模式仅接受 **HTTPS** 或 **本机回环 HTTP 隧道入口**，拒绝公网明文 HTTP，并禁止跟随重定向携带密钥。

已验证的连接方式：

```text
眼镜 / 手机 → 当前电脑 FastAPI → 本机回环端口 → SSH 加密通道
                                                ↓
                               研究院服务器 127.0.0.1:4000/v1
```

SSH 使用系统已有 `known_hosts` 校验主机身份，不自动信任未知主机，不关闭证书校验。首次在其他电脑上使用时，需要向管理员核对 SSH 主机指纹。不能把任意本地 HTTP 代理自动视作可信隧道。

项目 Key 和 SSH 密码通过交互输入或进程环境提供，不写入源码、README、浏览器或测试报告；不要把真实凭据填进示例配置并提交。

## 启动当前电脑的后端

需要 Python 3.11 或更高版本。统一模式依赖单独列在 `MuseumGlasses-v2/server/requirements-gateway.txt`，不要求本机装 CUDA 或加载 torch/llama.cpp 权重。

```powershell
& 'D:\Anaconda3\envs\museum\python.exe' -m pip install -r .\MuseumGlasses-v2\server\requirements-gateway.txt
```

完成索引重建、案例测试和激活后，双击：

```text
D:\MuseumGlasses\MuseumGlasses-v2\server\start_gateway.bat
```

依次输入项目 API Key 和 SSH 密码。脚本读取原 `python_path.txt`，也可通过 `MUSEUM_PYTHON` 指定解释器；默认连接已提供的 SSH 主机和账号。不要与占用相同端口的旧服务同时启动。

- 本机页面：`http://localhost:8000`。
- 手机页面：`https://电脑IP:8443`，证书仍为自签名，正式使用应分发可信证书，不能把忽略证书告警当作安全措施。
- 眼镜仍使用原协议和 HTTP 8000 端口；电脑与眼镜间的链路并不会因为 SSH 隧道而自动加密。
- `start_gateway.bat --check` 仅检查模型权限及已激活索引，然后退出。
- 没有有效 Key、隧道或完整索引时启动失败并给出原因，不伪装成功。

如管理员提供了 HTTPS 网关，可设置 `MUSEUM_GATEWAY_BASE`，然后直接运行 `run_gateway.py`，不传 SSH 参数。

## 重建与先测后用

图像和文本必须重新嵌入。不能把旧 CLIP/BGE 向量直接放入 Qwen 的 2048 维集合；图片预处理与服务模型变化后也应重新建库。

1. 在独立终端建立隧道，保持窗口开启：

   ```powershell
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\MuseumGlasses-v2\server\gateway_tunnel.py --host 183.36.243.124 --user zhong
   ```

2. 在构建终端交互读取 Key，避免凭据进入命令历史：

   ```powershell
   $env:LITELLM_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host '项目 API Key' -AsSecureString)).Password
   $env:MUSEUM_GATEWAY_BASE = 'http://127.0.0.1:14000/v1'
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\rebuild_gateway_index.py --help
   ```

3. 在仓库根目录 `D:\MuseumGlasses` 运行构建，保存输出的 `build_id`。默认不激活；每条向量先保存 checkpoint，再写新库。

   ```powershell
   $env:PYTHONUTF8 = '1'
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\rebuild_gateway_index.py
   # 中断后输入原 build_id，严格复用同一来源和预处理：
   $buildId = Read-Host '构建输出的 build_id'
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\rebuild_gateway_index.py --resume $buildId
   ```

4. 仅在构建显示 ready 后启动候选后端。测试终端也需提供同一隧道地址和进程内 Key；以下环境变量只作用于当前终端。

   ```powershell
   $env:MUSEUM_BACKEND = 'gateway'
   $env:MUSEUM_MOCK = '0'
   $env:MUSEUM_GATEWAY_INDEX = "D:\MuseumGlasses\vector_db\gateway-qwen3-vl-embedding-2b\$buildId"
   $env:MUSEUM_RUNTIME_DIR = 'D:\MuseumGlasses\test_output\gateway\runtime'
   & 'D:\Anaconda3\envs\museum\python.exe' -B -m uvicorn main:app --app-dir .\MuseumGlasses-v2\server --host 127.0.0.1 --port 8001
   ```

5. 在另一终端运行下方离线测试和真实案例，测试服务仍保持开启。所有真实案例仅使用公开资料和合成媒体。

   ```powershell
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8001 --output .\test_output\gateway\live-results.json
   ```

6. 全部验收通过后，在有 Key 的构建终端显式激活；已完成批次不会重复调用嵌入模型。先用 Ctrl+C 停止候选服务，取消测试路径，然后启动正式入口。

   ```powershell
   & 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\rebuild_gateway_index.py --resume $buildId --activate
   Remove-Item Env:MUSEUM_GATEWAY_INDEX, Env:MUSEUM_RUNTIME_DIR -ErrorAction SilentlyContinue
   .\MuseumGlasses-v2\server\start_gateway.bat
   ```

   `start_gateway.bat` 自建隧道；使用它之前先关闭第 1 步的独立隧道，避免 14000 端口冲突。退出后可 `Remove-Item Env:LITELLM_API_KEY` 清除当前终端 Key。

### 构建批次与缓存怎么管理

- 每个新批次目录包含 `sources.json`、`checkpoints/`、Chroma 数据、`manifest.json` 和 `ready`。不要修改里面的文档、向量或摘要；校验不通过就拒绝启动。manifest 分别记录原始 checkpoint 和实际落库向量摘要，容许建库时 float32 归一化的微小舍入，但 ready 后实际向量摘要仍严格校验。
- 建库保留逐条 checkpoint，完成后从已校验 checkpoint 做一次整集合写入，使 Chroma 1.5.9 的尾批也持久化；不重复请求模型。加载和激活只做校验，不自动修补或重试掩盖坏库。
- `active.json` 是显式激活指针，不是数据库。不要手改；需要切回先前已验收的批次时，用它的 `build_id` 执行上面的 `--resume ... --activate`。
- 当前正式批次为 `20261129T032653Z-37099ef6a812`。先前测试批次 `20261129T030159Z-310b15d38bad` 保留作来源追溯，未改写；正式批次复用其已校验的 700 条 checkpoint，在新目录完成持久化修复，不增加模型调用。
- 中断批次保留以便续跑；新模型、原始资料或预处理变了，应建立新批次而不是篡改旧 checkpoint。不要清理正在使用的批次。
- 测试输出在 `test_output/gateway/`，测试缓存在其 `runtime/`；正式缓存在 `MuseumGlasses-v2/server/gateway_runtime/`。两者均不应提交 Git，不存项目 Key 或 SSH 密码。
- 正式缓存按原逻辑保留最近 200 个文件，并非按时间自动删除。清理自己的测试缓存前先停测试服务；有游客数据的历史缓存应按单位留存要求处理，不能擅自批量删除。
- `models/`、原 `vector_db/images/`、`vector_db/sculptures/` 和外部 `D:\MuseumGlasses-v2/` 不在本次清理范围。

环境变量：

| 变量 | 含义 |
|---|---|
| `MUSEUM_BACKEND` | `local`（默认）或 `gateway`；统一启动器显式设置 gateway 并关闭 mock |
| `LITELLM_API_KEY` | 项目专用 Key，仅后端使用 |
| `MUSEUM_GATEWAY_BASE` | 默认 `http://127.0.0.1:14000/v1`，必须通过可信隧道提供 |
| `MUSEUM_GATEWAY_INDEX` | 测试候选索引路径；不设置则读取 active 指针 |
| `MUSEUM_RUNTIME_DIR` | 隔离运行缓存位置 |
| `MUSEUM_GATEWAY_TIMEOUT` | 单次网络响应等待，默认 45 秒 |
| `MUSEUM_GATEWAY_CONF` / `MUSEUM_GATEWAY_GUESS` | 新模型独立识别阈值，不继承旧 CLIP 阈值；分数是相似度，不是概率 |
| `MUSEUM_PORT` / `MUSEUM_HTTPS_PORT` | 双端口启动器的端口，默认 8000 / 8443 |

## 并发、错误和数据边界

- 单进程同时处理一条模型业务请求；忙时返回 503 和 `Retry-After`，心跳与健康检查仍可响应。不要启多个 worker 绕过项目限流，每个 worker 都会有自己的限额。
- 连接失败、429、502、503、504 最多尝试两次；带抖动退避，遵守 `Retry-After`。等待过长则提示稍后重试。
- 401/403 不重试；响应超时不自动重放生成请求，避免重复占用服务。上游错误正文不回传给客户端。
- 模型调用共享 75 秒预算，HTTP 处理上限 80 秒；超时后不继续合成或提交对话。收到响应头后的流式响应体有字节限额和可中断截止监控；DNS、连接、TLS、上传及等待响应头仍依赖 Requests 的分阶段超时，不能强制抢占，不能称为全网络阶段的硬截止。上游可能仍在计算，本机超时不代表远端已取消；响应体强制中断目前仅验证过回环 HTTP。
- 图片上传限 16 MiB、2000 万像素；图像嵌入统一转 RGB JPEG、最长边 512 像素。文本嵌入限 1200 字，现有原始块最长 599 字；最终 token 限制仍由网关执行。
- 项目主动将单次提问限制为 30 秒、32 MiB，统一转成 16kHz 单声道 WAV 再做 ASR；这不是把指南中对齐模型的限制误当成普通 ASR 服务限制。
- TTS 按约 100 字分段，服务返回的 24kHz WAV 转成眼镜使用的 16kHz 单声道 WAV，或原客户端支持的 MP3。统一模式明确使用 imageio-ffmpeg 自带的 ffmpeg，避免系统 ffmpeg 缺少 MP3 编码器；原本地模式的选择不变。人设改变讲解风格，但统一服务只提供 default 音色。
- 统一模式 Chat 默认 `max_tokens=1024`；实测 512 的额度可能被推理耗尽而没有正文。仍拒绝截断或空正文，不把模型思考当作讲解，不发送指南未确认的关闭思考参数。
- 不启用 ForcedAligner；当前项目没有字词级时间戳需求。
- 已知展品资料短且可精确取档时不额外请求 embedding；模型管理不等于必须把每个本地操作都改成远程调用。

隐私敏感的照片、录音、提问、对话上下文以及可能复述这些内容的讲解/TTS，都需要保留在批准的可信处理边界。公开展品资料本身不必一概认定为隐私；是否允许其他云服务应由单位规则决定，而不是由代码替单位作合规判断。

**剩余限制**：原应用仍没有用户/设备鉴权，历史记录和 WebSocket 广播未按用户隔离，缓存照片和音频可通过接口访问，也没有完整的留存时长策略。仅供受控网络使用，不要把博物馆后端端口直接映射到公网；SSH 只解决电脑到模型服务器这一段的传输保护，不等于整个产品已完成隐私合规。

## 已完成的验收结果与索引版本

以下为此前正式验收记录，不代表服务每次开机都在运行；当前状态以 `/api/health` 为准。

- **此前在当前电脑启用真实 gateway 模式**，关闭 mock；验收时 HTTP 8000、HTTPS 8443 均已启动，正式读取 active 指针，缓存使用 `MuseumGlasses-v2/server/gateway_runtime/`。本机入口 `http://localhost:8000/app/`，健康检查 `/api/health`；当时 HTTP 与使用本机证书核验的 HTTPS 检查均返回 200。
- 正式批次 `20261129T032653Z-37099ef6a812`：28 张图片、672 个文本块、2048 维向量，manifest/ready 校验通过。复用已完成嵌入，持久化修复没有增加模型调用。
- 离线回归：客户端 **97/97**、API **15/15**、索引 **29/29**；索引套件多次完整通过，覆盖冷重开、客户端关闭和禁止加载时修补。真实新批次另通过五次完整冷重开校验。
- 最终候选与正式服务各 **18/18 真实案例通过**：手动选展品、资料追问、保持当前展品、公开图拍照讲解、语音提问、WAV/MP3/WebM/M4A 转写、WAV 16kHz 单声道、无关图拒识及无效/超长上传。
- 正式服务 **20/20 识别样本通过**：8 个图像展品各做亮度和小角度旋转，共 16 个正确 top-1；4 个无关合成图均低于 0.65。当前阈值为 0.85/0.65；这些小图库变换测试不是游客真实场景准确率标定。
- 网页已通过真实 DOM 操作验收：服务器连接、手动搜索选择、讲解显示、追问保留展品、历史/WebSocket 联动和 MP3 加载/开始播放；浏览器未见 error/warn。隐藏视口不支持原生鼠标点击，本次使用 DOM 事件；手机麦克风和实体眼镜尚未验证。
- 已修复系统 ffmpeg 缺少 MP3 编码器、Chat 512 token 只有思考无正文，以及 Chroma 缓存淘汰后尾批未持久化的问题；坏库仍拒绝启用，不靠运行时重试掩盖。
- 原图库“銅貫耳瓶”缺少同名正文：保留图像和明确的缺资料标记，查询时返回“知识库里还没有这件展品的资料”，不编造或借用其他展品内容。
- 原资产核对 **67 项未变化**：旧库检查大小、修改时间及 SHA256，原权重检查大小和修改时间。原本地权重未全量加载测试；不能将“保留”当作本地模式完整实机验收。
- 报告在 `test_output/gateway/`：候选 `live-results.json`、正式 `formal-live-results.json`、`formal-health.json`、`recognition-results.json`、`original-assets-verification.json`。不包含真实 Key 或 SSH 密码。

### 本次运行如何停止、重启

本次正式服务是后台进程，不是 Windows 自动启动服务；关闭编辑器不保证停止。进程记录在 `test_output/gateway/formal-process.json`，日志在 `MuseumGlasses-v2/server/gateway_runtime/server.log`。不要只凭旧 PID 杀进程，先核对命令；以下操作仅针对本次记录的正式服务：

```powershell
$state = Get-Content .\test_output\gateway\formal-process.json | ConvertFrom-Json
$p = Get-CimInstance Win32_Process -Filter "ProcessId=$($state.pid)"
if ($p -and $p.CommandLine -like '*run_gateway.main()*') {
    Stop-Process -Id $state.pid
} else {
    throw '记录中的进程不存在或不匹配，不执行停止'
}
```

本次复用了已经建立的独立 SSH 隧道。如果 14000 隧道仍在，停止后端后可在终端设置 `$env:PYTHONUTF8 = '1'`，运行 `& 'D:\Anaconda3\envs\museum\python.exe' -B .\MuseumGlasses-v2\server\run_gateway.py`，交互输入 Key；该窗口关闭即停止后端。独立隧道未运行时，按上面的 `start_gateway.bat` 入口启动并输入凭据。不要同时建两个 14000 隧道，也不要停止未知的端口占用进程。

重启后访问 `/api/health`，确认 `mock=false`、`models.backend=gateway`、`models.index_build` 为正式批次。后续终端启动不会自动刷新本次后台进程记录；常规运行以启动窗口为准。恢复原本地模式前停止统一后端，再用 `start_server.bat`，两者不能同时占用 8000/8443。实体眼镜联调、可信手机证书分发和用户鉴权/数据隔离仍待完成，仅供受控网络使用。

## 测试入口

```powershell
$env:PYTHONUTF8 = '1'
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_client.py -q
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_index.py
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_api.py -q
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8000 --output .\test_output\gateway\formal-live-results.json
```

此前 8001 候选进程已停止；正式后端默认使用 8000/8443，是否正在运行以 `/api/health` 为准。重新测试候选时按上面的候选步骤启动。真实测试只使用公开展品资料和合成语音、图像，并会向指定后端写入测试历史；请在无业务使用时串行执行，不要与网页提问同时调用模型。完整结果写入 `test_output/gateway/`；实验室样本通过不代表真实游客场景准确率已得到验证。

- [v2 原操作说明](MuseumGlasses-v2/README.md)
- [历史硬件识别记录](MuseumGlasses-v2/docs/HARDWARE.md)
