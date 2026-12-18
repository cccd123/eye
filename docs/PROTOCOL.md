# 通信协议

本文记录眼镜（V821/JL7018）与 Android 手机之间的 BLE 协议、手机连接眼镜热点的 HTTP 文件接口，以及电脑后端 HTTP 接口概览。电脑后端字段细节见 [ARCHITECTURE.md](ARCHITECTURE.md)。

## 1. 链路总览

```text
Android App ──BLE（GATT FFF2 通知等）──▶ JL7018 ──UART──▶ V821/E907
Android App ──Wi-Fi 连眼镜 AP：AIAP──▶ HTTP GET /files/...（V821 httpd）
```

两条通道互不替代：BLE 只负责下发命令与接收上报，文件本身通过设备热点 + HTTP 传输。AP 模式由手机 BLE 指令控制启动；手机连接热点后需等 DHCP 拿到 IPv4 再发 HTTP。

## 2. BLE 帧与 TLV

帧格式：

```text
[0]=0x55 [1]=0xAA [2]=seq [3]=cmd [4]=type [5..6]=len(LE16) [7..]=TLV payload
```

- `type`：`1` 请求，`2` 应答，`3` 通知。
- 应答按 `Cmd + Seq` 严格配对；同 Seq 可重试（客户端实现最多 2 次），有截止时间，写失败/超时需取消 pending。
- 连接后先协商 MTU（实现先尝试 247，失败回退），完成订阅与串行就绪后再执行设备动作；执行设备动作前同步时间。
- BLE 特征使用 `FFF2` 通知（具体 UUID/服务以当前 Android 源码为准：`app/android/android-app/app/src/main/java/com/clj/blesample/glasses/GlassesBleClient.java`）。

TLV / 报文常量（当前源码 `GlassesProtocol.java`）：

| 类别 | 常量 | 值 | 含义 |
|---|---|---|---|
| 命令 | `CMD_GET_INFO` | `0x10` | 查询设备信息 |
| 命令 | `CMD_REPORT` | `0x11` | 设备上报（通知） |
| 命令 | `CMD_SET_TIME` | `0x2F` | 同步时间 |
| 命令 | `CMD_PHOTO` | `0x30` | 拍照 |
| 命令 | `CMD_VIDEO` | `0x31` | 录像 |
| 命令 | `CMD_AUDIO` | `0x32` | 录音 |
| 命令 | `CMD_AI_PHOTO` | `0x33` | AI 拍照 |
| 命令 | `CMD_DELETE_FILE` | `0x34` | 删除文件 |
| 命令 | `CMD_CLEAR_FILES` | `0x35` | 清空文件 |
| 命令 | `CMD_WIFI_SWITCH` | `0x36` | Wi-Fi 开关 |
| 命令 | `CMD_SET_AP` | `0x37` | 设置 AP 账号/密码 |
| 命令 | `CMD_WIFI_MODE` | `0x39` | 切换 AP/STA 模式 |
| 命令 | `CMD_V821_POWER` | `0xA0` | V821 电源 |
| TLV/信息 | `INFO_WIFI_SWITCH` | `0x13` | Wi-Fi 开关信息 |
| TLV/信息 | `INFO_AP_ACCOUNT` | `0x14` | AP 账号信息（经 `0x10` 查询 TLV） |
| TLV/信息 | `INFO_WIFI_MODE` | `0x16` | Wi-Fi 模式信息 |
| 上报 | `REPORT_HOTSPOT_READY` | `0x10` | 热点就绪上报 TLV |
| 模式 | `WIFI_MODE_AP` / `WIFI_MODE_STA` | `0x00` / `0x01` | AP / STA |

注意：设备 `dmesg` 中的 AGLink 协议版本与历史 `_ag4` 头文件版本不同；源码/设备镜像一致性未确认。BLE AP 模式值 `0x00` 与 V821 固件 AGLink 的 PHOTO=0 / DOWNLOAD=2 是不同编号体系，不能用把 `0x39` payload 改为 `2` 的方式切换启动模式。完整 JL7018↔E907 UART 启动模式切换协议尚未取得，不能凭 BLE 文档推断。

## 3. AP 启动顺序（真机成功实现）

```text
手机                                         眼镜（BLE）                  眼镜（V821）
 | 0x2F 时间同步 ---------------------------> | 写 RTC                       |
 | 0x30 拍照 -------------------------------> | ---------------------------> 拍一张，写 /mnt/UDISK
 | 等响应 0x00 + 等约 1.2 s 落盘               |                              |
 | 0x36 打开 Wi-Fi --------------------------> |                              |
 | 0x37 设置 SSID/密码（立即生效） ----------> |                              |
 | 0x39 切换 AP 模式 ------------------------> | ---------------------------> 启动热点
 | <------------------ 0x11 通知 TLV 0x10=1  | 热点就绪上报（关键）           |
 | 连接热点 AIAP → 等 DHCP 拿到 IPv4           |                              |
 | GET /files/ -----------------------------> | ---------------------------> httpd 返回最新 JPEG
 | 逐个 GET /files/<name> -------------------> | ---------------------------> 读取文件
 | 录像 GET /files/video-<ts> ---------------> | ---------------------------> fileser_send_dir 发整个目录
 | 调试阶段默认保留设备文件；不发删除/清空       |                              |
 | 0x36 关闭 Wi-Fi --------------------------> |                              |
```

关键规则：

