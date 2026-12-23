# 部署与运维

以下命令使用 PowerShell，在仓库根目录 `D:\MuseumGlasses` 执行。

## 1. 环境

- Windows 10/11，Python 3.11+。
- 网关模式依赖：`server/requirements-gateway.txt`
- 本地模式依赖：`server/requirements.txt`，另需 `data/models/`

```powershell
$py = 'D:\Anaconda3\envs\museum\python.exe'
& $py -m pip install -r .\server\requirements-gateway.txt
```

## 2. 启动

**网关模式（主用）**

首次使用，新建 `server/local.env.bat`（已被 Git 忽略）：

```bat
set "MUSEUM_SSH_HOST=<服务器地址>"
set "MUSEUM_SSH_USER=<用户名>"
```

双击 `server/start_gateway.bat`，按提示输入 API Key 和 SSH 密码。只检查不启动：

```powershell
.\server\start_gateway.bat --check
```

首次连接前，先向管理员核对 SSH 主机指纹并加入 `known_hosts`。

**本地模式（备用）**

双击 `server/start_server.bat`。模型加载约需 4 分钟。

**模拟模式（仅看界面）**

双击 `server/start_mock.bat`，返回的是假数据。

关闭启动窗口即停止服务。切换模式前，先停止当前后端。

## 3. 验证

打开 `http://localhost:8000/api/health`：

| 字段 | 网关模式 | 本地模式 |
|---|---|---|
| `mock` | `false` | `false` |
| `models.backend` | `gateway` | 无此字段 |
| `models.llm` | `qwen3.8-27b` | 本地或在线模型名 |

`asr: lazy` 表示首次语音提问时才加载模型。

## 4. 手机连接

1. 手机与电脑连同一个 Wi-Fi。
2. 用 `ipconfig` 查看 WLAN 的 IPv4 地址。
3. 在 App 填 `http://<电脑IP>:8000`，点「测试连接」。

不能填 `localhost`。IP 变化后需重新填写。手机网页使用麦克风时，访问 `https://<电脑IP>:8443/app/`。

## 5. 重建网关索引

更换图片、资料或向量模型后执行。脚本只新建批次，不覆盖旧批次。

```powershell
# 终端 1：建立隧道并保持开启
& $py -B .\server\gateway_tunnel.py --host <服务器> --user <用户名>

# 终端 2：构建
$env:PYTHONUTF8 = '1'
$env:LITELLM_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host 'API Key' -AsSecureString)).Password
& $py -B .\scripts\rebuild_gateway_index.py
# 中断后续跑
& $py -B .\scripts\rebuild_gateway_index.py --resume <build_id>
```

先测试候选批次：

```powershell
$env:MUSEUM_BACKEND = 'gateway'
$env:MUSEUM_GATEWAY_INDEX = "D:\MuseumGlasses\data\vector_db\gateway-qwen3-vl-embedding-2b\<build_id>"
$env:MUSEUM_RUNTIME_DIR = 'D:\MuseumGlasses\data\test_output\gateway\runtime'
& $py -B -m uvicorn main:app --app-dir .\server --host 127.0.0.1 --port 8001
```

候选后端保持运行，在终端 3 测试：

```powershell
$py = 'D:\Anaconda3\envs\museum\python.exe'
& $py -B .\scripts\test_gateway_live.py --url http://127.0.0.1:8001
```

通过后停止候选后端，在终端 2 激活：

```powershell
& $py -B .\scripts\rebuild_gateway_index.py --resume <build_id> --activate
Remove-Item Env:MUSEUM_GATEWAY_INDEX, Env:MUSEUM_RUNTIME_DIR, Env:LITELLM_API_KEY
```

最后关闭终端 1 的隧道，再启动正式后端。回退时，激活旧的 `build_id`。

## 6. 环境变量

| 变量 | 说明 |
|---|---|
| `MUSEUM_BACKEND` | `local`（默认）或 `gateway` |
| `LITELLM_API_KEY` | 网关 Key |
| `MUSEUM_GATEWAY_BASE` | 网关地址，默认本机隧道 `http://127.0.0.1:14000/v1` |
| `MUSEUM_GATEWAY_INDEX` | 指定索引，默认读取 `active.json` |
| `MUSEUM_GATEWAY_TIMEOUT` | 单次网络等待，默认 45 秒 |
| `MUSEUM_GATEWAY_CONF` / `_GUESS` | 网关确认 / 猜测阈值，默认 0.85 / 0.65 |
| `MUSEUM_CONF` / `MUSEUM_GUESS` | 本地确认 / 猜测阈值，默认 0.68 / 0.50 |
| `MUSEUM_ASR_MODEL` | 本地 ASR 模型名或路径 |
| `MUSEUM_LLM_API_KEY` | 本地模式改用在线大模型 |
| `MUSEUM_DATA_ROOT` | 数据目录，默认 `<仓库>/data` |
| `MUSEUM_RUNTIME_DIR` | 运行缓存目录 |
| `MUSEUM_PORT` / `MUSEUM_HTTPS_PORT` | 默认 8000 / 8443 |
| `MUSEUM_PYTHON` | 网关启动脚本使用的 Python 路径 |

## 7. 测试

```powershell
$env:PYTHONUTF8 = '1'
& $py -B .\scripts\test_gateway_client.py -q
& $py -B .\scripts\test_gateway_index.py
& $py -B .\scripts\test_gateway_api.py -q
```

App 构建见 [正式 App](../app/android/product-app/README.md)。
