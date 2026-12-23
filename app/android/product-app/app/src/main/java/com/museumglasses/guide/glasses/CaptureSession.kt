package com.museumglasses.guide.glasses

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.TimeZone

enum class CaptureStep(val label: String) {
    TakePhoto("拍照"),
    StartHotspot("眼镜开启热点"),
    JoinHotspot("连接眼镜"),
    Download("取回照片"),
    Cleanup("清理眼镜上的照片"),
}

class CaptureException(val step: CaptureStep, message: String, cause: Throwable? = null) :
    IOException(message, cause)

data class CapturedPhoto(
    val file: File,
    val deviceFileName: String,
    /** 下载后是否已从眼镜上删除。false 时界面需提示，见"删除策略"。 */
    val deletedFromGlasses: Boolean,
)

/**
 * 一次"手机触发拍照 → 取回照片"的完整流程，按 2026-12-18 真机日志调整：
 *
 *  0x2F 同步时间 → 0x30 拍照（记录发出时刻 T）→ 等 1.2 s 落盘
 *  → 0x36 开 Wi-Fi（单次 8 s 超时，不重发；实测需约 7 s）
 *  → 0x37 设置热点账号 → 0x39 切 AP
 *  → 0x10/13 确认 Wi-Fi 已开（不再等 TLV10：设备不发送，原流程白等 15 s）
 *  → 连接热点并等 IPv4（约 6 s，系统完成）→ 取 SDP 作为文件服务地址
 *  → GET media.config → 按时间窗选出本次照片 → 按名下载 → 0x34 删除
 *  → finally：0x36 关 Wi-Fi、注销热点网络请求。
 *
 * 不使用 GET /files/：实测它返回的不是本次照片。
 */
