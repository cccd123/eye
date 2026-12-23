# 观物 · 博物馆智能讲解眼镜

佩戴设备拍下展品，后端识别并检索资料，生成中文讲解并播放语音，支持文字和语音追问。

```text
眼镜（V821 + JL7018）──BLE 指令 / 热点取图──▶ Android App ──HTTP──▶ 电脑 FastAPI 后端
拍照、录音、文件服务                         控制、中转、播放       识别、检索、讲解、ASR、TTS
```

## 当前状态（2026-12-23）

| 环节 | 状态 |
|---|---|
| BLE 指令、热点取图、取回后删除 | 真机已通 |
| 识别、讲解、语音播放、文字和语音追问 | 真机已通 |
| BLE 直传小图（`0x33` + `FFF3`） | 协议有定义，App 未实现，未验证 |
| 眼镜按键触发讲解 | App 未实现 |
| 端侧 AI | 未开始；实测系统可用内存约 22.4 MiB |

主要短板：无取景器；取图时手机需切换 Wi-Fi；469 个展品名只有 28 张入库图片。

## 快速开始

1. 启动后端：双击 `server/start_gateway.bat`（主用）或 `server/start_server.bat`（本地备用），两者不能同时运行。
2. 浏览器打开 `http://localhost:8000/api/health`，确认 `mock` 为 `false`。
3. 手机与电脑连同一个 Wi-Fi，在 App「设置 › 讲解服务」填 `http://<电脑IP>:8000`。
4. 连接眼镜，点「拍照讲解」。取图期间 App 保持在前台。

首次部署见 [部署与运维](docs/DEPLOYMENT.md)。

## 目录

| 路径 | 内容 |
|---|---|
| `app/android/product-app/` | 正式 App（Kotlin + Compose） |
| `app/android/android-app/` | 硬件联调工具，不接后端 |
| `app/web/` | 手机网页，由后端 `/app/` 提供 |
| `server/` | FastAPI 后端 |
| `scripts/` | 建库与测试脚本 |
| `glasses/` | 早期实验脚本和模拟器 |
| `data/` | 模型、知识库、向量库，不入 Git |
| `logs/` | 真机观测记录 |

## 文档

| 文档 | 内容 |
|---|---|
| [架构](docs/ARCHITECTURE.md) | 职责、后端模式、接口、限制 |
| [通信协议](docs/PROTOCOL.md) | BLE 指令、取图流程、文件接口 |
| [硬件](docs/HARDWARE.md) | 器件、实测数据、安全 |
| [部署与运维](docs/DEPLOYMENT.md) | 启动、配置、重建索引 |
| [故障排查](docs/TROUBLESHOOTING.md) | 现象、原因、处理、待修问题 |
| [开发约定](docs/DEVELOPMENT.md) | 修改、数据、Git 规则 |
| [正式 App](app/android/product-app/README.md) | 功能、构建、限制 |
| [联调工具](app/android/android-app/README.md) | 构建与操作 |
| [数据目录](data/README.md) | 数据内容与保护规则 |
| [观测记录](logs/README.md) | 原始证据 |

## 下一步

1. 验证 BLE 直传小图：能否传输、耗时、清晰度。
2. 修复已知问题，记录各环节耗时。
3. 眼镜按键触发讲解，声音从耳机播放。
4. 连拍 3 张，自动选最清楚的一张。
5. 补充演示展品的多角度图片。

> 后端没有用户鉴权，仅限受控局域网使用，不得直接暴露到公网。
