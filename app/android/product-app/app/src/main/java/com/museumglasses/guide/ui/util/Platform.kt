package com.museumglasses.guide.ui.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.File

/** 连接眼镜需要的运行时权限（随系统版本不同）。 */
fun glassesPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)   // Android 10/11 扫描 BLE 需要
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }
}.toTypedArray()

fun Context.hasPermissions(perms: Array<String>): Boolean =
    perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

fun Context.hasMicPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * 用手机麦克风录一段追问（AAC / m4a，16 kHz 单声道）。后端用 ffmpeg 转码后做 ASR，上限 30 s。
 * 眼镜录音（.opus，文件头 4B 41）能否被后端解码尚未验证，第一版不用。
 */
class PhoneRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    val isRecording get() = recorder != null

    fun start(): Boolean {
        if (recorder != null) return true
        val out = File(context.cacheDir, "question-${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16_000)
            r.setAudioChannels(1)
            r.setAudioEncodingBitRate(32_000)
            r.setMaxDuration(30_000)
            r.setOutputFile(out.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            file = out
            startedAt = System.currentTimeMillis()
            true
        } catch (e: Exception) {
            r.release()
            out.delete()
            false
        }
    }

    /** @return 录音文件；太短（< 0.8 s）或失败返回 null */
    fun stop(): File? {
        val r = recorder ?: return null
        val f = file
        val long = System.currentTimeMillis() - startedAt >= 800
        recorder = null
        file = null
        val ok = try {
            r.stop(); true
        } catch (e: RuntimeException) {
            false
        } finally {
            r.release()
        }
        return if (ok && long && f != null && f.length() > 0) f else { f?.delete(); null }
    }

    fun cancel() {
        stop()?.delete()
    }
}
