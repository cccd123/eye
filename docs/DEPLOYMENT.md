# 部署与运维

## 1. 环境与目录

- Windows 10/11 + PowerShell/Git Bash；后端需要 Python 3.11+。当前机器完整环境示例：`D:\Anaconda3\envs\museum\python.exe`（下称 `$py`，按实际解释器替换）。
- 仓库根：`D:\MuseumGlasses`；数据根：`D:\MuseumGlasses\data`（包含 `models/`、`vector_db/`、`knowledge_base/`、`test_output/`）。
- 后端依赖：本地模式 `server/requirements.txt`；统一网关模式 `server/requirements-gateway.txt`（不要求本机装 CUDA 或加载 torch/llama.cpp 权重）。
- Android 联调：`JAVA_HOME` JDK 17（如 `D:\Androidcstudio\jbr` 或 `C:\Users\Mr right\.jdks\jbr-17.0.14`），`ANDROID_HOME=D:\AndroidSDK`，工程 `app/android/android-app`，不升级 Gradle/AGP/依赖版本。
- `data/` 除 `data/README.md` 外不纳入 Git；不要删除 `.git`、`.git/lfs`，不执行 `git lfs migrate`、历史重写、强制推送、`git reset --hard`、`git clean -fd`。

## 2. 安装依赖

```powershell
$py = 'D:\Anaconda3\envs\museum\python.exe'
& $py -m pip install -r .\server\requirements-gateway.txt
```

## 3. 启动电脑后端

### 3.1 统一网关模式（当前正式）

完成索引重建/测试/激活后，双击或在终端运行：

```powershell
D:\MuseumGlasses\server\start_gateway.bat
```

脚本会 `cd` 到 `server/`，读取 `python_path.txt`（或 `MUSEUM_PYTHON`）指定解释器，交互输入项目 API Key 和 SSH 密码；默认连接既有 SSH 主机和账号（值在启动脚本/`run_gateway.py` 中，不再在文档重复）。窗口保持开启。

常用的等价/补充操作：

```powershell
# 仅检查模型权限与已激活索引后退出
.\server\start_gateway.bat --check

# 已有可用 14000 隧道、环境提供 Key 时直接启动（窗口关闭即停止）
$env:PYTHONUTF8 = '1'
& $py -B .\server\run_gateway.py

# 管理员直接提供可信 HTTPS 网关时，不传 SSH 参数，改用环境变量
$env:MUSEUM_GATEWAY_BASE = 'https://<gateway-host>/v1'
& $py -B .\server\run_gateway.py
```

- 本机页面：`http://localhost:8000/app/`；健康检查 `http://127.0.0.1:8000/api/health` 应显示 `mock=false`、`models.backend=gateway`。
- 手机页面：`https://电脑IP:8443/app/`，浏览器麦克风必须 HTTPS；当前自签证书，正式使用应分发可信证书，不能把忽略告警当安全措施。
- 眼镜侧仍使用原协议 HTTP 8000；SSH 隧道只保护电脑到模型服务器段，不加密电脑到眼镜链路。
- `start_gateway.bat` 自建 SSH 隧道；使用它前先关闭独立 14000 隧道以免端口冲突。不要停止未知端口占用进程。
- 没有有效 Key、隧道或完整索引时启动失败并给出原因，不伪装成功。不要在统一模式运行时再启本地模式。

### 3.2 模拟模式（仅预览界面）

```powershell
.\server\start_mock.bat
```

设置 `MUSEUM_MOCK=1`，不加载任何模型，返回假数据，用于查看 `/app/` 与旧联调流程；`/api/health` 显示 `mock=true`。不算真实识别或联调验收。该脚本调用系统 `python`，若依赖缺失可手动用 `$py` 设置环境后运行 `server/run.py`。

### 3.3 原本地模式（保留）

```powershell
.\server\start_server.bat
```

需要本机 CLIP/BGE-M3/Qwen3/faster-whisper 与旧索引 `data/vector_db/images`、`sculptures`；保留原逻辑（`server/start_server.bat` 自动查找含 torch 的 conda 环境并记录 `python_path.txt`）。已实测可加载本机模型并返回 `/api/health`（`mock=false`），完整识图与语音流程未全量实机复验；原可选在线 LLM 可通过 `server/llm_api.json`（不入 Git）或 `MUSEUM_LLM_API_KEY` 配置。与 gateway 模式互斥。

