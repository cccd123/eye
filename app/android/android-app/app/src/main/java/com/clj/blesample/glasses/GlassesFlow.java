package com.clj.blesample.glasses;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.clj.fastble.data.BleDevice;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 拍照/录音/录像 → 取回文件 的完整编排。
 *
 * 正确顺序（这是旧例程最大的问题：它根本没发 0x36，且 0x39 一响应就去连 WiFi）：
 *
 *   0x2F 同步时间
 *   → 0x30/0x31/0x32 拍摄
 *   → 等 1s 落盘
 *   → 0x39 切 AP 模式
 *   → 0x37 设置 SSID / 密码（立即生效）
 *   → 0x36 打开 WiFi
 *   → 等 0x11 上报 TLV 0x10=1（热点就绪）—— 没等到就用 0x10 TLV 0x13 兜底探查
 *   → 手机连热点（等 DHCP 拿到 IPv4）
 *   → GET /files/ 列表
 *   → 逐个下载 → 0x34 删除
 *   → 0x36 关 WiFi
 */
public class GlassesFlow {

    private static final String TAG = "GlassesFlow";

    /** AP 账号：0x37 会立刻改成这套，手机必须用同一套去连。 */
    public static final String DEFAULT_SSID = "AIAP";
    public static final String DEFAULT_PWD  = "12345678";

    public enum Media { PHOTO, VIDEO, AUDIO }

    public interface Listener {
        void onState(String msg);
        default void onReady() {}
        default void onFile(File file) {}
        default void onFinished(int count) {}
        default void onError(String msg, Throwable t) {}
    }

    private final Context ctx;
    private final GlassesBleClient ble;
    private final GlassesApDownloader http;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private final String ssid;
    private final String pwd;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean apSession;

    private volatile CountDownLatch hotspotLatch;

    /** 下载成功后删设备上的文件（需求 4）；调试阶段可关掉，避免误删。 */
    public boolean deleteAfterDownload = false;
    /** 拍摄前自动同步时间（需求 3）。 */
    public boolean autoSyncTime = true;
    /** 一次最多取回多少个文件，0 = 不限。 */
    public int maxFiles = 0;

    public GlassesFlow(Context context, BleDevice device) {
        this(context, device, DEFAULT_SSID, DEFAULT_PWD);
    }

    public GlassesFlow(Context context, BleDevice device, String ssid, String pwd) {
        this.ctx = context.getApplicationContext();
        this.ble = new GlassesBleClient(device);
        this.http = new GlassesApDownloader(this.ctx);
        this.ssid = ssid;
        this.pwd = pwd;
    }

    /** 连接后必须先等 MTU 协商完成，再发任何指令。 */
    public void open(Listener l) {
        if (closed.get()) return;
        ble.setNotifyListener(frame -> {
            if (closed.get() || frame.cmd != GlassesProtocol.CMD_REPORT) return;
            Log.i(TAG, "上报 0x11 payload=" + hex(frame.payload));
            GlassesProtocol.Tlv t = GlassesProtocol.findTlv(frame.payload, GlassesProtocol.REPORT_HOTSPOT_READY);
            if (t != null && t.intLE() == 1) {
                Log.i(TAG, "收到热点就绪上报");
                CountDownLatch latch = hotspotLatch;
                if (latch != null) latch.countDown();
            }
        });
        ble.open(() -> main.post(() -> {
            if (closed.get() || !ble.isReady()) return;
            state(l, "蓝牙就绪（MTU " + ble.getMtu() + "）");
            if (l != null) l.onReady();
        }), msg -> error(l, msg, null));
    }

    public int mtu() { return ble.getMtu(); }

    // ───────────────────────── 对外动作 ─────────────────────────

    public void syncTime(Listener l) {
        run(l, "同步时间", () -> {
            doSyncTime(l);
            return 1;
        });
    }

    /** 只拍不取：拿到响应就结束，适合用 ADB 先验证文件是否生成。 */
    public void capture(Media media, int durationSec, Listener l) {
        run(l, "拍摄", () -> {
            if (autoSyncTime) doSyncTime(l);
            doCapture(media, durationSec, l);
            return 1;
        });
    }

