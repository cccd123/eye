package com.clj.blesample.glasses;

import android.os.SystemClock;
import android.util.Log;

import com.clj.fastble.BleManager;
import com.clj.fastble.callback.BleMtuChangedCallback;
import com.clj.fastble.callback.BleNotifyCallback;
import com.clj.fastble.callback.BleWriteCallback;
import com.clj.fastble.data.BleDevice;
import com.clj.fastble.exception.BleException;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BLE 会话层：连接 → 协商 MTU → 订阅 FFF2 → 请求/响应配对。
 *
 * 解决旧例程的三个问题：
 *   1. MTU 没确认就发 0x37（26B），MTU=23 时单包上限只有 20B；
 *   2. 一条 notify 半帧就被当成"解析失败"丢弃；
 *   3. 请求没有超时/重发，也不校验 Seq，设备迟到的响应会串到别的命令上。
 */
public class GlassesBleClient {

    private static final String TAG = "GlassesBle";

    public static final String SVC       = "0000fff0-0000-1000-8000-00805f9b34fb";
    public static final String CH_WRITE  = "0000fff1-0000-1000-8000-00805f9b34fb";
    public static final String CH_NOTIFY = "0000fff2-0000-1000-8000-00805f9b34fb";

    /** 图片数据通道，见 {@link BleImageReceiver}。 */
    public static final String CH_IMAGE  = "0000fff3-0000-1000-8000-00805f9b34fb";

    public static final int REQUESTED_MTU = 247;
    private static final int DEFAULT_TIMEOUT_MS = 3000;
    private static final int MAX_RETRY = 2;

    public interface ResponseCallback {
        void onResponse(GlassesProtocol.Frame frame);
        default void onTimeout() {}
        default void onError(String msg) {}
    }

    public interface NotifyListener {
        void onNotify(GlassesProtocol.Frame frame);
    }

    /** 测试记录用：FFF2 收到的每一帧（含请求、应答、上报）。 */
    public interface FrameTap {
        void onFrame(GlassesProtocol.Frame frame);
    }

    public interface ImagePacketListener {
        void onPacket(byte[] packet);
    }

    public interface FailCallback {
        void onFail(String msg);
    }

    private final BleDevice device;
    private final ByteArrayOutputStream rxBuffer = new ByteArrayOutputStream();
    private final Map<Integer, Pending> pending = new HashMap<>();
    private volatile NotifyListener notifyListener;
    private volatile FrameTap frameTap;
    private volatile ImagePacketListener imageListener;
    private boolean imageSubscribed;
    private volatile int mtu = 23;
    private volatile boolean ready = false;
    private volatile boolean closed = false;
    private boolean opening;
    private boolean notifySubscribed;
    private int openGeneration;

    private static final class Pending {
        final int seq;
        final int cmd;
        final ResponseCallback cb;
        final long deadlineMs;
        int retries;
        boolean done;
        Runnable timeoutTask;
        final byte[] frameBytes;   // 重发用同一帧（Seq 不变，协议要求）

        Pending(int seq, int cmd, byte[] frameBytes, long deadlineMs, ResponseCallback cb) {
            this.seq = seq;
            this.cmd = cmd;
            this.frameBytes = frameBytes;
            this.deadlineMs = deadlineMs;
            this.cb = cb;
        }
    }

    public GlassesBleClient(BleDevice device) {
        this.device = device;
    }

    // ───────────────────────── 连接 ─────────────────────────

