# 观物 · 博物馆智能讲解眼镜

拍照/录音取回 → 识别展品 → 检索知识库 → 按人设生成中文讲解 → 播放语音，并支持语音追问与手机网页联动。

## 核心架构

```text
眼镜 V821L2-WXX ──BLE 控制 + Wi-Fi/HTTP 文件──▶ Android 手机（必经中转）
（只拍照/录音/放音，不跑 AI）                        │ HTTP
                                                     ▼
                                      电脑 FastAPI（识别/检索/生成/TTS）
```

- **眼镜**：全志 V821L2-WXX，64 MB 内存，Tina Linux（OpenWrt 系），Linux 5.4.220 riscv32；不运行 AI 模型，只负责拍摄、录音、放音和文件服务。
- **手机**：Android App 是必经中转，不得删除或绕过。手机通过 BLE 控制眼镜（JL7018 BLE 透传），再连眼镜热点用 HTTP 取回文件，之后与电脑后端交互。
- **电脑后端**：FastAPI，HTTP 8000 / HTTPS 8443。支持两种互斥模式：`gateway`（研究院统一模型网关，当前正式）与 `local`（本机 CLIP/BGE-M3/Qwen3/faster-whisper，保留方案）。两模式对外 HTTP 接口一致，客户端不感知，切换不改 App。
- **手机网页**：由后端 `/app/` 提供；手机浏览器使用麦克风需要 HTTPS（当前自签证书，正式使用应分发可信证书）。

## 文档索引

| 文档 | 内容 |
|---|---|
| [架构与数据边界](docs/ARCHITECTURE.md) | 三端职责、两种后端、接口、并发超时限额、安全与隐私、验收边界 |
| [通信协议](docs/PROTOCOL.md) | BLE 帧/TLV/命令码、AP 启动顺序、文件接口、Content-Length 与结束符规则 |
| [硬件说明](docs/HARDWARE.md) | V821/JL7018 硬件事实、器件识别（含推测项）、供电与调试安全 |
| [部署与运维](docs/DEPLOYMENT.md) | 环境、启动、SSH/凭据安全、重建/激活/批次、环境变量、停止重启 |
| [故障排查](docs/TROUBLESHOOTING.md) | 真机六个根因、协议差异、联调与后端常见问题 |
| [开发约定](docs/DEVELOPMENT.md) | 目录分工、修改原则、数据/Git 保护、文档同步 |
| [数据目录说明](data/README.md) | 四类本地数据的用途、状态、正式批次与恢复方式 |
| [Android 硬件联调说明](app/android/android-app/README.md) | 联调 APK 操作、真机结论、源码一致性与已知限制 |
| [正式产品 App 规划说明](app/android/product-app/README.md) | 未来独立产品 App 的定位与边界 |

## 目录结构

```text
MuseumGlasses/
├─ README.md
├─ .gitignore / .gitattributes
├─ docs/
│  ├─ ARCHITECTURE.md / PROTOCOL.md / HARDWARE.md
│  └─ TROUBLESHOOTING.md / DEPLOYMENT.md / DEVELOPMENT.md
├─ server/                   FastAPI、引擎、网关客户端、启动脚本、运行缓存/证书
├─ app/
│  ├─ web/                   手机网页（index.html、manifest、icon）
│  └─ android/
│     ├─ android-app/        当前 FastBle 硬件联调工程（非正式产品 App）
│     └─ product-app/README.md
├─ glasses/                  原眼镜链实验客户端、模拟器、桥接与本地设备资料
├─ scripts/                  资料工具、建库脚本、网关离线测试与真实案例
└─ data/
   ├─ knowledge_base/        raw_text、chunks、images
   ├─ models/                CLIP、BGE-M3、Qwen3 权重
   ├─ vector_db/             旧 images/sculptures 与 gateway 批次索引
   └─ test_output/           测试产物，与正式运行缓存分开
```

`data/` 除 `data/README.md` 外全部不纳入 Git；模型、知识库、向量库、测试数据不在项目整理中重建或重新下载。

## 常用入口

| 我要做什么 | 入口 | 成功标准 |
|---|---|---|
| 生成真实讲解/识图/转写/播报 | `server/start_gateway.bat` | `/api/health` 显示 `mock=false`、`models.backend=gateway` |
| 手机浏览器看讲解/手选展品/上传 | 后端 `/app/`；本机 `http://localhost:8000/app/`，手机 `https://电脑IP:8443/app/` | 页面可用，讲解与音频正常（受控网络内） |
| 安卓联调控制眼镜并取回媒体 | `app/android/android-app/` 构建的调试 APK | BLE 就绪 → 热点 → HTTP 取回照片/录音/录像 |
| 无模型/凭据预览界面 | `server/start_mock.bat` | `/api/health` 显示 `mock=true`，输出为模拟数据 |
| 保留的本地模式 | `server/start_server.bat` | 需要本机模型、旧索引和依赖；已实测可加载模型并返回 `/api/health`（`mock=false`） |