class CaptureSession(
    private val context: Context,
    private val glasses: GlassesManager,
) {

    suspend fun captureAndFetch(
        credentials: ApCredentials,
        saveDir: File,
        onStep: (CaptureStep) -> Unit,
    ): CapturedPhoto = withContext(Dispatchers.IO) {
        if (!glasses.isConnected) throw CaptureException(CaptureStep.TakePhoto, "眼镜未连接")
        saveDir.mkdirs()

        // 1. 拍照
        onStep(CaptureStep.TakePhoto)
        val captureAt: Long = try {
            glasses.requireOk(GlassesProtocol.setTime(), GlassesProtocol.CMD_SET_TIME, 3000)
            val t = System.currentTimeMillis()
            glasses.requireOk(GlassesProtocol.takePhoto(), GlassesProtocol.CMD_PHOTO, 5000)
            t
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw CaptureException(CaptureStep.TakePhoto, "眼镜没有完成拍照：${e.message}", e)
        }
        delay(2500)   // 照片落盘 + JPEG 编码（真机 1.2 s 偏紧，0x36 会被无响应）

        val downloader = GlassesApDownloader(context)
        var wifiStarted = false
        try {
            // 2. 眼镜开启热点
            onStep(CaptureStep.StartHotspot)
            glasses.resetSdp()
            try {
                // 0x36 真机最长要十几秒才回；单次超时给 18 s，失败补一次（不再依赖 TLV10）
                try {
                    glasses.requireOk(GlassesProtocol.wifiSwitch(true), GlassesProtocol.CMD_WIFI_SWITCH, 18_000, 18_000)
                } catch (e: BleTimeoutException) {
                    if (e is CancellationException) throw e
                    delay(1500)
                    glasses.requireOk(GlassesProtocol.wifiSwitch(true), GlassesProtocol.CMD_WIFI_SWITCH, 18_000, 18_000)
                }
                wifiStarted = true
                if (credentials.frameLength() > MAX_FRAME) throw IOException("热点账号过长")
                glasses.requireOk(
                    GlassesProtocol.setApAccount(credentials.ssid, credentials.password),
                    GlassesProtocol.CMD_SET_AP, 4000,
                )
                glasses.requireOk(GlassesProtocol.wifiMode(GlassesProtocol.WIFI_MODE_AP), GlassesProtocol.CMD_WIFI_MODE, 4000)
                confirmWifiOn()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw CaptureException(CaptureStep.StartHotspot, "眼镜热点没有启动：${e.message}", e)
            }

            // 3. 连接热点
            onStep(CaptureStep.JoinHotspot)
            val net = try {
                downloader.joinAp(credentials.ssid, credentials.password, 25_000, null)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw CaptureException(CaptureStep.JoinHotspot, e.message ?: "连接眼镜热点失败", e)
            }
            // SDP 在手机加入热点后到达（实测比 IPv4 早 94 ms），这里稍等即可
            val sdp = glasses.awaitSdp(3000) ?: downloader.fallbackFromDhcp(net)
                ?: throw CaptureException(CaptureStep.JoinHotspot, "没有拿到眼镜的文件服务地址")
            Log.i(TAG, "文件服务 $sdp")

            // 4. 取回照片
            onStep(CaptureStep.Download)
            val (name, file) = try {
                val names = MediaConfig.parseNames(downloader.fetchText(net, sdp, "media.config"))
                val recent = names.sortedDescending().take(3).joinToString(" ")
                Log.i(TAG, "media.config ${names.size} 项；captureAt=$captureAt；最近3个: $recent")
                val picked = MediaConfig.selectCapturedPhoto(
                    names, captureAt, WINDOW_BEFORE_MS, WINDOW_AFTER_MS, TimeZone.getDefault(),
                ) ?: throw IOException(
                    "眼镜上没有找到刚拍的照片（共 ${names.size} 个；最近: $recent；" +
                        "拍照时刻 " + java.text.SimpleDateFormat("MMdd HH:mm:ss", java.util.Locale.US)
                            .format(java.util.Date(captureAt)) + "）"
                )
                picked to downloader.downloadPhoto(net, sdp, picked, saveDir)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw CaptureException(CaptureStep.Download, e.message ?: "取回照片失败", e)
            }

            // 5. 从眼镜上删除这张照片（隐私：照片不能留给下一位游客）
            onStep(CaptureStep.Cleanup)
            val deleted = deleteWithRetry(name)
            CapturedPhoto(file, name, deleted)
        } finally {
            withContext(NonCancellable) {
                if (wifiStarted) {
                    runCatching {
                        glasses.request(GlassesProtocol.wifiSwitch(false), GlassesProtocol.CMD_WIFI_SWITCH, 3000)
                    }.onFailure { Log.w(TAG, "关闭眼镜 Wi-Fi 失败: ${it.message}") }
                }
                downloader.close()
            }
        }
    }

    /** 0x39 应答后查一次 Wi-Fi 开关；未开则每 1.2 s 再查，最多 5 次。查不到也继续：入网请求会在 25 s 内持续扫描。 */
    private suspend fun confirmWifiOn() {
        repeat(5) { i ->
            val on = runCatching { glasses.isWifiOn() }.getOrDefault(false)
            if (on) return
            if (i < 4) delay(1200)
        }
        Log.w(TAG, "0x10/13 未确认 Wi-Fi 开启，继续尝试入网")
    }

    private suspend fun deleteWithRetry(name: String): Boolean {
        repeat(2) {
            val ok = runCatching { glasses.deleteFile(name) }.getOrDefault(false)
            if (ok) return true
            delay(500)
        }
        Log.w(TAG, "眼镜上的照片 $name 删除失败")
        return false
    }

    private companion object {
        const val TAG = "CaptureSession"
        const val MAX_FRAME = GlassesBleClient.REQUESTED_MTU - 3
        /** 文件名时间戳允许比 0x30 发出时刻早 5 s、晚 30 s（实测晚 0.3 s）。 */
        const val WINDOW_BEFORE_MS = 5_000L
        const val WINDOW_AFTER_MS = 30_000L
    }
}