## 4. 模型网关安全连接

指南给出的公网 HTTP 入口不能保护明文密钥和请求内容；统一模式只接受 HTTPS 或本机回环 HTTP 隧道入口，拒绝公网明文 HTTP 并禁止跟随重定向携带密钥。SSH 使用系统 `known_hosts` 校验，不自动信任未知主机，不关闭证书校验；首次在其他电脑使用需向管理员核对主机指纹。Key 与 SSH 密码通过交互输入或进程环境提供，不写入源码、README、浏览器或报告。公开展品资料与合成媒体可测试；隐私数据须留在批准的可信边界。

## 5. 重建索引与先测后用

图像和文本必须重新嵌入；不能把旧 CLIP/BGE 向量直接放入 Qwen 2048 维集合。模型、知识库、预处理变化后应建新批次；禁止擅自重建现有正式向量库，仅按需建新批次并显式激活。

1. 独立终端建立隧道并保持开启（实际地址/账号以管理员提供为准，默认值已内置于 `start_gateway.bat`）：

   ```powershell
   & $py -B .\server\gateway_tunnel.py --host <ssh-host> --user <ssh-user>
   ```

2. 构建终端交互读取 Key，避免进入命令历史：

   ```powershell
   $env:LITELLM_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host '项目 API Key' -AsSecureString)).Password
   $env:MUSEUM_GATEWAY_BASE = 'http://127.0.0.1:14000/v1'
   & $py -B .\scripts\rebuild_gateway_index.py --help
   ```

3. 在仓库根 `D:\MuseumGlasses` 运行构建。默认 `--base data`、默认不激活；每条向量先保存 checkpoint 再写新库：

   ```powershell
   $env:PYTHONUTF8 = '1'
   & $py -B .\scripts\rebuild_gateway_index.py
   # 中断后严格复用原 build_id（相同来源/模型/预处理）：
   $buildId = Read-Host '构建输出的 build_id'
   & $py -B .\scripts\rebuild_gateway_index.py --resume $buildId
   ```

4. 构建 ready 后启动候选后端（只用当前终端环境变量）：

   ```powershell
   $env:MUSEUM_BACKEND = 'gateway'
   $env:MUSEUM_MOCK = '0'
   $env:MUSEUM_GATEWAY_INDEX = "D:\MuseumGlasses\data\vector_db\gateway-qwen3-vl-embedding-2b\$buildId"
   $env:MUSEUM_RUNTIME_DIR = 'D:\MuseumGlasses\data\test_output\gateway\runtime'
   & $py -B -m uvicorn main:app --app-dir .\server --host 127.0.0.1 --port 8001
   ```

5. 另一终端跑离线测试和真实案例，测试服务保持开启；真实案例只用公开资料和合成媒体，会写入测试历史，请串行执行：

   ```powershell
   & $py -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8001 --output .\data\test_output\gateway\live-results.json
   ```

6. 验收通过后在带 Key 的构建终端显式激活；先 Ctrl+C 停止候选服务，清除测试路径环境变量，再启动正式入口：

   ```powershell
   & $py -B .\scripts\rebuild_gateway_index.py --resume $buildId --activate
   Remove-Item Env:MUSEUM_GATEWAY_INDEX, Env:MUSEUM_RUNTIME_DIR -ErrorAction SilentlyContinue
   .\server\start_gateway.bat
   ```

   使用 `start_gateway.bat` 前关闭独立隧道避免 14000 冲突；完成后可 `Remove-Item Env:LITELLM_API_KEY`。

### 构建批次与缓存

