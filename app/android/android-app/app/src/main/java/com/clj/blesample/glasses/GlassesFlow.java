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

    /** 本次测试的记录文件，以及经蓝牙收到的图片。 */
    private final TestLog log;
    private final List<File> bleImages = Collections.synchronizedList(new ArrayList<>());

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
        this.log = new TestLog(saveDir());
    }

    public File logFile() { return log.file(); }

    public List<File> bleImages() {
        synchronized (bleImages) { return new ArrayList<>(bleImages); }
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
        ble.setFrameTap(frame -> log.add("收到 " + GlassesReportText.describe(frame)
                + " seq=" + frame.seq + " 数据=" + hex(frame.payload)));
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

    /**
     * 测试：0x33 拍照 → FFF3 蓝牙回传小图，全程不开热点。
     * 依次尝试三种参数写法，收到完整 JPEG 即结束；每一步耗时写入测试记录。
     */
    public void testBleImage(final Listener l) {
        run(l, "蓝牙传小图", () -> {
            logDeviceInfo(l);
            if (autoSyncTime) doSyncTime(l);
            subscribeImage();
            String[] names = {"640x480，宽高各 2 字节", "640x480，宽高各 4 字节", "不带分辨率"};
            byte[][] frames = {
                    GlassesProtocol.aiPhoto(640, 480, 2),
                    GlassesProtocol.aiPhoto(640, 480, 4),
                    GlassesProtocol.aiPhoto()};
            StringBuilder failures = new StringBuilder();
            ble.setFastLink(true);
            try {
                for (int i = 0; i < frames.length; i++) {
                    state(l, "第 " + (i + 1) + " 种参数：" + names[i]);
                    ImageRx rx = new ImageRx(l);
                    ble.setImageListener(rx);
                    long t0 = SystemClock.elapsedRealtime();
                    try {
                        // 只发一次：重发可能让眼镜重复拍照
                        requireOk(waitFrame(frames[i], GlassesProtocol.CMD_AI_PHOTO, 10_000, 10_000), "0x33");
                        long answered = SystemClock.elapsedRealtime() - t0;
                        state(l, "0x33 已接受（" + answered + " ms），等待图片");
                        rx.await(20_000);
                        state(l, String.format(Locale.US,
                                "蓝牙传图成功：总耗时 %.1f 秒（应答 %.1f，首包 %.1f，传输 %.1f 秒，%.1f KB/s）",
                                (rx.endAt - t0) / 1000f, answered / 1000f, (rx.firstAt - t0) / 1000f,
                                (rx.endAt - rx.firstAt) / 1000f,
                                rx.bytes / 1.024f / Math.max(1, rx.endAt - rx.firstAt)));
                        return 1;
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        ensureActive();
                        state(l, "第 " + (i + 1) + " 种未成功：" + e.getMessage());
                        failures.append("\n").append(i + 1).append(". ").append(e.getMessage());
                        // 已经有图片数据说明通道可用，换参数没有意义
                        if (rx.firstAt > 0) break;
                    }
                }
            } finally {
                ble.setImageListener(null);
                ble.setFastLink(false);
            }
            throw new Exception("没有收到完整图片" + failures);
        });
    }

    /** 测试：记录 60 秒内按下眼镜键时手机收到的全部数据；若眼镜主动传图则一并保存。 */
    public void recordKeys(final Listener l) {
        run(l, "记录按键", () -> {
            try {
                subscribeImage();
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                ensureActive();
                state(l, e.getMessage() + "，只记录 FFF2");
            }
            String before = fileCounts();
            state(l, "按键前文件数：" + before);
            final int[] events = {0};
            ble.setFrameTap(frame -> {
                String text = GlassesReportText.describe(frame);
                log.add("收到 " + text + " seq=" + frame.seq + " 数据=" + hex(frame.payload));
                if (!frame.isResponse()) {
                    events[0]++;
                    state(l, "收到：" + text);
                }
            });
            ImageRx rx = new ImageRx(l);
            ble.setImageListener(rx);
            try {
                state(l, "开始记录 60 秒，现在按眼镜拍照键");
                for (int left = 60; left > 0; left -= 15) {
                    if (left < 60) state(l, "还剩 " + left + " 秒");
                    sleep(15_000);
                }
            } finally {
                ble.setImageListener(null);
                ble.setFrameTap(frame -> log.add("收到 " + GlassesReportText.describe(frame)
                        + " seq=" + frame.seq + " 数据=" + hex(frame.payload)));
            }
            String after = fileCounts();
            state(l, "按键后文件数：" + after);
            state(l, "记录结束：主动上报 " + events[0] + " 条，蓝牙图片数据 " + rx.totalPackets + " 包");
            return events[0];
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

    /** 接收一张或多张 FFF3 图片。回调在主线程，等待在工作线程。 */
    private final class ImageRx implements GlassesBleClient.ImagePacketListener {
        private static final long IDLE_MS = 6_000;
        private static final long MAX_MS = 90_000;

        private final BleImageReceiver receiver = new BleImageReceiver();
        private final Listener l;
        private int failedRounds;
        private String fatal;
        private File saved;
        private long lastAt;
        volatile long firstAt;
        volatile long endAt;
        volatile int bytes;
        volatile int totalPackets;

        ImageRx(Listener l) { this.l = l; }

        @Override public synchronized void onPacket(byte[] p) {
            long now = SystemClock.elapsedRealtime();
            if (totalPackets++ < 3) log.add("FFF3 第 " + totalPackets + " 包，共 " + p.length + " 字节：" + head(p));
            BleImageReceiver.Step step = receiver.accept(p);
            if (step == BleImageReceiver.Step.IGNORED) {
                log.add("FFF3 无法识别的包：" + head(p));
                return;
            }
            if (firstAt == 0) firstAt = now;
            lastAt = now;
            if (step == BleImageReceiver.Step.MORE) return;

            log.add("FFF3 收到最后一包：" + head(p));
            state(l, "传输统计：" + receiver.report());
            if (receiver.isGood()) {
                ack(BleImageReceiver.ACK_OK);
                saveImage();
            } else if (++failedRounds < 2) {
                ack(BleImageReceiver.ACK_FAIL);
                state(l, "图片不完整，已请眼镜重发");
                saveRaw();
            } else {
                ack(BleImageReceiver.ACK_ABORT);
                saveRaw();
                fatal = "连续两次图片不完整";
            }
            receiver.reset();
            notifyAll();
        }

        private void saveImage() {
            bytes = receiver.size();
            endAt = lastAt;
            try {
                File f = save(receiver.jpeg(), ".jpg");
                saved = f;
                bleImages.add(f);
                log.add("已保存 " + f.getName());
                if (l != null) main.post(() -> { if (!closed.get()) l.onFile(f); });
            } catch (java.io.IOException e) {
                fatal = "图片保存失败：" + e.getMessage();
            }
        }

        synchronized void await(long firstTimeoutMs) throws Exception {
            long start = SystemClock.elapsedRealtime();
            while (saved == null && fatal == null) {
                ensureActive();
                long now = SystemClock.elapsedRealtime();
                if (firstAt == 0 && now - start > firstTimeoutMs) {
                    throw new Exception("0x33 已接受，但 " + firstTimeoutMs / 1000 + " 秒内 FFF3 没有数据");
                }
                if (firstAt > 0 && (now - lastAt > IDLE_MS || now - start > MAX_MS)) {
                    state(l, "传输统计：" + receiver.report());
                    if (receiver.isGood()) {
                        state(l, "没有收到结束包，但图片完整");
                        saveImage();
                        continue;
                    }
                    ack(BleImageReceiver.ACK_ABORT);
                    saveRaw();
                    throw new Exception("传输中断，超过 " + IDLE_MS / 1000 + " 秒没有新数据");
                }
                wait(200);
            }
            if (saved == null) throw new Exception(fatal);
        }

        private void ack(int result) {
            log.add("FFF3 应答 " + result);
            main.post(() -> ble.sendImageAck(result, msg -> state(l, msg)));
        }

        private void saveRaw() {
            byte[] raw = receiver.raw();
            if (raw.length == 0) return;
            try {
                File f = save(raw, ".bin");
                bleImages.add(f);
                log.add("原始数据已保存 " + f.getName());
            } catch (java.io.IOException e) {
                log.add("原始数据保存失败：" + e.getMessage());
            }
        }

        private String head(byte[] p) {
            return hex(p.length <= 24 ? p : java.util.Arrays.copyOf(p, 24)) + (p.length > 24 ? " ..." : "");
        }
    }

    private File save(byte[] data, String ext) throws java.io.IOException {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new java.util.Date());
        File f = new File(saveDir(), "ble-" + ts + ext);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(data);
        }
        return f;
    }

    private void subscribeImage() throws Exception {
        ensureActive();
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] err = new String[1];
        main.post(() -> ble.subscribeImage(latch::countDown, msg -> {
            err[0] = msg;
            latch.countDown();
        }));
        if (!latch.await(8, TimeUnit.SECONDS)) throw new Exception("FFF3 订阅超时");
        ensureActive();
        if (err[0] != null) throw new Exception(err[0]);
        log.add("FFF3 已订阅，MTU=" + ble.getMtu());
    }

    /** 逐项查询：某一项固件不支持时，不影响其他项。 */
    private byte[] queryInfo(int type) throws InterruptedException {
        try {
            GlassesProtocol.Frame f = waitFrame(GlassesProtocol.query(type),
                    GlassesProtocol.CMD_GET_INFO, 3000, 3000);
            GlassesProtocol.Tlv t = GlassesProtocol.findTlv(f.payload, type);
            return t == null ? null : t.value;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            ensureActive();
            log.add(String.format(Locale.US, "查询 0x%02X 失败：%s", type, e.getMessage()));
            return null;
        }
    }

    private void logDeviceInfo(Listener l) throws InterruptedException {
        byte[] battery = queryInfo(GlassesProtocol.INFO_BATTERY);
        if (battery != null && battery.length > 0) {
            int pct = battery[0] & 0x7F;
            state(l, "眼镜电量 " + pct + "%" + (pct < 20 ? "，电量过低，请充电后再测" : ""));
        }
        byte[] ai = queryInfo(GlassesProtocol.INFO_AI_SUPPORT);
        GlassesProtocol.Tlv flag = GlassesProtocol.findTlv(ai, 0x01);
        state(l, "固件支持 AI 识图：" + (flag == null ? "未返回" : flag.intLE() == 1 ? "是" : "否"));
        byte[] version = queryInfo(GlassesProtocol.INFO_VERSION);
        GlassesProtocol.Tlv bt = GlassesProtocol.findTlv(version, 0x03);
        GlassesProtocol.Tlv wifi = GlassesProtocol.findTlv(version, 0x04);
        state(l, "固件版本：蓝牙 " + (bt == null ? "未返回" : bt.str())
                + "，Wi-Fi 芯片 " + (wifi == null ? "未返回" : wifi.str()));
    }

    private String fileCounts() throws InterruptedException {
        byte[] v = queryInfo(GlassesProtocol.INFO_FILE_COUNT);
        return v == null ? "未返回" : GlassesReportText.counts(v);
    }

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
        return waitFrame(frame, cmd, timeoutMs, GlassesBleClient.totalTimeoutMs(timeoutMs));
    }

    /** @param totalMs 总时限；等于 timeoutMs 时只发一次、不重发 */
    private GlassesProtocol.Frame waitFrame(byte[] frame, int cmd, int timeoutMs, long totalMs) throws Exception {
        ensureActive();
        final CountDownLatch latch = new CountDownLatch(1);
        final GlassesProtocol.Frame[] out = new GlassesProtocol.Frame[1];
        final String[] err = new String[1];
        final AtomicBoolean active = new AtomicBoolean(true);
        final int seq = frame[2] & 0xFF;
        final long deadline = SystemClock.elapsedRealtime() + totalMs;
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
        if (msg != null) {
            Log.e(TAG, msg);
            log.add("失败 " + msg);
        }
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
        log.add(safe);
        if (l != null) main.post(() -> { if (!closed.get()) l.onState(safe); });
    }

    private void error(Listener l, String msg, Throwable t) {
        if (closed.get()) return;
        String safe = redact(msg);
        Log.e(TAG, safe);
        log.add("失败 " + safe);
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