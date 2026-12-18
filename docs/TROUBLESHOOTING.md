# 故障排查

## 1. 眼镜真机联调：六个叠在一起的根因

| # | 问题 | 表现 | 根因与处理 |
|---|---|---|---|
| 1 | 明文 HTTP 被系统拦截 | 请求未发出，`IOException: Cleartext HTTP traffic to 192.168.31.1 not permitted`，catch 后误报“网络不通” | `targetSdk 35`，Android 9+ 默认禁明文。使用 `network_security_config` 且只放行 `192.168.31.1`；不要给正式 App 开全局明文 |
| 2 | 指定 Wi-Fi 频段被系统驳回（最致命） | 连接请求约 20 ms 失败，未开始扫描；日志 `E WifiNetworkFactory: Requesting specific frequency bands is not yet supported. Rejecting` | App 曾用 `setBand(WIFI_BAND_24_GHZ)`。Android 12 不支持指定频段，直接 `onUnavailable()`。SSID+密码已足够匹配，**不要指定频段**，让系统选 |
| 3 | Wi-Fi 指令时序错误 | 热点没起或手机连不上 | 真机成功实现顺序为 `0x36` 开 Wi-Fi → `0x37` 设置 AP 账号 → `0x39` 切换 AP 模式；`0x37` 必须早于 `0x39`（有厂家 2026-08-07 日志支持），`0x36` 包含在成功实现中但必要性未验证；`0x39` Response 只代表模式切换被接受，必须等 `0x11` 上报 TLV `0x10=1`；连热点后等 DHCP 拿 IPv4 |
| 4 | 文件列表解析把垃圾当文件名 | HTTP 通但仍 404 或 0 个文件 | 纯文本兜底对任意非空 body 返回列表，把 `/files/?C=N;O=D`、`../` 当文件名；且丢掉 `/files/` 前缀。应按目录/超链接规则解析并保留前缀 |
| 5 | `Content-Length` 不可信 + 连接不关闭 | 下载卡死或永远收不完 | 设备报 4～8 GB 乱值且发完不关连接。不能按长度或 EOF 读取；图片扫 `FF D9` 定界，音视频读超时兜底，写入唯一 `.part` 再落盘 |
| 6 | 录像在设备上是目录 | `GET /files/xxx.mp4` 一直 404 | 录像存为 `video-<时间戳>/` 目录，含 `<ts>.mp4`、`frame-<ts>.txt`、`gyro-<ts>.txt`。必须请求裸目录名 `/files/video-<ts>`，由 `fileser_send_dir` 整体发送。`/media/` 仅下载模式 mode 2 使用，AP 模式不监听 |

其他次要坑：

- 旧 `WifiFileDownloader.start()` 在 API 21–28 分支发完连接请求立刻 `postError("当前手机系统版本过低")`。
- `fetchFileList()` 把 HTTP 404 与连接失败混为一谈，都报“无法连接设备”，带偏排查方向。
- `handleDeviceReport()` 把 `0x11` 的 TLV `0x01` 当 AP SSID，但协议表 `0x01` 是电量；AP 账号应使用 `0x10` 查询的 TLV `0x14`。
- AP 真机成功实现顺序为 `0x36 → 0x37 → 0x39` 并等 `0x11` TLV `0x10=1`；`0x37` 必须早于 `0x39`（有厂家 2026-08-07 日志支持），`0x36` 必要性未做控制变量验证；当前 `GlassesFlow.java` 的 `startAp` 与该顺序一致（`fdc8f5a` 已采用该实现，`fa9f387` 仅 `git mv`）。
- 联调退出控制页会取消请求并解绑热点，无法保证设备 Wi-Fi 已关；应正常完成流程让清理逻辑执行。

## 2. 构建与装机问题

- 增量编译可能报“程序包 GlassesFlow 不存在”之类假错误；`app/android/android-app/README.md` 建议带 `clean assembleDebug --offline`，不要误判为源码缺失。不升级 Gradle、AGP 或依赖版本。
- 构建环境：`JAVA_HOME` 指向本机 JDK 17（如 `D:\Androidcstudio\jbr` 或 `C:\Users\<用户>\.jdks\jbr-17.0.14`），`ANDROID_HOME=D:\AndroidSDK`；工程目录改为 `D:\MuseumGlasses\app\android\android-app`。旧文档中的 `hardware-debug\android-app` 路径已失效。
- 签名、本地 `local.properties`、构建缓存不入 Git；包名 `com.clj.blesample.hardwaredebug`，入口 `MainActivity`，不要覆盖厂家 App。

## 3. 电脑后端启动与连通性问题

- `/api/health` 连接被拒绝：先确认启动窗口是否仍在、端口是否被占用；电脑开机不等于后端运行。
- 不要同时启动 `start_gateway.bat` 和 `start_server.bat`，两者会争用 8000/8443；也不要在已有独立隧道时让 `start_gateway.bat` 再建 14000 隧道。
- `start_gateway.bat --check` 只检查模型权限及已激活索引后退出；失败时不会伪装成功。
- `start_mock.bat` 使用系统 `python`（可能不是 museum 环境），只用于界面预览，不能验证真实模型。
- 路径迁移后若脚本仍报找不到 `knowledge_base`/`vector_db`/`models`：确认使用整理后的 `data/` 结构，旧脚本绝对路径已改为从仓库根推导 `data/`；自定义数据目录用 `MUSEUM_DATA_ROOT`（兼容 `MUSEUM_BASE`）。
- 真机 gateway 测试需要可信隧道/Key 与已激活索引；没有凭据、密钥或网络时启动失败属预期。不要通过关闭 TLS 校验或把公网明文 HTTP 当可信入口来“修复”。
- 单进程忙时 503 + `Retry-After` 是设计限流，不是故障；不要加多 worker 绕过。
- 手机麦克风需要 HTTPS：手机访问 `https://电脑IP:8443` 会遇自签证书告警，正式环境应分发可信证书，不要把忽略告警当安全措施；眼镜侧仍是 HTTP 8000。

## 4. 数据与索引问题

- `GatewayIndex` 报 manifest/ready/checkpoint 校验失败或拒绝加载：不要手改批次文件或运行时修补，保持坏库拒绝启用；重新建立新批次并测试激活，具体步骤见 [DEPLOYMENT.md](DEPLOYMENT.md)。
- 旧 `vector_db` 与新 gateway 索引隔离；不能把 CLIP/BGE 向量放进 2048 维 Qwen 集合。旧库仅通过 SQLite 只读读取。
- “銅貫耳瓶”返回“知识库里还没有这件展品的资料。”是已知缺正文行为，不是报错；不要编造或借用其他展品文本。
- 模型、知识库、向量库和测试数据不随目录整理重建；也不在 Git 中。清理缓存前先区分正式 `server/gateway_runtime/` 与测试 `data/test_output/`，有游客数据时按留存要求处理，不擅自批量删除。
- 若遇到 Git LFS 或数据误改，禁止 `git lfs migrate`、重写历史、强制推送、`git reset --hard`、`git clean -fd`、删除 `.git/lfs`；先保留现场再核对校验值。

## 5. 安全边界提醒

- 无用户/设备鉴权，`/api/history`、`/ws` 与缓存照片/音频按单机受控使用设计；不要把 8000/8443 直接映射到公网。
- 真实 Key/SSH 密码只交互输入或环境变量；出现日志/截图/报告泄露风险时立即撤销并更换，不写入仓库。文档和测试不包含真实凭据。
