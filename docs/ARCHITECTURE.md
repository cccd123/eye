# 架构与数据边界

## 1. 三端职责

```text
眼镜（V821L2-WXX，64 MB，Tina Linux）  ──BLE 控制 + Wi-Fi/HTTP 文件──▶  Android 手机（必经中转）
拍照 / 录音 / 放音 / 文件服务                                                      │ HTTP
                                                                                    ▼
                                                                   电脑 FastAPI 后端
                                                                   （识别 / 检索 / 生成 / TTS）
```

- **眼镜端**：全志 V821L2-WXX，Tina Linux（OpenWrt 系），Linux 5.4.220 riscv32，约 64 MB 内存；不运行 AI 模型，仅拍照、录音、放音和提供文件服务。独立杰理 JL7018 负责手机 BLE 透传；V821 日志没有 `hci` 不能证明 JL7018 BLE 未启动。2026-12-08 USB 实测 V821 系统总内存约 22.4 MiB、只有 `lo`、Wi-Fi 初始化日志出现 `no pair rpmsg endpoint`。
- **手机端**：Android App 是必经中转，不得删除或绕过。通过 BLE 给眼镜下指令，连眼镜 AP 热点用 HTTP 取文件，再通过 HTTP 与电脑后端交互。当前 `app/android/android-app/` 是 FastBle demo 改造的硬件联调工具，**不是正式产品 App**；正式产品 App 将来独立开发，见 [product-app/README.md](../app/android/product-app/README.md)。
- **电脑端**：FastAPI 提供统一 HTTP API，默认 HTTP 8000、HTTPS 8443；挂载 `/app/` 手机网页、`/audio`、`/captures`。两种后端模式互斥，对外接口一致，客户端不感知。

## 2. 两种后端模式

| 项目 | 本地模式 `local` | 统一网关模式 `gateway`（当前正式） |
|---|---|---|
| 图像嵌入 | CLIP | `qwen3-vl-embedding-2b` |
| 文本嵌入 | BGE-M3 | 同上，图文均为 2048 维 |
| 语音识别 | faster-whisper | `qwen3-asr-1.7b` |
| 讲解生成 | Qwen3-1.7B，或原有可选在线 API 配置（`server/llm_api.json` / 环境变量） | `qwen3.8-27b` |
| 语音合成 | edge-tts（外部服务） | `qwen3-tts-1.7b`，统一 default 音色 |
| 启动入口 | `server/start_server.bat` | `server/start_gateway.bat` |
| 权重与旧库 | `data/models/`、`data/vector_db/images`、`sculptures` | 不加载或改写旧权重/旧库，只读构建来源 |
| 故障策略 | 原模式行为 | 明确报错，**不静默回退**到本地模型或第三方云 |

“本地处理”指数据在经批准的自管计算边界内处理，不要求一定在同一台电脑，更不是让眼镜运行模型。研究院自管模型可承担这部分工作，但需确认访问控制、传输保护与留存规则。切换模式必须停止当前后端，不要让两者同时占用 8000/8443。

## 3. HTTP 接口与前端

| 地址 | 说明 |
|---|---|
| `GET /api/health`、`GET /api/artifacts` | 运行模式、模型后端、索引健康与计数；展品列表及是否有图片 |
| `POST /api/ask` | `multipart/form-data`：`image`、`audio` 可选；`question`、`artifact_name`、`device_id`、`persona`、`source`、`audio_format`、`response` 按需传入。默认返回 JSON，可含 `audio_url`；`response=audio` 直接返回音频（文字在 `X-Answer` 响应头）。不会理解视频 |
| `POST /api/asr` | multipart 字段 `audio`，返回转写文本 |
| `POST /api/speak?format=wav` | JSON `{"text":"...","persona":"expert"}`，返回音频字节；省略 `format` 默认 MP3；旧接口保留 |
| `POST /api/recognize`、`/api/explain` | 旧接口保留：图片识别、名称+问题+人设讲解 |
| `GET /api/history`、`/ws` | 历史与实时联动；无用户隔离，不对公网开放 |
| `/api/device/heartbeat`、`/api/device/command`、`GET/PUT /api/settings` | 设备心跳、远程指令与人设设置 |

- 网页位于 `app/web/`（`config.APP_DIR`），由后端 `/app/` 提供。
- CORS 为 `allow_origins=["*"]`；接口无完整用户/设备鉴权，历史、WebSocket 广播、缓存照片与音频均未按用户隔离，也没有完整留存时长策略。**仅供受控网络使用，不要把后端端口直接映射公网。**

## 4. 数据隔离与索引

| 路径 | 作用 |
|---|---|
| `data/knowledge_base/` | `raw_text/` 原文、`chunks/` 文本块、`images/` 用于重建的公开展品图片；不读取游客 `captures/` 或 `glasses/pulled/` |
| `data/models/` | 原 CLIP、BGE-M3、Qwen3 权重，保留 |
| `data/vector_db/images/`、`sculptures/` | 旧 Chroma 库；重建工具仅通过 SQLite 只读读取 |
| `data/vector_db/gateway-qwen3-vl-embedding-2b/` | 新 2048 维索引，按构建批次独立存放；`active.json` 是显式激活指针，不是数据库 |
| `server/gateway_runtime/` | 统一模式正式照片、音频、证书与日志，与本地模式缓存分离 |
| `data/test_output/` | 测试产物与历史报告，与正式运行数据分离 |
| `scripts/rebuild_gateway_index.py` | 重新嵌入、断点恢复、校验、显式激活 |
| `scripts/rebuild_gateway_index.py` 默认 `--base data` | 必须读 `knowledge_base`、旧库和新网关根，不能把旧 CLIP/BGE 向量直接混入 2048 维集合 |