    /** 拍完立刻走 AP + HTTP 取回，并按要求删除设备文件。 */
    public void captureAndFetch(final Media media, final int durationSec, final Listener l) {
        run(l, "拍摄并取回", () -> {
            if (autoSyncTime) doSyncTime(l);

            doCapture(media, durationSec, l);
            sleep(1200);   // 等文件写盘；写完才会出现在目录里

            startAp(l);
            return fetchSelected(media, l);
        });
    }

    /** 已经拍好的文件，单独触发取回（例如先 ADB 确认文件存在，再验证 HTTP 链路）。 */
    public void fetchExisting(final Media media, final Listener l) {
        run(l, "取回已有文件", () -> {
            startAp(l);
            return fetchSelected(media, l);
        });
    }

    /** 只探测列表，不下载：最先用它验证"HTTP 到底通不通"。 */
    public void probeList(final Listener l) {
        run(l, "探测列表", () -> {
            startAp(l);
            List<String> files = fetchList(l);
            StringBuilder sb = new StringBuilder("列表 " + files.size() + " 项：");
            for (int i = 0; i < Math.min(files.size(), 5); i++) {
                String p = files.get(i);
                sb.append("\n").append(p.equals(GlassesApDownloader.LIST_PATH)
                        ? p + "（设备直接返回最新一张照片的原始字节）" : p);
            }
            state(l, sb.toString());
            return files.size();
        });
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            ble.close();
        } catch (Exception e) {
            Log.w(TAG, "关闭 BLE 失败: " + redact(e.getMessage()));
        } finally {
            worker.shutdownNow();
            http.close();
            CountDownLatch latch = hotspotLatch;
            if (latch != null) latch.countDown();
            releaseNetwork();
            busy.set(false);
        }
    }

    // ───────────────────────── 内部步骤 ─────────────────────────

    private volatile Network currentNet;
    private volatile String currentHost;

    private void doSyncTime(Listener l) throws Exception {
        state(l, "同步系统时间");
        GlassesProtocol.Frame f = waitFrame(GlassesProtocol.setTime(),
                GlassesProtocol.CMD_SET_TIME, 3000);
        requireOk(f, "时间同步");
    }

    private void doCapture(Media media, int durationSec, Listener l) throws Exception {
        switch (media) {
            case PHOTO: {
                state(l, "拍照");
                GlassesProtocol.Frame f = waitFrame(GlassesProtocol.takePhoto(),
                        GlassesProtocol.CMD_PHOTO, 5000);
                requireOk(f, "拍照");
                break;
            }
            case VIDEO: {
                int sec = durationSec > 0 ? durationSec : 3;
                state(l, "开始录像 " + sec + "s");
                requireOk(waitFrame(GlassesProtocol.recordVideo(true, sec, 0, 0),
                        GlassesProtocol.CMD_VIDEO, 5000), "开始录像");
                sleep(sec * 1000L + 500);
                state(l, "停止录像");
                requireOk(waitFrame(GlassesProtocol.recordVideo(false, 0, 0, 0),
                        GlassesProtocol.CMD_VIDEO, 5000), "停止录像");
                sleep(1200);          // 等 mp4 收尾写盘
                break;
            }
            case AUDIO: {
                int sec = durationSec > 0 ? durationSec : 3;
                state(l, "开始录音 " + sec + "s");
                requireOk(waitFrame(GlassesProtocol.recordAudio(true, sec),
                        GlassesProtocol.CMD_AUDIO, 5000), "开始录音");
                sleep(sec * 1000L + 500);
                state(l, "停止录音");
                requireOk(waitFrame(GlassesProtocol.recordAudio(false, 0),
                        GlassesProtocol.CMD_AUDIO, 5000), "停止录音");
                sleep(800);
                break;
            }
        }
    }
    /**
     * 按厂家例程顺序：0x36 开WiFi → 0x37 设账号 → 0x39 切AP → 等 0x11 热点就绪。
     *
     * 关键点（设备 2026-08-07 日志）：设备是收到 AP 账号信息（RECVD_AP_INFO）之后才 start_ap，
     * 所以 0x37 必须在 0x39 之前。原实现把 0x39 放在最前，等于让设备在没账号时去起热点。
     * 0x36 允许失败：部分固件不需要它，失败只记日志、不阻断后续步骤。
     */
    private void startAp(Listener l) throws Exception {
        ensureActive();
        apSession = true;
        http.clearCache();

        state(l, "打开 WiFi");
        try {
            requireOk(waitFrame(GlassesProtocol.wifiSwitch(true),
                    GlassesProtocol.CMD_WIFI_SWITCH, 2500), "打开WiFi");
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            ensureActive();
            Log.w(TAG, "0x36 无响应，继续尝试起热点: " + redact(e.getMessage()));
            state(l, "设备未响应开 WiFi，继续尝试起热点");
        }

        state(l, "设置热点账号");
        requireOk(waitFrame(GlassesProtocol.setApAccount(ssid, pwd),
                GlassesProtocol.CMD_SET_AP, 4000), "设置AP账号");

        hotspotLatch = new CountDownLatch(1);
        state(l, "切换 AP 模式");
        requireOk(waitFrame(GlassesProtocol.wifiMode(GlassesProtocol.WIFI_MODE_AP),
                GlassesProtocol.CMD_WIFI_MODE, 4000), "切换AP模式");

        // 优先等设备主动上报；等不到就查询 0x10 TLV(0x13) 兜底（有些固件不发 0x11）
        state(l, "等待设备热点就绪");
        boolean ready = hotspotLatch.await(15, TimeUnit.SECONDS);
        ensureActive();
        if (!ready) {
            Log.w(TAG, "15s 内没收到热点就绪上报，改查 WiFi 开关状态");
            for (int i = 0; i < 5 && !ready; i++) {
                try {
                    GlassesProtocol.Frame q = waitFrame(
                            GlassesProtocol.query(GlassesProtocol.INFO_WIFI_SWITCH),
                            GlassesProtocol.CMD_GET_INFO, 3000);
                    GlassesProtocol.Tlv t = GlassesProtocol.findTlv(q.payload,
                            GlassesProtocol.INFO_WIFI_SWITCH);
                    if (t != null && t.intLE() == 1) ready = true;
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    ensureActive();
                    Log.w(TAG, "查询 WiFi 状态失败: " + redact(e.getMessage()));
                }
                if (!ready) sleep(1200);
            }
        }
        if (!ready) throw new Exception("设备热点没有起来（0x36/0x37/0x39 有响应，但 WiFi 未就绪）");

        state(l, "连接设备热点");
        ensureActive();
        try {
            currentNet = http.joinAp(ssid, pwd, 25000, msg -> state(l, msg));
            ensureActive();
            currentHost = http.resolveHost(currentNet);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new Exception("连接设备热点失败: " + redact(e.getMessage()));
        } finally {
            if (closed.get() || Thread.currentThread().isInterrupted()) releaseNetwork();
        }
        ensureActive();
        state(l, "已连接，设备地址 " + currentHost);
    }

    private List<String> fetchList(Listener l) throws Exception {
        ensureActive();
        List<String> files = http.listFiles(currentNet, currentHost, msg -> state(l, msg));
        ensureActive();
        return files;
    }

    private int fetchSelected(Media media, Listener l) throws Exception {
        List<String> files = fetchList(l);
        List<String> targets = filter(files, media);
        if (targets.isEmpty()) {
            state(l, "没有匹配的 " + media + " 文件（列表共 " + files.size() + " 项）");
            return 0;
        }
        int limit = maxFiles;
        if (limit > 0 && targets.size() > limit) {
            targets = targets.subList(targets.size() - limit, targets.size());
        }
        state(l, "共 " + targets.size() + " 个文件，开始下载");
        File dir = saveDir();
        int ok = 0;
        for (int i = 0; i < targets.size(); i++) {
            ensureActive();
            String path = targets.get(i);
            String name = path.substring(path.lastIndexOf('/') + 1); if (name.isEmpty()) name = "latest";
            try {
                File f = http.download(currentNet, currentHost, path, dir, i + 1, targets.size(),
                        (n, idx, total, pct) -> state(l, "下载 " + n + " " + pct + "%"));
                ensureActive();
                ok++;
                if (l != null) main.post(() -> { if (!closed.get()) l.onFile(f); });
                if (deleteAfterDownload) {
                    if ("latest".equals(name)) {
                        // /files/ 直接返回图片字节，设备侧没有暴露文件名，无法定位删除
                        state(l, "设备未提供该文件名，跳过删除（文件已在手机上）");
                    } else {
                        deleteOnDevice(name, l);
                    }
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                ensureActive();
                throw new Exception("下载失败 " + name + ": " + e.getMessage(), e);
            }
        }
        return ok;
    }

    private void stopAp(Listener l) throws Exception {
        boolean interrupted = Thread.interrupted();
        try {
            if (closed.get()) {
                Log.w(TAG, "流程已关闭，无法确认设备 WiFi 已关闭");
                return;
            }
            state(l, "关闭设备 WiFi");
            requireOk(waitFrame(GlassesProtocol.wifiSwitch(false),
                    GlassesProtocol.CMD_WIFI_SWITCH, 3000), "关闭WiFi");
            state(l, "设备 WiFi 已关闭");
        } catch (Exception e) {
            Log.e(TAG, "关闭设备 WiFi 失败: " + redact(e.getMessage()));
            throw e;
        } finally {
            apSession = false;
            hotspotLatch = null;
            try { releaseNetwork(); } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void releaseNetwork() {
        try { http.release(); } finally {
            currentNet = null;
            currentHost = null;
        }
    }

    /** 0x34 删除；设备对标识的取值不明确，先用文件名，失败再试完整路径。 */
    private void deleteOnDevice(String name, Listener l) throws Exception {
        ensureActive();
        try {
            GlassesProtocol.Frame f = waitFrame(GlassesProtocol.deleteFile(name),
                    GlassesProtocol.CMD_DELETE_FILE, 3000);
            GlassesProtocol.Tlv t = GlassesProtocol.findTlv(f.payload, 0x01);
            if (t != null && t.intLE() == 0) {
                state(l, "已删除设备文件 " + name);
                return;
            }
            Log.w(TAG, "按文件名删除失败，改试 /files/" + name);
            f = waitFrame(GlassesProtocol.deleteFile(GlassesApDownloader.LIST_PATH + name),
                    GlassesProtocol.CMD_DELETE_FILE, 3000);
            t = GlassesProtocol.findTlv(f.payload, 0x01);
            state(l, (t != null && t.intLE() == 0)
                    ? "已删除设备文件 " + name
                    : "删除失败（不影响已下载文件）：" + name);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            ensureActive();
            state(l, "删除失败（不影响已下载文件）：" + name);
        }
    }

    private List<String> filter(List<String> all, Media media) {
        List<String> out = new ArrayList<>();
        for (String p : all) {
            String n = p.toLowerCase(Locale.ROOT);
            boolean hit;
            switch (media) {
                case PHOTO: hit = n.matches(".*\\.(jpg|jpeg|png)$") || n.equals("/files/"); break;
                // 录像在设备上是目录 video-<时间戳>，media.config 里只写这个名字、不带扩展名
                case VIDEO: hit = n.matches(".*\\.(mp4|avi|mov|ts)$") || n.matches(".*/video-[0-9]+$"); break;
                default:    hit = n.matches(".*\\.(wav|mp3|opus|pcm|m4a)$"); break;
            }
            if (hit) out.add(p);
        }
        Collections.sort(out);   // 文件名是时间戳，升序 = 从旧到新
        return out;
    }

    private File saveDir() {
        File dir = new File(ctx.getExternalFilesDir(null), "AIGlasses");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    // ───────────────────────── 基础设施 ─────────────────────────

    private GlassesProtocol.Frame waitFrame(byte[] frame, int cmd, int timeoutMs) throws Exception {
        ensureActive();
        final CountDownLatch latch = new CountDownLatch(1);
        final GlassesProtocol.Frame[] out = new GlassesProtocol.Frame[1];
        final String[] err = new String[1];
        final AtomicBoolean active = new AtomicBoolean(true);
        final int seq = frame[2] & 0xFF;
        final long deadline = SystemClock.elapsedRealtime() + GlassesBleClient.totalTimeoutMs(timeoutMs);
        Runnable send = () -> {
            synchronized (active) {
                if (!active.get() || closed.get() || SystemClock.elapsedRealtime() >= deadline) return;
                ble.request(frame, cmd, timeoutMs, deadline - SystemClock.elapsedRealtime(),
                        new GlassesBleClient.ResponseCallback() {
                    @Override public void onResponse(GlassesProtocol.Frame f) {
                        out[0] = f;
                        latch.countDown();
                    }
                    @Override public void onTimeout() {
                        err[0] = "命令 0x" + Integer.toHexString(cmd) + " 超时（设备未响应）";
                        latch.countDown();
                    }
                    @Override public void onError(String msg) {
                        err[0] = msg;
                        latch.countDown();
                    }
                });
            }
        };
        try {
            main.post(send);
            long remaining = Math.max(0L, deadline - SystemClock.elapsedRealtime());
            if (!latch.await(remaining, TimeUnit.MILLISECONDS)) {
                throw new Exception("命令 0x" + Integer.toHexString(cmd) + " 超过总等待时限");
            }
            ensureActive();
            if (out[0] == null) throw new Exception(err[0] == null ? "命令失败" : err[0]);
            return out[0];
        } finally {
            synchronized (active) {
                active.set(false);
                main.removeCallbacks(send);
                ble.cancelRequest(cmd, seq);
            }
        }
    }

    private void requireOk(GlassesProtocol.Frame f, String what) throws Exception {
        if (f == null) throw new Exception(what + "：无响应");
        if (!f.success()) {
            throw new Exception(what + "失败，设备返回 0x"
                    + String.format(Locale.US, "%02X", f.statusCode()));
        }
    }

    private interface Job {
        int run() throws Exception;
    }

    private void run(final Listener l, final String what, final Job job) {
        if (closed.get()) return;
        if (!busy.compareAndSet(false, true)) {
            state(l, "上一个流程还没结束");
            return;
        }
        try {
            worker.execute(() -> {
                int count = 0;
                Throwable failure = null;
                try {
                    ensureActive();
                    count = job.run();
                } catch (Throwable t) {
                    failure = t;
                } finally {
                    if (apSession) {
                        try {
                            stopAp(l);
                        } catch (Throwable t) {
                            if (failure == null) failure = t;
                        }
                    }
                    busy.set(false);
                    finished(l, what, count, failure);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            busy.set(false);
            finished(l, what, 0, e);
        }
    }

    private void finished(Listener l, String what, int count, Throwable failure) {
        if (closed.get()) return;
        String msg = failure == null ? null : redact(what + "：" + failure.getMessage());
        if (msg != null) Log.e(TAG, msg);
        if (l != null) main.post(() -> {
            if (closed.get()) return;
            if (failure != null) l.onError(msg, failure);
            else l.onFinished(count);
        });
    }

    private void state(Listener l, String msg) {
        if (closed.get()) return;
        String safe = redact(msg);
        Log.i(TAG, safe);
        if (l != null) main.post(() -> { if (!closed.get()) l.onState(safe); });
    }

    private void error(Listener l, String msg, Throwable t) {
        if (closed.get()) return;
        String safe = redact(msg);
        Log.e(TAG, safe);
        if (l != null) main.post(() -> { if (!closed.get()) l.onError(safe, t); });
    }

    private static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder(b.length * 3);
        for (byte v : b) sb.append(String.format(Locale.US, "%02X ", v));
        return sb.toString().trim();
    }

    private String redact(String msg) {
        if (msg == null) return "未知错误";
        if (ssid != null && !ssid.isEmpty()) msg = msg.replace(ssid, "[隐藏]");
        if (pwd != null && !pwd.isEmpty()) msg = msg.replace(pwd, "[隐藏]");
        return msg;
    }

    private void ensureActive() throws InterruptedException {
        if (closed.get() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("流程已关闭或取消");
        }
    }

    private void sleep(long ms) throws InterruptedException {
        ensureActive();
        Thread.sleep(ms);
        ensureActive();
    }

    /** 供 UI 显示的简要状态。 */
    public boolean isBusy() { return busy.get(); }
}