    public void open(Runnable onReady, FailCallback onFail) {
        synchronized (pending) {
            if (closed) return;
            if (opening || ready) return;
            opening = true;
            notifySubscribed = false;
            final int generation = ++openGeneration;
            BleManager.getInstance().notify(device, SVC, CH_NOTIFY, new BleNotifyCallback() {
                @Override public void onNotifySuccess() {
                    synchronized (pending) {
                        if (closed || generation != openGeneration || !opening || notifySubscribed) return;
                        notifySubscribed = true;
                        Log.d(TAG, "FFF2 订阅成功");
                        BleManager.getInstance().setMtu(device, REQUESTED_MTU, new BleMtuChangedCallback() {
                            @Override public void onSetMTUFailure(BleException e) {
                                synchronized (pending) {
                                    if (closed || generation != openGeneration || !opening) return;
                                    mtu = Math.max(23, BleManager.getInstance().getEffectiveMtu(device));
                                    Log.w(TAG, "MTU 协商失败，沿用 " + mtu);
                                    markReady(generation, onReady);
                                }
                            }
                            @Override public void onMtuChanged(int m) {
                                synchronized (pending) {
                                    if (closed || generation != openGeneration || !opening) return;
                                    mtu = Math.max(23, m);
                                    Log.i(TAG, "MTU 协商成功: " + mtu + "，单包上限 " + (mtu - 3) + "B");
                                    markReady(generation, onReady);
                                }
                            }
                        });
                    }
                }
                @Override public void onNotifyFailure(BleException e) {
                    synchronized (pending) {
                        if (closed || generation != openGeneration) return;
                        opening = false;
                        notifySubscribed = false;
                        ready = false;
                        Log.e(TAG, "FFF2 订阅失败");
                        if (onFail != null) onFail.onFail("通知通道订阅失败: " + e.getDescription());
                    }
                }
                @Override public void onCharacteristicChanged(byte[] data) {
                    synchronized (pending) {
                        if (!closed && generation == openGeneration && notifySubscribed) onRx(data);
                    }
                }
            });
        }
    }

    private void markReady(int generation, Runnable onReady) {
        if (closed || generation != openGeneration || !opening || !notifySubscribed || ready) return;
        opening = false;
        ready = true;
        if (onReady != null) onReady.run();
    }

    public int getMtu() { return mtu; }
    public boolean isReady() { return ready; }
    public void setNotifyListener(NotifyListener l) { this.notifyListener = l; }

    public void setFrameTap(FrameTap tap) { this.frameTap = tap; }
    public void setImageListener(ImagePacketListener l) { this.imageListener = l; }

    // ───────────────────────── 图片通道 FFF3 ─────────────────────────

    /** 订阅 FFF3；已订阅则直接成功。须在没有其他 GATT 操作进行时调用。 */
    public void subscribeImage(Runnable onOk, FailCallback onFail) {
        synchronized (pending) {
            if (closed || !ready) {
                onFail.onFail("BLE 尚未就绪或已关闭");
                return;
            }
            if (imageSubscribed) {
                onOk.run();
                return;
            }
        }
        BleManager.getInstance().notify(device, SVC, CH_IMAGE, new BleNotifyCallback() {
            @Override public void onNotifySuccess() {
                synchronized (pending) {
                    if (closed) return;
                    imageSubscribed = true;
                }
                Log.i(TAG, "FFF3 订阅成功");
                onOk.run();
            }
            @Override public void onNotifyFailure(BleException e) {
                if (!closed) onFail.onFail("FFF3 订阅失败: " + e.getDescription());
            }
            @Override public void onCharacteristicChanged(byte[] data) {
                ImagePacketListener l = imageListener;
                if (!closed && l != null && data != null) l.onPacket(data);
            }
        });
    }

    public void sendImageAck(int result, FailCallback onFail) {
        if (closed || !ready) return;
        try {
            BleManager.getInstance().writeNoSplit(device, SVC, CH_IMAGE, BleImageReceiver.ack(result),
                    new BleWriteCallback() {
                        @Override public void onWriteSuccess(int cur, int total, byte[] justWrite) {}
                        @Override public void onWriteFailure(BleException e) {
                            if (!closed) onFail.onFail("FFF3 应答写入失败: " + e.getDescription());
                        }
                    });
        } catch (RuntimeException e) {
            onFail.onFail("FFF3 应答写入失败: " + e.getMessage());
        }
    }