**网页和联调 App 是两个入口。** 当前 `android-app` 是 FastBle demo 改造的硬件联调工具，不自动上传后端、不负责讲解播放，也不是正式产品 App；旧 `glasses/` 脚本是另一条电脑调试路径，不代表厂家固件 BLE/AP 链路已打通。正确启动、依赖、SSH 与重建步骤见 [部署与运维](docs/DEPLOYMENT.md)。

## 当前状态（2026-12-18 真机验收）

- **V821 取文件链路已打通**：手机（华为 ELS-AN00，Android 12）全程无 USB，经 BLE 指令 → 设备热点 → HTTP 取回：照片 615,191 B（MD5 与设备一致）、录音 4,096 B（MD5 一致）、录像 8,081,381 B。
- **接口事实**：AP 模式下 `/files/` 返回最新 JPEG，`/files/<文件名>` 按名取，`/files/video-<时间戳>` 请求裸目录名并由 `fileser_send_dir` 整体发送；旧 `/files/<目录>/<file>.mp4` 为 404。`/media/` 仅在下载模式 mode 2 使用，AP 模式不监听。
- **传输规则**：设备 `Content-Length` 不可信（可报 4～8 GB 异常值）且发完不关连接；照片靠 JPEG 结束符 `FF D9` 定界，音视频靠读超时兜底。
- **AP 启动时序**：真机成功实现中的顺序为 `0x36`（WiFi 开关）→ `0x37`（设置 AP 账号）→ `0x39`（切换 AP 模式）→ 等待 `0x11` 通知 TLV `0x10=1`。其中 `0x37` 必须早于 `0x39`（有厂家 2026-08-07 日志支持）；`0x36` 包含在成功实现中，但尚未通过控制变量实验验证其是否不可缺少。当前 `GlassesFlow.java` 的 `startAp` 与该成功顺序一致（提交 `fdc8f5a` 已是该实现，`fa9f387` 仅执行 `git mv`，未改变实现）。
- **Android 12 频段限制**：不能指定 `setBand`；系统会以 `Requesting specific frequency bands is not yet supported. Rejecting` 在约 20 ms 内拒绝，不指定频段让系统选择。
- **已知限制**：录像尾部带约 180 KB 姿态文本（`frame-<ts>.txt`、`gyro-<ts>.txt`）；录音 `.opus` 头为 `4B 41`（KA）而非标准 `OggS`，手机播放器兼容性未验证；删除设备文件默认关闭且未真机验证；联调 App 不做模型上传。
- 详细操作、六个真因与限制见 [Android 联调说明](app/android/android-app/README.md) 与 [故障排查](docs/TROUBLESHOOTING.md)。

## 正式数据与后端模式

- 正式网关向量库指向 `data/vector_db/gateway-qwen3-vl-embedding-2b/active.json`，当前批次 **`20261129T032653Z-37099ef6a812`**：28 张图片、672 个文本块、2048 维；候选批次 `20261129T030159Z-310b15d38bad` 保留追溯。不要手改或删除批次。
- `gateway`：`qwen3-vl-embedding-2b`（图文 2048 维）、`qwen3-asr-1.7b`、`qwen3.8-27b`、`qwen3-tts-1.7b`（统一 default 音色）；失败显式报错，不静默回退到本地或第三方云。
- `local`：CLIP、BGE-M3、faster-whisper、Qwen3-1.7B（或原有可选 API 配置）、edge-tts；保留旧库与权重，未全量实机复验。
- 数据隔离、接口字段、并发/错误/限额与安全访问边界见 [架构与数据边界](docs/ARCHITECTURE.md)；启动与重建见 [部署与运维](docs/DEPLOYMENT.md)。

## 安全与隐私要点

- 统一模型只接受 **HTTPS** 或经本机回环 HTTP 隧道转发的入口，拒绝公网明文 HTTP，并禁止跟随重定向携带密钥；SSH 使用系统 `known_hosts` 校验主机身份，不关闭证书校验。
- 项目 Key 与 SSH 密码仅通过交互输入或进程环境提供，不写入源码、文档、浏览器或测试报告。
- 当前应用**没有用户/设备鉴权**，`/api/history`、`/ws`、缓存照片和音频未按用户隔离，也没有完整留存策略；仅供受控网络使用，不要把后端端口直接映射公网。SSH 只保护电脑到模型服务器段，不等于产品整体合规。
- 隐私敏感照片、录音、提问、对话上下文与讲解/TTS 应留在批准的可信处理边界；公开展品资料是否可外发由单位规则决定。

## 测试入口

```powershell
$env:PYTHONUTF8 = '1'
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_client.py -q
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_index.py
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_api.py -q
& 'D:\Anaconda3\envs\museum\python.exe' -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8000 --output .\data\test_output\gateway\formal-live-results.json
```

真实案例只使用公开资料与合成媒体，会写入测试历史，请串行执行；实验室样本通过不代表游客真实场景准确率已标定。不要把本地模式与网关模式同时运行在 8000/8443。