- 每个批次目录含 `sources.json`、`checkpoints/`、Chroma 数据、`manifest.json`、`ready`。不要修改其中文档/向量/摘要；校验失败拒绝启动。manifest 分别记录原始 checkpoint 和实际落库向量摘要，容许建库 float32 归一化微小舍入，ready 后实际向量摘要仍严格校验。
- 建库保留逐条 checkpoint；完成后从已校验 checkpoint 做整集合写入，使 Chroma 1.5.9 尾批持久化，不重复请求模型；加载/激活只校验，不自动修补或重试掩盖坏库。
- `active.json` 是显式激活指针，不是数据库；不要手改。切回先前验收批次：用其 `build_id` 执行 `--resume <id> --activate`。
- 当前正式批次 `20261129T032653Z-37099ef6a812`（28 图、672 文本、2048 维）；先前测试批次 `20261129T030159Z-310b15d38bad` 保留追溯，正式批次复用其已校验的 700 条 checkpoint，在新目录完成持久化修复，不增加模型调用。中断批次保留续跑；不要清理正在使用的批次。
- 测试输出在 `data/test_output/gateway/`，测试缓存在其 `runtime/`；正式缓存在 `server/gateway_runtime/`。两者不提交 Git，不存 Key 或 SSH 密码。
- 正式缓存按原逻辑保留最近 200 文件，并非按时间自动删除。清理自己的测试缓存前先停测试服务；有游客数据的历史缓存按单位留存要求处理，不能擅自批量删除。
- `data/models/`、`data/knowledge_base/`、`data/vector_db/`、`data/test_output/` 为保留资产；本次目录整理仅移动位置，未改动内容。

## 6. 环境变量

| 变量 | 含义 |
|---|---|
| `MUSEUM_BACKEND` | `local`（默认）或 `gateway`；统一启动器显式设 gateway 并关 mock |
| `LITELLM_API_KEY` | 项目专用 Key，仅后端/构建使用，交互或环境提供 |
| `MUSEUM_GATEWAY_BASE` | 默认 `http://127.0.0.1:14000/v1`，必须由可信隧道提供；管理员提供 HTTPS 网关时可覆盖 |
| `MUSEUM_GATEWAY_INDEX` | 测试候选索引路径；不设置则读取 `active.json` 指针 |
| `MUSEUM_RUNTIME_DIR` | 隔离运行缓存位置（测试用） |
| `MUSEUM_GATEWAY_TIMEOUT` | 单次网络响应等待，默认 45 秒 |
| `MUSEUM_GATEWAY_CONF` / `MUSEUM_GATEWAY_GUESS` | 新模型识别阈值，默认 0.85 / 0.65；分数为相似度非概率 |
| `MUSEUM_PORT` / `MUSEUM_HTTPS_PORT` | 双端口启动器端口，默认 8000 / 8443 |
| `MUSEUM_DATA_ROOT` / `MUSEUM_BASE` | 覆盖数据根目录；默认 `<仓库根>/data`，兼容旧测试/脚本传 `MUSEUM_BASE` |
| `MUSEUM_MOCK` | `1` 时不加载模型返回假数据，仅预览/测试 |
| `MUSEUM_PYTHON` | 启动脚本使用的 Python 解释器路径（可选，覆盖 `python_path.txt`） |

## 7. 停止、重启与后台进程

常规运行以启动窗口为准：窗口内 `Ctrl+C` 停止；不要关闭编辑器就假设后台服务已停。需要确认后台进程时，先核对 Win32 命令行，不要只凭旧 PID 或占用端口杀进程：

```powershell
Get-CimInstance Win32_Process |
  Where-Object { $_.CommandLine -like '*run_gateway.py*' -or $_.CommandLine -like '*run.py*' } |
  Select-Object ProcessId, CommandLine
```

重启后访问 `/api/health` 确认 `mock=false`、`models.backend=gateway`、`models.index_build` 为正式批次。恢复本地模式前先停止统一后端，再运行 `start_server.bat`。不要同时建两个 14000 隧道，不停止未知端口占用进程。

## 8. 测试入口与部署验收

```powershell
$env:PYTHONUTF8 = '1'
& $py -B .\scripts\test_gateway_client.py -q
& $py -B .\scripts\test_gateway_index.py
& $py -B .\scripts\test_gateway_api.py -q
& $py -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8000 --output .\data\test_output\gateway\formal-live-results.json
```

实验室样本不代表真实游客场景准确率；当前运行状态以 `/api/health` 为准，验收边界见 [ARCHITECTURE.md](ARCHITECTURE.md)。

Android 联调构建：

```powershell
$env:JAVA_HOME = 'D:\Androidcstudio\jbr'   # 或本机 JDK 17，如 C:\Users\<用户>\.jdks\jbr-17.0.14
$env:ANDROID_HOME = 'D:\AndroidSDK'
cd D:\MuseumGlasses\app\android\android-app
.\gradlew.bat clean assembleDebug --offline --console=plain
```

产物：`app\build\outputs\apk\debug\app-debug.apk`；装机与操作见 [app/android/android-app/README.md](../app/android/android-app/README.md)。
