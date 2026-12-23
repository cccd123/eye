package com.museumglasses.guide.glasses;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 设备热点 + HTTP 文件通道（产品版）。
 *
 * 复用自调试 App 已真机验证的实现：WifiNetworkSpecifier 入网（不设频段、去掉 INTERNET 能力）、
 * 等 DHCP 分到 IPv4、JPEG 以 FF D9 定界、先写 .part 再改名。
 *
 * 相对调试版的改动（依据 2026-12-18 全量 logcat）：
 *   1. 不再调用 bindProcessToNetwork：每个设备请求都用 network.openConnection() 走热点，
 *      后端请求继续走系统默认网络；
 *   2. 地址/端口/路径来自设备 SDP（见 SdpInfo），不再硬编码 192.168.31.1:80；
 *      只允许访问 SDP 给出的私网地址，且只用 http；
 *   3. 删除信任全部证书的 HTTPS 代码、/media/ 候选、/files/filelist（实测 404）；
 *   4. 不再使用 GET /files/：实测它返回的不是本次照片（607,747 B vs 745,934 B）。
 */
public class GlassesApDownloader {

    private static final String TAG = "GlassesAp";

    /** 单张图上限。实测照片约 0.6~0.75 MB。 */
    private static final int MAX_IMAGE = 16 * 1024 * 1024;
    /** 文本列表上限。实测 media.config 1476 B。 */
    private static final int MAX_TEXT = 256 * 1024;
    /** FF D9 定界下限：跳过 EXIF 缩略图里的结束符。 */
    private static final int JPEG_END_MIN = 512 * 1024;

    public interface State {
        void onState(String msg);
    }

    private final Context ctx;
    private final ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean closed;