1. **真机成功实现顺序为 `0x36 → 0x37 → 0x39`**：`0x36` 打开 Wi-Fi（`wifiSwitch(true)`）→ `0x37` 设置 AP 账号（`setApAccount()`）→ `0x39` 切换 AP 模式（`wifiMode(WIFI_MODE_AP)`），并等待 `0x11` TLV `0x10=1`。其中 **`0x37` 必须早于 `0x39`**（有厂家 2026-08-07 日志支持）。
2. **`0x36` 的必要性未验证**：它包含在 2026-12-18 真机成功实现中，但没有控制变量实验证明其不可缺少；当前源码在 `0x36` 无响应时捕获异常并继续后续步骤，不能把 `0x36` 写成已验证必需。
3. 必须等待 `0x11` 上报中 TLV `0x10 = 0x01`（热点启动成功），`0x39` 的 Response 只代表模式切换被接受。
4. 连上热点后需等 DHCP 取得 IPv4，`onAvailable` 回调时可能还没有 IP。
5. 拍照/录音/录像在需要停止时自动补停止指令；不发停止，mp4/opus 不封头且目录不可见。
6. 测试热点历史配置：SSID `AIAP`、2.4 GHz、信道 `2412`、IP/网关 `192.168.31.1`；密码仅为历史测试值，记录在 [Android 联调说明](../app/android/android-app/README.md) 并标明历史属性，不可用于正式环境。

> **源码一致性**：当前 `GlassesFlow.startAp` 执行顺序为 `0x36 → 0x37 → 0x39`；提交 `fdc8f5a` 已采用该顺序，`fa9f387` 仅执行 `git mv`，未改变实现。

## 4. 文件服务（AP 模式 HTTP）

- **`/files/`**：返回设备最新一张 JPEG 原始字节（`GET /files/`）；`/files/<文件名>` 按名取根目录文件（如 `.opus`、`.jpg`）；`/files/<目录名>` 请求录像目录时**必须用裸目录名**（如 `/files/video-<时间戳>`，不带 `.mp4`），设备通过 `fileser_send_dir` 整体发送。
- 录像实际存为目录 `video-<时间戳>/`，内含 `<ts>.mp4`、`frame-<ts>.txt`、`gyro-<ts>.txt`。请求 `/files/<目录>/<file>.mp4` 返回 404；旧读法 `GET /files/xxx.mp4` 也不成立。
- **`/media/`** 仅下载模式 **mode 2** 使用；AP 模式下不监听。历史真机（2026-12-10）曾记录 80 端口未监听，2026-12-18 链路打通；当前状态以真机实测为准。
- **`Content-Length` 不可信**：设备可返回 4～8 GB 级别的异常值，且响应发完不主动关连接。不能按 `Content-Length` 读取，也不能等待 EOF：
  - 图片：扫描 JPEG 结束符 `FF D9` 定界，截取到结束符为止；
  - 音频/视频：靠读超时作为结束兜底，读取到超时无新数据后完成（客户端需设置合理超时）；
  - 下载后校验文件并写入唯一 `.part`/最终文件，避免半包覆盖。
- 仅允许连接 `192.168.31.1:80`，其他网关明确报错；Android `network_security_config` 仅允许该地址明文 HTTP，不要给正式 App 开全局明文。
- App 内文件保存在专属目录 `Android/data/com.clj.blesample.hardwaredebug/files/AIGlasses/`，不是 V821 `/mnt/UDISK`，也不是后端缓存。

## 5. 已知真机结果与限制

2026-12-18 真机验收（华为 ELS-AN00，Android 12，全程不开 USB）：

- 照片 615,191 B，MD5 与设备原件一致；
- 录音 4,096 B，MD5 与设备原件一致（旧记录另有 `MD5 E8F1DF053D67DC4B98BE5CFCF140C8E3`）；
- 录像 8,081,381 B；
- BLE 指令 → 热点建立 → DHCP → HTTP 下载 → 手机落盘全链路通过。

已知限制：

1. 录像尾部拼接了姿态文本 `frame-<ts>.txt`、`gyro-<ts>.txt`（约 180 KB），尾部不是干净 MP4；播放器通常可忽略，App 自动截断尚未实现。
2. 录音 `.opus` 头是 `4B 41`（KA）而非标准 `OggS`，手机自带播放器能否直接播放未验证。
3. 设备文件删除未真机验证：设备有 `POST /files/deletefile`，App 有 BLE `0x34` 代码，但默认 `deleteAfterDownload=false`，文件会累积；`0x35` 清空同样未验收。
4. 联调 App 不接后端 `/api/ask`，不做模型上传，“拍照+识别”贯通不在此 App。

## 6. 电脑后端 HTTP 一览

- 端口：HTTP 8000，HTTPS 8443（手机浏览器麦克风需要 HTTPS）；手机网页 `/app/`。
- 核心接口：`GET /api/health`、`GET /api/artifacts`、`POST /api/ask`（multipart：`image`/`audio`/`question`/`artifact_name`/`device_id`/`persona`/`source`/`audio_format`/`response`）、`POST /api/asr`、`POST /api/speak?format=wav`、`GET /api/history`、`/ws`、`/api/device/heartbeat`、`/api/device/command`、`/api/settings`；旧接口 `/api/recognize`、`/api/explain`、`/api/speak` 保留。
- 字段、错误码、限额与安全边界见 [ARCHITECTURE.md](ARCHITECTURE.md)。