    /** 传图期间请求更短的连接间隔；系统可能不采纳，失败不影响功能。 */
    public void setFastLink(boolean fast) {
        try {
            BleManager.getInstance().requestConnectionPriority(device, fast
                    ? android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_HIGH
                    : android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
        } catch (RuntimeException e) {
            Log.w(TAG, "调整连接间隔失败: " + e.getMessage());
        }
    }

    // ───────────────────────── 收包 ─────────────────────────

    private void onRx(byte[] data) {
        if (closed || data == null) return;
        List<GlassesProtocol.Frame> frames;
        synchronized (rxBuffer) {
            rxBuffer.write(data, 0, data.length);
            frames = GlassesProtocol.drain(rxBuffer);
        }
        for (GlassesProtocol.Frame f : frames) dispatch(f);
    }

    private void dispatch(GlassesProtocol.Frame f) {
        synchronized (pending) {
            if (closed) return;
            Log.d(TAG, String.format("RX seq=%d cmd=0x%02X type=%d len=%d",
                    f.seq, f.cmd, f.cmdType, f.payload == null ? 0 : f.payload.length));
            FrameTap tap = frameTap;
            if (tap != null) tap.onFrame(f);
            if (f.cmdType == GlassesProtocol.TYPE_REQ && f.cmd == GlassesProtocol.CMD_FILE_INFO) {
                // 协议 0x12：设备发图前可能先报文件名，须应答 0x00
                writeRaw(GlassesProtocol.frame(f.cmd, GlassesProtocol.TYPE_RESP, new byte[]{0x00}, f.seq), null);
                return;
            }
            if (f.isNotify()) {
                if (notifyListener != null) notifyListener.onNotify(f);
                return;
            }
            if (!f.isResponse()) return;
            Pending p = pending.get(f.cmd);
            if (p == null) {
                Log.w(TAG, "收到无主响应 cmd=0x" + Integer.toHexString(f.cmd) + "，丢弃");
                return;
            }
            if (p.cmd != f.cmd || p.seq != f.seq) {
                Log.w(TAG, "Cmd/Seq 不匹配，丢弃响应");
                return;
            }
            if (SystemClock.elapsedRealtime() >= p.deadlineMs) {
                timeout(p);
                return;
            }
            if (removePending(p) && p.cb != null) p.cb.onResponse(f);
        }
    }

    private boolean removePending(Pending p) {
        if (p.done || pending.get(p.cmd) != p) return false;
        p.done = true;
        pending.remove(p.cmd);
        MainHandler.postRemove(p.timeoutTask);
        return true;
    }

    private void fail(Pending p, String msg) {
        synchronized (pending) {
            if (closed || (p != null && (p.done || pending.get(p.cmd) != p))) return;
            Log.e(TAG, msg);
            if (p != null && removePending(p) && p.cb != null) p.cb.onError(msg);
        }
    }

    private void timeout(Pending p) {
        if (removePending(p) && p.cb != null) p.cb.onTimeout();
    }

    // ───────────────────────── 发送 ─────────────────────────

    /** 发送并等待同 Cmd 的 Response；超时用同一 Seq 重发（协议 5.1 节要求）。 */
    public void request(byte[] frameBytes, int cmd, ResponseCallback cb) {
        request(frameBytes, cmd, DEFAULT_TIMEOUT_MS, cb);
    }

    public static long totalTimeoutMs(int timeoutMs) {
        if (timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs 必须大于 0");
        return timeoutMs * (MAX_RETRY + 1L);
    }

    public void request(byte[] frameBytes, int cmd, int timeoutMs, ResponseCallback cb) {
        request(frameBytes, cmd, timeoutMs, timeoutMs > 0 ? totalTimeoutMs(timeoutMs) : 0, cb);
    }

    public void request(byte[] frameBytes, int cmd, int timeoutMs, long totalTimeoutMs, ResponseCallback cb) {
        final long deadlineMs = SystemClock.elapsedRealtime() + Math.max(0L, totalTimeoutMs);
        synchronized (pending) {
            if (closed || !ready) {
                if (cb != null) cb.onError("BLE 尚未就绪或已关闭");
                return;
            }
            if (frameBytes == null || frameBytes.length < 7 || (frameBytes[3] & 0xFF) != cmd
                    || timeoutMs <= 0) {
                if (cb != null) cb.onError("请求帧或超时参数无效");
                return;
            }
            if (pending.containsKey(cmd)) {
                if (cb != null) cb.onError("同 Cmd 请求仍在等待响应，拒绝新请求");
                return;
            }
            if (frameBytes.length > mtu - 3) {
                if (cb != null) cb.onError("帧长 " + frameBytes.length + "B > 单包上限 " + (mtu - 3) + "B");
                return;
            }
            if (SystemClock.elapsedRealtime() >= deadlineMs) {
                if (cb != null) cb.onTimeout();
                return;
            }
            final int seq = frameBytes[2] & 0xFF;
            final Pending p = new Pending(seq, cmd, frameBytes.clone(), deadlineMs, cb);
            p.timeoutTask = () -> {
                synchronized (pending) {
                    if (closed || p.done || pending.get(cmd) != p) return;
                    long remaining = p.deadlineMs - SystemClock.elapsedRealtime();
                    if (p.retries >= MAX_RETRY || remaining <= 0) {
                        Log.e(TAG, "cmd=0x" + Integer.toHexString(cmd) + " 无响应，放弃");
                        timeout(p);
                        return;
                    }
                    p.retries++;
                    Log.w(TAG, "cmd=0x" + Integer.toHexString(cmd) + " 超时，第 "
                            + p.retries + " 次重发（Seq 保持 " + seq + "）");
                    MainHandler.postDelayed(p.timeoutTask, Math.min(timeoutMs, remaining));
                    writeRaw(p.frameBytes, p);
                }
            };
            pending.put(cmd, p);
            MainHandler.postDelayed(p.timeoutTask, Math.min(timeoutMs,
                    Math.max(0L, deadlineMs - SystemClock.elapsedRealtime())));
            writeRaw(p.frameBytes, p);
        }
    }

    public boolean cancelRequest(int cmd, int seq) {
        synchronized (pending) {
            Pending p = pending.get(cmd);
            return p != null && p.seq == seq && removePending(p);
        }
    }

    /** 只发不收（如 0x35 清空、ACK），用于不需要等响应的场景。 */
    public void send(byte[] frameBytes) {
        synchronized (pending) { writeRaw(frameBytes, null); }
    }

    private void writeRaw(byte[] frameBytes, Pending p) {
        if (p != null && (p.done || pending.get(p.cmd) != p)) return;
        if (closed || !ready) {
            fail(p, "BLE 尚未就绪或已关闭，取消写入");
            return;
        }
        if (frameBytes == null || frameBytes.length < 7) {
            fail(p, "无效请求帧");
            return;
        }
        int capacity = mtu - 3;
        if (frameBytes.length > capacity) {
            fail(p, "帧长 " + frameBytes.length + "B > 单包上限 " + capacity + "B，取消写入");
            return;
        }
        if (p != null && SystemClock.elapsedRealtime() >= p.deadlineMs) {
            timeout(p);
            return;
        }
        Log.d(TAG, "TX seq=" + (frameBytes[2] & 0xFF) + " cmd=0x"
                + Integer.toHexString(frameBytes[3] & 0xFF) + " len=" + frameBytes.length);
        try {
            BleManager.getInstance().writeNoSplit(device, SVC, CH_WRITE, frameBytes,
                    new BleWriteCallback() {
                        @Override public void onWriteSuccess(int cur, int total, byte[] justWrite) {}
                        @Override public void onWriteFailure(BleException e) {
                            fail(p, "写失败: " + e.getDescription());
                        }
                    });
        } catch (RuntimeException e) {
            fail(p, "写入调用失败: " + e.getMessage());
        }
    }

    public void close() {
        List<Pending> cancelled;
        synchronized (pending) {
            if (closed) return;
            closed = true;
            ready = false;
            opening = false;
            notifySubscribed = false;
            notifyListener = null;
            frameTap = null;
            imageListener = null;
            cancelled = new ArrayList<>(pending.values());
            for (Pending p : cancelled) removePending(p);
        }
        try {
            BleManager.getInstance().stopNotify(device, SVC, CH_NOTIFY);
        } finally {
            synchronized (rxBuffer) { rxBuffer.reset(); }
            for (Pending p : cancelled) {
                if (p.cb != null) p.cb.onError("BLE 已关闭");
            }
        }
    }

    /** 轻量主线程 Handler，避免把 Android 依赖散落到各处。 */
    static final class MainHandler {
        private static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());
        static void postDelayed(Runnable r, long delay) { if (r != null) H.postDelayed(r, delay); }
        static void postRemove(Runnable r) { if (r != null) H.removeCallbacks(r); }
    }
}