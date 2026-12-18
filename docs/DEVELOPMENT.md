# 开发约定

## 1. 目录与修改入口

| 目标 | 位置 |
|---|---|
| 手机网页 | `app/web/` |
| FastAPI/API/模型对接 | `server/`（`main.py`、`config.py`、`engine.py`、`gateway_*.py`、`run*.py`、`gateway_tunnel.py`） |
| 安卓硬件联调界面/流程 | `app/android/android-app/`（`app/src/main/java/com/clj/blesample/`；核心链路在 `glasses/`） |
| 正式产品 Android App | 将来独立工程；本次只有 `app/android/product-app/README.md`，**不创建工程** |
| 原眼镜实验脚本/模拟器 | `glasses/` |
| 建库、资料与测试脚本 | `scripts/` |
| 文档 | 根 `README.md` 与 `docs/`；数据说明 `data/README.md` |

`app/android/android-app` 是 FastBle demo 改造的**硬件联调工具**，不是正式产品 App；不继承其 UI、目录架构和业务设计。正式 App 仅参考四个核心协议类（`GlassesProtocol`、`GlassesBleClient`、`GlassesApDownloader`、`GlassesFlow`）和已确认协议结论。

## 2. 路径约定

- 后端路径集中由 `server/config.py` 解析：`CODE_ROOT = server/ 的上一级`，数据根默认 `CODE_ROOT/data`；可用 `MUSEUM_DATA_ROOT` 覆盖，兼容 `MUSEUM_BASE`。`APP_DIR = CODE_ROOT/app/web`。
- 脚本通过 `Path(__file__).resolve().parents[1]` 定位仓库根，再定位 `data/...`、`server/...`；不要新增 `D:\MuseumGlasses` 绝对路径。脚本内路径变量保持原类型（字符串）传给第三方库，通过 `str(DATA_DIR / ...)` 构造。
- 启动脚本 `server/*.bat` 用 `cd /d "%~dp0"` 相对定位；`start_gateway.bat` 支持 `python_path.txt`/`MUSEUM_PYTHON`。

## 3. 修改原则

- 不修改 AI 算法、模型逻辑、HTTP API、BLE 协议和业务行为，除非任务明确要求；目录整理只允许改路径常量、资源定位、启动脚本引用、配置路径和文档。
- 不为了目录美观做大规模无意义重构；不创建 `archive/`、`.env.example` 或后备兼容垫片。
- 保留已验证事实与已知限制，不把待确认项写成已验证：AP 真机成功实现顺序为 `0x36→0x37→0x39`（`0x37` 早于 `0x39` 有厂家 2026-08-07 日志支持；`0x36` 必要性未做控制变量验证），当前 `GlassesFlow.startAp` 与该顺序一致（`fdc8f5a` 已采用，`fa9f387` 仅 `git mv`）；以及 Android 12 `setBand` 被拒绝、设备 `Content-Length` 不可信、录像目录协议。
- 修改接口/协议时同步更新 `docs/PROTOCOL.md`、`docs/ARCHITECTURE.md`、`docs/TROUBLESHOOTING.md`、联调 README 与测试；协议常量以 Java 源码为准，文档标明差异。
- 不升级 Gradle、Android Gradle Plugin 或依赖版本；不改变 Android 包名/入口与 `network_security_config` 的 `192.168.31.1` 限定。

## 4. 数据与安全

- `data/` 是保留资产：不删除/重建/重新下载模型，不重新爬取知识库，不重建现有向量库；不手改 `data/vector_db/gateway-qwen3-vl-embedding-2b/` 的批次、manifest、checkpoint、`active.json`。新索引先建候选批次、测试后显式激活。
- `.gitignore` 忽略 `/data/*`（仅保留 `data/README.md`）、运行时缓存、证书/凭据、Android 构建与本地配置、设备平台工具与拉取文件。`data/models/**/.gitattributes` 为 HuggingFace LFS 属性，随目录保留，不改写。
- Git 安全红线：不删除 `.git`、`.git/lfs`；不执行 `git lfs migrate`、历史重写、强制推送、`git reset --hard`、`git clean -fd`；不提交任何内容、不推远程仓库，除非用户明确要求；不保留真实 Key、SSH 密码、Token 或游客隐私文件。测试仅用公开/合成样例。

## 5. 测试与文档同步

- 离线测试：`scripts/test_gateway_client.py`、`test_gateway_index.py`、`test_gateway_api.py`；真实案例 `test_gateway_live.py` 需要后端与网关凭据，只用公开/合成媒体，串行执行。索引测试使用系统临时目录隔离，不写入正式 `data/vector_db`。
- 修改路径后至少做：Python 语法检查/导入检查、配置 `describe()`/路径断言、后端启动与 `/api/health`、`/app/`、`/api/artifacts` 检查、Android `assembleDebug`（环境允许时）、旧路径引用搜索、Git 忽略规则检查与数据校验。
- 文档规范：根 README 为唯一入口与概览；`ARCHITECTURE` 负责架构/边界/验收；`PROTOCOL` 负责协议与真机规则；`HARDWARE` 负责硬件与安全；`DEPLOYMENT` 负责部署/重建/运维；`TROUBLESHOOTING` 负责踩坑；`DEVELOPMENT` 负责约定；`data/README.md` 负责数据。
