package com.museumglasses.guide.glasses

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.util.Log
import com.clj.fastble.BleManager
import com.clj.fastble.callback.BleGattCallback
import com.clj.fastble.callback.BleScanCallback
import com.clj.fastble.data.BleDevice
import com.clj.fastble.exception.BleException
import com.clj.fastble.scan.BleScanRuleConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 眼镜电量：0x10/0x11 TLV01 Byte0，bit7 = 充电中，bit6~0 = 电量 0~100（原厂协议 v1.2）。 */
data class Battery(val percent: Int, val charging: Boolean)

data class FoundDevice(val name: String, val mac: String, val rssi: Int, internal val raw: BleDevice)

sealed interface GlassesState {
    data object Disconnected : GlassesState
    data class Connecting(val name: String) : GlassesState
    data class Connected(val name: String, val mac: String) : GlassesState
    data class Failed(val message: String) : GlassesState
}

class BleTimeoutException(message: String) : IOException(message)

/**
 * 眼镜 BLE 连接与请求的协程封装。底层直接复用调试 App 已真机验证的
 * GlassesBleClient（订阅 → MTU 247 → 就绪、Cmd+Seq 配对、同 Seq 重发）。
 */
class GlassesManager(private val app: Application) {

    private val _state = MutableStateFlow<GlassesState>(GlassesState.Disconnected)
    val state: StateFlow<GlassesState> = _state.asStateFlow()

    private val _battery = MutableStateFlow<Battery?>(null)
    val battery: StateFlow<Battery?> = _battery.asStateFlow()

    private val _scanResults = MutableStateFlow<List<FoundDevice>>(emptyList())
    val scanResults: StateFlow<List<FoundDevice>> = _scanResults.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    /** 最近一次收到的 SDP；每次起热点前清空。 */
    private val sdp = MutableStateFlow<SdpInfo?>(null)

    @Volatile private var client: GlassesBleClient? = null
    @Volatile private var device: BleDevice? = null

    fun init() {
        BleManager.getInstance().init(app)
        BleManager.getInstance()
            .enableLog(false)
            .setReConnectCount(1, 5000)
            .setConnectOverTime(20_000)
            .setOperateTimeout(5000)
    }

    val isBluetoothOn: Boolean get() = BleManager.getInstance().isBlueEnable

    // ───────────────────────── 扫描 ─────────────────────────

    /**
     * @param namePrefixes 只列出名称以这些前缀开头的设备；为空则列出全部。
     * 目前只知道样机名 SZ-AIglass_281C；原厂广播里的 CID/BID/PID 取值待厂家提供后可改为按型号过滤。
     */
    @SuppressLint("MissingPermission")
    fun startScan(namePrefixes: List<String>) {
        if (_scanning.value) return
        _scanResults.value = emptyList()
        BleManager.getInstance().initScanRule(BleScanRuleConfig.Builder().setScanTimeOut(10_000).build())
        BleManager.getInstance().scan(object : BleScanCallback() {
            override fun onScanStarted(success: Boolean) {
                _scanning.value = success
            }

            override fun onScanning(bleDevice: BleDevice?) {
                val d = bleDevice ?: return
                // 眼镜的广播包只有厂商数据、不带设备名；系统蓝牙缓存里也没有它时
                // BluetoothDevice.getName() 返回 null。名字为空必须用 MAC 兜底，
                // 否则设备会被整条丢掉（Android 12 上表现就是列表永远为空）。
                val name = runCatching { d.name }.getOrNull().orEmpty()
                val mac = d.mac.uppercase()
                val isGlasses = name.startsWith("SZ-AIglass", ignoreCase = true) ||
                    KNOWN_MAC_PREFIXES.any { mac.startsWith(it) } ||
                    looksLikeGlasses(d.scanRecord)
                if (namePrefixes.isNotEmpty() && !isGlasses) return
                val label = name.ifEmpty { d.mac }
                val found = FoundDevice(label, d.mac, d.rssi, d)
                _scanResults.value = (_scanResults.value.filter { it.mac != d.mac } + found)
                    .sortedByDescending { it.rssi }
            }

            override fun onScanFinished(scanResultList: MutableList<BleDevice>?) {
                _scanning.value = false
            }
        })
    }

    fun stopScan() {
        runCatching { BleManager.getInstance().cancelScan() }
        _scanning.value = false
    }

