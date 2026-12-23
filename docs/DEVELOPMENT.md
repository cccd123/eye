# 开发约定

## 1. 修改入口

| 目标 | 位置 |
|---|---|
| 正式 App | `app/android/product-app/` |
| 硬件协议实验 | `app/android/android-app/` |
| 手机网页 | `app/web/` |
| 后端接口 | `server/main.py` |
| 识别、检索、语音 | `server/engine.py`、`gateway_engine.py`、`gateway_index.py` |
| 提示词与文本清理 | `server/qa.py` |
| 讲解风格 | `server/personas.py` |
| 路径与阈值 | `server/config.py` |

## 2. 代码

- 新硬件指令先在联调工具验证，再进入正式 App。
- 两种后端模式保持接口一致。
- 改接口或协议时，同步修改 `ARCHITECTURE.md` 或 `PROTOCOL.md`。
- 路径从仓库根推导，不新增绝对路径。
- 不随意升级 Gradle、AGP 和依赖版本。

## 3. 数据

- 不删除、覆盖或手改 `data/` 中的模型、知识库和向量库。
- 更新索引只新建批次，测试通过后再激活。
- 测试只用公开资料或合成数据，不用游客照片和录音。

## 4. Git

- 不提交：`data/`（除 `README.md`）、证书、Key、照片、录音、构建产物和 `local.env.bat`。
- 功能在分支开发，测试通过后合并。
- 不强制推送，不使用 `git reset --hard` 或 `git clean -fd`。
- 提交信息格式：`类型(模块): 说明`，例如 `fix(app): 修复断线重连`。

## 5. 文档

- 每项事实只写在一处，其他位置用链接。
- 区分“已验证”“未验证”“推测”。
- 真机结果写入 `logs/README.md`，注明日期、现象和结论。
- 状态变化时，同步更新根目录 `README.md`。