    public GlassesApDownloader(Context context) {
        this.ctx = context.getApplicationContext();
        this.cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    // ───────────────────────── 连接热点 ─────────────────────────

    /**
     * 连接设备热点并等到 IPv4。实测从发起到拿到 IPv4 约 6.2 s（扫描约 2.8 s、DHCP 约 3.1 s），
     * 系统确认弹窗连上后自动关闭，不需要用户点击。
     * @param timeoutMs 建议 25000：WifiNetworkSpecifier 会在超时内持续扫描，热点稍晚起来也能连上
     */
    @SuppressLint("MissingPermission")
    public Network joinAp(String ssid, String pwd, int timeoutMs, State state) throws Exception {
        if (closed) throw new IOException("下载会话已关闭");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new IllegalStateException("需要 Android 10 或更高版本");
        }
        CountDownLatch latch = new CountDownLatch(1);
        final Network[] holder = new Network[1];
        final String[] err = new String[1];

        WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        if (pwd != null && pwd.length() >= 8) {
            sb.setWpa2Passphrase(pwd);
        }
        // 不调用 setBand：Android 12 的 WifiNetworkFactory 会直接拒绝（调试阶段已踩坑）

        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(sb.build())
                .build();

        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (closed) err[0] = "下载会话已关闭";
                else holder[0] = network;
                latch.countDown();
            }
            @Override public void onUnavailable() {
                err[0] = "无法连接眼镜热点（热点未启动或密码不符）";
                latch.countDown();
            }
            @Override public void onLost(Network network) {
                Log.w(TAG, "眼镜热点断开");
            }
        };

        if (state != null) state.onState("正在连接眼镜热点");
        synchronized (this) {
            if (closed) throw new IOException("下载会话已关闭");
            networkCallback = callback;
            cm.requestNetwork(request, callback, timeoutMs);
        }

        if (!latch.await(timeoutMs + 2000L, TimeUnit.MILLISECONDS)) {
            release();
            throw new IOException("连接眼镜热点超时");
        }
        if (holder[0] == null) {
            release();
            throw new IOException(err[0] == null ? "连接眼镜热点失败" : err[0]);
        }
        try {
            waitForIpv4(holder[0], 8000);
            return holder[0];
        } catch (Exception e) {
            release();
            throw e;
        }
    }

    private void waitForIpv4(Network net, int timeoutMs) throws InterruptedException, IOException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (closed) throw new IOException("下载会话已关闭");
            LinkProperties lp = cm.getLinkProperties(net);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof java.net.Inet4Address) {
                        Log.i(TAG, "已获取 IPv4: " + la.getAddress().getHostAddress());
                        return;
                    }
                }
            }
            Thread.sleep(200);
        }
        throw new IOException("已连上眼镜热点，但没有分到 IP 地址");
    }

    /**
     * 兜底地址：SDP 没到时，用 DHCP 服务器地址（即眼镜本身），端口 80、路径 /files/。
     * 不再回退到任何写死的 IP。
     */
    public SdpInfo fallbackFromDhcp(Network net) {
        if (net == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        LinkProperties lp = cm.getLinkProperties(net);
        if (lp == null || lp.getDhcpServerAddress() == null) return null;
        byte[] a = lp.getDhcpServerAddress().getAddress();
        if (a == null || a.length != 4 || !SdpInfo.isPrivateIpv4(a[0] & 0xFF, a[1] & 0xFF)) return null;
        String host = (a[0] & 0xFF) + "." + (a[1] & 0xFF) + "." + (a[2] & 0xFF) + "." + (a[3] & 0xFF);
        Log.w(TAG, "未收到 SDP，改用 DHCP 服务器地址 " + host);
        return new SdpInfo(host, 80, "/files/");
    }

    // ───────────────────────── HTTP ─────────────────────────

    private HttpURLConnection open(Network net, SdpInfo sdp, String name, int connectTimeout, int readTimeout)
            throws IOException {
        if (net == null || sdp == null) throw new IOException("尚未连接眼镜热点");
        URL url = new URL(sdp.url(name));
        if (!"http".equals(url.getProtocol()) || !sdp.host.equals(url.getHost())) {
            throw new IOException("拒绝访问非眼镜地址: " + url);
        }
        Log.d(TAG, "[HTTP] GET " + url);
        HttpURLConnection c = (HttpURLConnection) net.openConnection(url);
        c.setConnectTimeout(connectTimeout);
        c.setReadTimeout(readTimeout);
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("User-Agent", "MuseumGuide/1.0");
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        return c;
    }

    /** 读文本文件（media.config）。设备 httpd 单线程：必须读完再发下一个请求。 */
    public String fetchText(Network net, SdpInfo sdp, String name) throws IOException {
        HttpURLConnection c = open(net, sdp, name, 4000, 6000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException(name + " 返回 HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                while (true) {
                    int n;
                    try {
                        n = in.read(buf);
                    } catch (SocketTimeoutException te) {
                        break;   // 设备有时发完不关连接，以读超时收尾
                    }
                    if (n < 0) break;
                    if (out.size() + n > MAX_TEXT) throw new IOException(name + " 过大");
                    out.write(buf, 0, n);
                }
                String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
                Log.i(TAG, name + " " + out.size() + "B");
                return body;
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * 按文件名下载一张照片到 dir/name。
     * Content-Length 不可信（实测报 10,754,013,975），以 FF D9 / EOF / 读超时收尾，
     * 收完后校验 JPEG 首尾；先写 .part 再改名。
     */
    public File downloadPhoto(Network net, SdpInfo sdp, String name, File dir) throws IOException {
        HttpURLConnection c = open(net, sdp, name, 4000, 8000);
        File tmp = File.createTempFile("download-", ".part", dir);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("下载 " + name + " 返回 HTTP " + code);
            byte[] data;
            try (InputStream in = c.getInputStream()) {
                data = readJpeg(in);
            }
            if (!isCompleteJpeg(data)) {
                throw new IOException("照片不完整（" + data.length + " 字节）");
            }
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
                fos.getFD().sync();
            }
            File out = new File(dir, name);
            if (out.exists() && !out.delete()) throw new IOException("无法覆盖 " + out);
            if (!tmp.renameTo(out)) throw new IOException("保存失败: " + out);
            Log.i(TAG, "已保存 " + name + " (" + data.length + "B)");
            return out;
        } finally {
            c.disconnect();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static byte[] readJpeg(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
        byte[] buf = new byte[32 * 1024];
        int last = -1;
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException te) {
                Log.w(TAG, "读超时，按已收 " + out.size() + "B 处理");
                break;
            }
            if (n < 0) break;
            for (int i = 0; i < n; i++) {
                int cur = buf[i] & 0xFF;
                if (last == 0xFF && cur == 0xD9 && out.size() + i + 1 > JPEG_END_MIN) {
                    out.write(buf, 0, i + 1);
                    return out.toByteArray();
                }
                last = cur;
            }
            if (out.size() + n > MAX_IMAGE) throw new IOException("照片超过上限");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static boolean isCompleteJpeg(byte[] b) {
        if (b == null || b.length < 1024) return false;
        int n = b.length;
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8
                && (b[n - 2] & 0xFF) == 0xFF && (b[n - 1] & 0xFF) == 0xD9;
    }

    // ───────────────────────── 收尾 ─────────────────────────

    /** 注销热点请求，系统随即断开眼镜热点，默认网络回到原 Wi-Fi 或移动数据。 */
    public synchronized void release() {
        if (networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignore) {}
            networkCallback = null;
        }
    }

    public synchronized void close() {
        closed = true;
        release();
    }
}