    /**
     * 眼镜广播里的厂商自定义数据为 AD type 0xFF + 厂商 ID 0xB822（线上字节序 22 B8）。
     * 真机抓包：1e ff 22 b8 00 c3 f0 01 20 4f bb dd 1b 85 b1 ...
     * 用它识别眼镜，避免依赖系统缓存里的设备名。
     */
    private fun looksLikeGlasses(record: ByteArray?): Boolean {
        if (record == null || record.size < 4) return false
        var i = 0
        while (i < record.size) {
            val len = record[i].toInt() and 0xFF
            if (len == 0) break
            if (i + 1 >= record.size) break
            val type = record[i + 1].toInt() and 0xFF
            if (type == 0xFF && i + 3 < record.size) {
                val vid = ((record[i + 3].toInt() and 0xFF) shl 8) or (record[i + 2].toInt() and 0xFF)
                if (vid == 0xB822) return true
            }
            i += len + 1
        }
        return false
    }

    // ───────────────────────── 连接 ─────────────────────────

    suspend fun connect(found: FoundDevice) = connectInternal(found.raw, found.name)

    /** 用保存的 MAC 直接重连，无需扫描。 */
    suspend fun connect(mac: String, name: String) {
        val adapter = app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            ?: throw IOException("蓝牙不可用")
        val adapterDevice = adapter.getRemoteDevice(mac)
        connectInternal(BleDevice(adapterDevice, 0, null, 0), name)
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectInternal(target: BleDevice, name: String): Unit = withContext(Dispatchers.Main) {
        stopScan()
        disconnect()
        _state.value = GlassesState.Connecting(name)
        var gattDevice: BleDevice? = null
        try {
            val connected = CompletableDeferred<BleDevice>()
            BleManager.getInstance().connect(target, object : BleGattCallback() {
                override fun onStartConnect() {}

                override fun onConnectFail(bleDevice: BleDevice?, exception: BleException?) {
                    connected.completeExceptionally(IOException("连接失败：" + (exception?.description ?: "未知原因")))
                }

                override fun onConnectSuccess(bleDevice: BleDevice?, gatt: BluetoothGatt?, status: Int) {
                    connected.complete(bleDevice ?: target)
                }

                override fun onDisConnected(isActiveDisConnected: Boolean, d: BleDevice?, gatt: BluetoothGatt?, status: Int) {
                    Log.w(TAG, "BLE 断开 active=$isActiveDisConnected status=$status")
                    if (!connected.isCompleted) {
                        connected.completeExceptionally(IOException("连接中断"))
                    }
                    if (device?.mac == d?.mac) {
                        client?.close()
                        client = null
                        device = null
                        _battery.value = null
                        _state.value = if (isActiveDisConnected) GlassesState.Disconnected
                        else GlassesState.Failed("眼镜已断开")
                    }
                }
            })
            val dev = withTimeoutOrNull(25_000) { connected.await() } ?: throw IOException("连接超时")
            gattDevice = dev
            val c = GlassesBleClient(dev)
            c.setNotifyListener { onNotify(it) }
            // 订阅 FFF2 → 协商 MTU 247 → 就绪（调试 App 已验证的顺序）
            val opened = withTimeoutOrNull(10_000) {
                suspendCancellableCoroutine { cont ->
                    c.open({ if (cont.isActive) cont.resume(Unit) }) { msg ->
                        if (cont.isActive) cont.resumeWithException(IOException(msg))
                    }
                }
            }
            if (opened == null) {
                c.close()
                throw IOException("眼镜通信通道未就绪")
            }
            device = dev
            client = c
            _state.value = GlassesState.Connected(name, dev.mac)
            runCatching { refreshBattery() }
            Unit
        } catch (e: Exception) {
            disconnect()
            gattDevice?.let { runCatching { BleManager.getInstance().disconnect(it) } }
            _state.value = GlassesState.Failed(e.message ?: "连接失败")
            throw e
        }
    }

    fun disconnect() {
        client?.close()
        client = null
        device?.let { runCatching { BleManager.getInstance().disconnect(it) } }
        device = null
        _battery.value = null
        if (_state.value !is GlassesState.Failed) _state.value = GlassesState.Disconnected
    }

    val isConnected: Boolean get() = client?.isReady == true

    // ───────────────────────── 请求 ─────────────────────────

    /**
     * 发送并等待同 Cmd 的应答。
     * @param timeoutMs 单次等待
     * @param totalMs 总时限；等于 timeoutMs 时不重发，默认 = timeoutMs × 3（同 Seq 重发 2 次）
     */
    suspend fun request(
        frame: ByteArray,
        cmd: Int,
        timeoutMs: Int,
        totalMs: Long = GlassesBleClient.totalTimeoutMs(timeoutMs),
    ): GlassesProtocol.Frame {
        val c = client ?: throw IOException("眼镜未连接")
        val seq = frame[2].toInt() and 0xFF
        return suspendCancellableCoroutine { cont ->
            c.request(frame, cmd, timeoutMs, totalMs, object : GlassesBleClient.ResponseCallback {
                override fun onResponse(frame: GlassesProtocol.Frame) {
                    if (cont.isActive) cont.resume(frame)
                }

                override fun onTimeout() {
                    if (cont.isActive) cont.resumeWithException(
                        BleTimeoutException("眼镜未响应（指令 0x%02X）".format(cmd))
                    )
                }

                override fun onError(msg: String) {
                    if (cont.isActive) cont.resumeWithException(IOException(msg))
                }
            })
            cont.invokeOnCancellation { c.cancelRequest(cmd, seq) }
        }
    }

    /** 控制类指令：应答 payload[0] == 0x00 为成功（原厂协议所有控制指令只定义 00/01）。 */
    suspend fun requireOk(frame: ByteArray, cmd: Int, timeoutMs: Int, totalMs: Long = GlassesBleClient.totalTimeoutMs(timeoutMs)) {
        val r = request(frame, cmd, timeoutMs, totalMs)
        if (!r.success()) throw IOException("眼镜拒绝了指令 0x%02X（状态 %d）".format(cmd, r.statusCode()))
    }

    suspend fun refreshBattery(): Battery? {
        val r = request(GlassesProtocol.query(GlassesProtocol.INFO_BATTERY), GlassesProtocol.CMD_GET_INFO, 3000)
        val b = parseBattery(GlassesProtocol.findTlv(r.payload, GlassesProtocol.INFO_BATTERY)?.value)
        if (b != null) _battery.value = b
        return b
    }

    /** 0x10/13：Wi-Fi 开关是否已打开。 */
    suspend fun isWifiOn(): Boolean {
        val r = request(GlassesProtocol.query(GlassesProtocol.INFO_WIFI_SWITCH), GlassesProtocol.CMD_GET_INFO, 2500)
        return GlassesProtocol.findTlv(r.payload, GlassesProtocol.INFO_WIFI_SWITCH)?.intLE() == 1
    }

    /**
     * 0x34 删除单个文件。原厂文档：应答 TLV01 = 状态（00 成功），TLV02 = 文件标识。
     * 同时兼容"裸 1 字节状态"的写法。尚未真机验证。
     */
    suspend fun deleteFile(name: String): Boolean {
        val r = request(GlassesProtocol.deleteFile(name), GlassesProtocol.CMD_DELETE_FILE, 4000)
        val payload: ByteArray = r.payload ?: return false
        val status = GlassesProtocol.findTlv(payload, 0x01)
        val statusValue: ByteArray? = status?.value
        return if (statusValue != null && statusValue.size == 1) statusValue[0].toInt() == 0
        else payload.size == 1 && payload[0].toInt() == 0
    }

    /** 0x35 清空眼镜上的全部文件。 */
    suspend fun clearAllFiles() {
        requireOk(GlassesProtocol.clearFiles(), GlassesProtocol.CMD_CLEAR_FILES, 8000, 8000)
    }

    fun resetSdp() {
        sdp.value = null
    }

    suspend fun awaitSdp(timeoutMs: Long): SdpInfo? =
        withTimeoutOrNull(timeoutMs) { sdp.filterNotNull().first() }

    private fun onNotify(f: GlassesProtocol.Frame) {
        if (f.cmd != GlassesProtocol.CMD_REPORT) return
        parseBattery(GlassesProtocol.findTlv(f.payload, GlassesProtocol.REPORT_BATTERY)?.value)?.let { _battery.value = it }
        SdpInfo.fromReportPayload(f.payload)?.let {
            Log.i(TAG, "SDP $it")
            sdp.value = it
        }
    }

    private fun parseBattery(v: ByteArray?): Battery? {
        if (v == null || v.isEmpty()) return null
        val b = v[0].toInt() and 0xFF
        val pct = b and 0x7F
        if (pct > 100) return null
        return Battery(pct, (b and 0x80) != 0)
    }

    private companion object {
        const val TAG = "GlassesManager"
        /** 样机广播 MAC 前缀（E2:16:70:B6:28:1C）。广播包不带名字时靠它识别。 */
        val KNOWN_MAC_PREFIXES = listOf("E2:16:70:B6")
    }
}