原数据规模：672 个文本块、469 个不同文本展品名、28 张图片。图像标签含命名变体“竹雕獸面紋貫耳壺证明”，新库明确映射到已有正文名“竹雕獸面紋貫耳壺”，原库不变。图库覆盖很小，不能把有文字资料的所有展品都当成可拍照识别；其中“銅貫耳瓶”只有图像没有同名正文，查询返回“知识库里还没有这件展品的资料。”，不编造或借用其他展品内容。

## 5. 并发、错误与数据限额

- 单进程同时处理一条模型业务请求；忙时返回 503 和 `Retry-After`，心跳与健康检查仍响应。不要启多个 worker 绕过项目限流（每个 worker 都有自己的限额）。
- 网络重试：连接失败、429、502、503、504 最多尝试两次，带抖动退避并遵守 `Retry-After`；等待过长则提示稍后重试。401/403 不重试；响应超时不自动重放生成请求，避免重复占用服务；上游错误正文不向客户端回传。
- 模型调用共享 75 秒预算，HTTP 处理上限 80 秒；超时后不继续合成或提交对话。收到响应头后的流式响应体有字节限额和可中断截止监控；DNS、连接、TLS、上传及等待响应头仍依赖 Requests 分阶段超时，不能强制抢占，**不是所有网络阶段的硬截止**。上游可能仍在计算，本机超时不等于远端已取消；响应体强制中断目前只验证过回环 HTTP。
- 请求体上限：`/api/ask` 49 MiB、`/api/asr` 33 MiB、`/api/recognize` 17 MiB、`/api/explain` 与 `/api/speak` 64 KiB；超限 413，长度非法 400。识别/上传图片限 16 MiB、2000 万像素；图像嵌入统一转 RGB JPEG、最长边 512 像素。
- 文本嵌入限 1200 字（现有原始块最长 599 字）；最终 token 限制仍由网关执行。
- 单次提问限 30 秒、32 MiB，统一转 16 kHz 单声道 WAV 再做 ASR；超长/无效音频 422。这是项目对音频的主动限制，不是把指南中 ForcedAligner 限制误当普通 ASR 限制。
- TTS 按约 100 字分段，服务返回 24 kHz WAV 转成眼镜用 16 kHz 单声道 WAV 或客户端支持 MP3；统一模式明确用 `imageio-ffmpeg` 自带 ffmpeg（系统 ffmpeg 可能缺 MP3 编码器），原本地模式选择不变。人设改变讲解风格，统一服务只提供 default 音色。
- 统一模式 Chat 默认 `max_tokens=1024`；实测 512 额度可能被推理耗尽而无正文。拒绝空白/截断正文，不把思考当讲解，不发送指南未确认的关闭思考参数。不启用 ForcedAligner；当前没有字词级时间戳需求。
- 已知展品资料短且可精确取档时不额外请求 embedding；模型管理不等于每个本地操作都必须远程调用。
- 敏感照片、录音、提问、对话上下文以及可能复述这些内容的讲解/TTS 应保留在批准的可信处理边界；公开展品资料本身是否可外发由单位规则判定。

## 6. 安全访问统一网关

指南给出的公网 HTTP 入口不能保护明文密钥和请求内容。统一模式只接受 **HTTPS** 或 **本机回环 HTTP 隧道入口**，拒绝公网明文 HTTP，并禁止跟随重定向携带密钥。SSH 使用系统已有 `known_hosts` 校验主机身份，不自动信任未知主机，不关闭证书校验。首次在其他电脑使用需向管理员核对 SSH 主机指纹；不能把任意本地 HTTP 代理自动视为可信隧道。

```text
眼镜 / 手机 → 当前电脑 FastAPI → 本机回环端口 → SSH 加密通道
                                                    ↓
                                     研究院服务器 127.0.0.1:4000/v1
```

Key 与 SSH 密码只通过交互输入或进程环境提供，不写入源码、README、浏览器或测试报告；不要把真实凭据填进示例配置并提交。仅使用公开资料与合成媒体跑测试。

## 7. 验收边界与已知限制

- 统一网关正式批次 `20261129T032653Z-37099ef6a812`：`data/vector_db/gateway-qwen3-vl-embedding-2b/` 下 28 张图像、672 个文本块、2048 维；加载时严格校验 manifest/ready/checkpoint，坏库拒绝启用，不自动修补。
- 统一网关接口和 `local` 本地模式接口一致；网关依赖有效 Key、SSH 隧道或可信 HTTPS 网关，凭据缺失时启动失败并给出原因。保留的本地模式可加载本机模型与旧索引，但完整识图、语音和硬件流程未做全量实机复验。
- 识别阈值 `0.85`（gateway）/`0.75`（local）和猜测阈值 `0.65`/`0.55` 是相似度，不是概率，也不是游客真实场景准确率标定；公开资料与合成媒体测试不代表真实场景全覆盖。
- 2026-12-18 真机联调已验证 V821 文件取回链路；证据与限制见 [Android 联调说明](../app/android/android-app/README.md) 与 [PROTOCOL.md](PROTOCOL.md)。

**剩余限制**：无用户/设备鉴权，历史/WS/缓存未按用户隔离且无留存策略；手机可信证书分发、手机麦克风与实体眼镜全链路验收仍待完成。完整部署、重建与停止步骤见 [DEPLOYMENT.md](DEPLOYMENT.md)。
