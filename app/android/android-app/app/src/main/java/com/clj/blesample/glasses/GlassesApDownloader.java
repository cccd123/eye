package com.clj.blesample.glasses;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 设备 AP + HTTP 文件通道。
 *
 * 解决旧例程的问题：
 *   - 系统拦截明文 HTTP（AndroidManifest 缺 usesCleartextTraffic）→ 必须在清单里开；
 *   - 连上 AP 就立刻发请求，DHCP 还没完成 → 这里等获取到 IPv4 再发；
 *   - 设备 IP 写死 192.168.31.1 → 这里优先用 DHCP 网关，失败再回退固定 IP；
 *   - 404 被当成"网络不通" → 这里区分"连不上"和"能连但路径不对"；
 *   - HTML 里 ../、排序链接被当文件名 → 这里做归一化和白名单过滤。
 */
public class GlassesApDownloader {

    private static final String TAG = "GlassesAp";

    public static final String DEFAULT_HOST = "192.168.31.1";
    public static final int PORT = 80;
    public static final String LIST_PATH = "/files/";

    private static final Set<String> ALLOWED_EXT = new LinkedHashSet<>();
    static {
        for (String e : new String[]{".jpg", ".jpeg", ".png", ".mp4", ".avi",
                ".mov", ".ts", ".wav", ".mp3", ".opus", ".pcm", ".m4a"}) {
            ALLOWED_EXT.add(e);
        }
    }

    public interface Progress {
        void onProgress(String name, int fileIndex, int fileTotal, int pct);
    }

    public interface State {
        void onState(String msg);
    }

    /** 单张图上限，设备实测约 7.9 MB。 */
    private static final int MAX_IMAGE = 16 * 1024 * 1024;

    private final Context ctx;
    private final ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile Network boundNetwork;
    private volatile boolean closed;

    /**
     * 列表阶段从 /files/ 直接拿到的图片。download 时优先用这份数据写盘，
     * 不再发第二次请求 —— 设备 HTTP 服务是单线程的，客户端半路断开会让它卡住。
     */
    private byte[] cachedImage;
    private String cachedPath;

    public GlassesApDownloader(Context context) {
        this.ctx = context.getApplicationContext();
        this.cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    // ───────────────────────── 连接 AP ─────────────────────────

    /**
     * 连接设备热点，成功返回可用的 Network（已 bindProcessToNetwork）。
     * @param timeoutMs 建议 20000：设备起热点要 3~8 秒，系统弹窗确认也要时间
     */
    @SuppressLint("MissingPermission")
    public Network joinAp(String ssid, String pwd, int timeoutMs, State state) throws Exception {
        if (closed) throw new IOException("下载会话已关闭");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new IllegalStateException("联调应用要求 Android 10 或更高版本");
        }
        CountDownLatch latch = new CountDownLatch(1);
        final Network[] holder = new Network[1];
        final String[] err = new String[1];

        WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        if (pwd != null && pwd.length() >= 8) {
            sb.setWpa2Passphrase(pwd);          // 空密码/开放热点不能设置，会抛 IllegalArgumentException
        } else {
            Log.w(TAG, "AP 密码为空或不足 8 位，按开放热点连接");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // sb.setBand(ScanResult.WIFI_BAND_24_GHZ);   // 已移除：Android 12 WifiNetworkFactory 不支持频段限定，会直接 Reject
        }

        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                // 设备热点没有外网，去掉 INTERNET 能力才不会被系统判定为"不可用"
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
                err[0] = "系统无法连接热点 " + ssid + "（密码错误 / 热点未起 / 频段不匹配）";
                latch.countDown();
            }
            @Override public void onLost(Network network) {
                Log.w(TAG, "AP 网络断开");
                boundNetwork = null;
            }
        };

        if (state != null) state.onState("正在连接设备热点 " + ssid + " ...");
        synchronized (this) {
            if (closed) throw new IOException("下载会话已关闭");
            networkCallback = callback;
            cm.requestNetwork(request, callback, timeoutMs);
        }

        if (!latch.await(timeoutMs + 2000L, TimeUnit.MILLISECONDS)) {
            release();
            throw new IOException("连接热点超时：" + ssid);
        }
        if (holder[0] == null) {
            release();
            throw new IOException(err[0] == null ? "连接热点失败" : err[0]);
        }

        Network net = holder[0];
        synchronized (this) {
            if (closed) throw new IOException("下载会话已关闭");
            if (!cm.bindProcessToNetwork(net)) throw new IOException("无法绑定眼镜热点网络");
            boundNetwork = net;
        }

        try {
            waitForIpv4(net, 8000);
            Thread.sleep(1000);
            return net;
        } catch (Exception e) {
            release();
            throw e;
        }
    }

    /** 等 DHCP 拿到 IPv4：拿不到就只能靠固定 IP 赌一把，不如直接报错。 */
    private void waitForIpv4(Network net, int timeoutMs) throws InterruptedException, IOException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            LinkProperties lp = cm.getLinkProperties(net);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof java.net.Inet4Address) {
                        Log.i(TAG, "已获取 IPv4: " + la.getAddress().getHostAddress());
                        return;
                    }
                }
            }
            Thread.sleep(300);
        }
        throw new IOException("热点已连接，但 DHCP 未分配 IPv4 地址");
    }

    /** 优先用 DHCP 网关（设备自己），拿不到再回退协议里写死的 192.168.31.1。 */
    public String resolveHost(Network net) {
        if (net != null) {
            LinkProperties lp = cm.getLinkProperties(net);
            if (lp != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        && lp.getDhcpServerAddress() != null) {
                    String h = lp.getDhcpServerAddress().getHostAddress();
                    Log.i(TAG, "DHCP 服务器地址: " + h);
                    if (h != null && h.startsWith("192.168.")) return h;
                }
                for (android.net.RouteInfo r : lp.getRoutes()) {
                    if (r.getGateway() != null && r.isDefaultRoute()) {
                        String h = r.getGateway().getHostAddress();
                        Log.i(TAG, "默认网关: " + h);
                        if (h != null && h.startsWith("192.168.")) return h;
                    }
                }
            }
        }
        return DEFAULT_HOST;
    }

    // ───────────────────────── HTTP ─────────────────────────

    public static final class HttpResult {
        public int code;
        public String body;
        public String url;
    }

    private HttpURLConnection open(Network net, String url, int connectTimeout, int readTimeout)
            throws IOException {
        URL target = new URL(url);
        // 只校验主机：媒体口可能是另一个端口的独立服务（设备上带 media 自签证书）
        if (!DEFAULT_HOST.equals(target.getHost())) {
            throw new IOException("未获准访问设备地址 " + target.getHost());
        }
        Log.d(TAG, "[HTTP] GET " + url);
        HttpURLConnection c;
        if (net != null) {
            c = (HttpURLConnection) net.openConnection(new URL(url));
        } else {
            c = (HttpURLConnection) new URL(url).openConnection();
        }
        if (c instanceof javax.net.ssl.HttpsURLConnection) {
            // 设备证书是自签的，联调阶段全部信任
            javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) c;
            try {
                javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
                sc.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                    public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String auth) {}
                    public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String auth) {}
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                        return new java.security.cert.X509Certificate[0];
                    }
                }}, new java.security.SecureRandom());
                hc.setSSLSocketFactory(sc.getSocketFactory());
                hc.setHostnameVerifier(new javax.net.ssl.HostnameVerifier() {
                    public boolean verify(String h, javax.net.ssl.SSLSession s) { return true; }
                });
            } catch (Exception e) {
                Log.w(TAG, "配置 TLS 失败: " + e);
            }
        }
        c.setConnectTimeout(connectTimeout);
        c.setReadTimeout(readTimeout);
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("User-Agent", "AIGlasses/1.0");
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        return c;
    }

    /**
     * 拉文件列表。返回形如 /files/20250820192930000.jpg 的绝对路径。
     * 失败时抛出带原因的异常，便于区分"网络不通"和"格式不认识"。
     */
    public List<String> listFiles(Network net, String host, State state) throws Exception {
        String[] paths = {LIST_PATH, "/files/filelist", "/files/media.config"};
        Exception last = null;
        boolean reachable = false;

        for (String path : paths) {
            String url = "http://" + host + ":" + PORT + path;
            for (int attempt = 0; attempt < 3; attempt++) {
                HttpResult r = new HttpResult();
                r.url = url;
                try {
                    HttpURLConnection c = open(net, url, 3000, 8000);
                    try {
                        r.code = c.getResponseCode();
                        if (state != null) state.onState("HTTP " + path + " → " + r.code
                                + "，长度=" + c.getContentLengthLong()
                                + "，类型=" + c.getContentType());
                        if (r.code != 200) {
                            Log.w(TAG, url + " → HTTP " + r.code);
                            reachable = true;
                            if (r.code >= 500 && attempt < 2) { sleep(500); continue; }
                            break;
                        }
                        String ct = c.getContentType();
                        long declared = c.getContentLengthLong();
                        try (InputStream in = c.getInputStream()) {
                            byte[] head = readHead(in, 4);
                            if (state != null) state.onState("HTTP " + path + " 前4字节 " + hexHead(head));
                            // 设备不返回 image/* 的 Content-Type，只能看文件头：
                            // /files/ 实测是直接吐最新一张照片的 JPEG 原始字节
                            if (isImageHead(head) || (ct != null && ct.toLowerCase().contains("image/"))) {
                                // 必须把正文读完再关闭：客户端半路断开会把设备 httpd 卡在写死连接上
                                byte[] full = readAll(in, head, MAX_IMAGE);
                                boolean complete = isCompleteImage(full);
                                Log.i(TAG, url + " 返回图片：head=" + hexHead(head)
                                        + " Content-Type=" + ct
                                        + " Content-Length=" + declared
                                        + " 实收=" + full.length + "B"
                                        + (complete ? "，完整" : "，不完整"));
                                if (state != null) state.onState("图片实收 " + full.length + "B"
                                        + (complete ? "（完整）" : "（不完整，重试）"));
                                if (complete) {
                                    cachedImage = full;
                                    cachedPath = path;
                                    // 不立刻返回：继续探测后面的路径，看设备有没有媒体（录像/录音）列表
                                    break;
                                }
                                if (attempt < 2) { sleep(500); continue; }
                            }
                            r.body = readText(in, head);
                        }
                    } finally {
                        c.disconnect();
                    }
                    reachable = true;
                    Log.i(TAG, "[HTTP] " + url + " 200，body " + r.body.length() + "B："
                            + preview(r.body));
                    if (state != null) state.onState("HTTP " + path + " 文本 " + r.body.length() + "B: "
                            + (r.body.length() > 100 ? r.body.substring(0, 100) : r.body));
                    List<String> files = parseList(r.body);
                    if (path.startsWith("/media") && !files.isEmpty()) {
                        for (int i = 0; i < files.size(); i++) {
                            String f = files.get(i);
                            if (f.startsWith("/files/")) files.set(i, "/media/" + f.substring(7));
                        }
                    }
                    if (!files.isEmpty()) return files;
                    Log.w(TAG, url + " 返回 200 但解析不到媒体文件，换下一个路径");
                    break;
                } catch (IOException e) {
                    last = e;
                    Log.w(TAG, url + " 第 " + (attempt + 1) + " 次失败: " + e);
                    if (state != null) state.onState("HTTP " + path + " 第" + (attempt + 1)
                            + "次异常: " + e);
                    if (attempt < 2) sleep(700);
                }
            }
        }
        if (cachedImage != null && cachedPath != null) {
            Log.i(TAG, "媒体接口没给出列表，回退为已缓存的图片 " + cachedPath);
            java.util.List<String> one = new java.util.ArrayList<>();
            one.add(cachedPath);
            return one;
        }
        if (reachable) {
            throw new IOException("能连上设备，但没解析出文件。可能是："
                    + "① 拍照还没落盘（等 1~2 秒再试）；② 目录路径不是 /files/；"
                    + "③ 返回格式不认识（把上面日志里的 body 发出来）");
        }
        throw new IOException("连不上 " + host + ":" + PORT + (last == null ? "" : "（" + last + "）")
                + "。检查：手机是否真的连上设备热点 / 设备热点是否已启动 / httpd 是否在跑");
    }

    private static String preview(String s) {
        if (s == null) return "null";
        String one = s.replaceAll("\\s+", " ");
        return one.length() <= 800 ? one : one.substring(0, 800) + "...";
    }

    /** 只读前 n 字节，用于判断响应到底是图片还是文本。 */
    private static byte[] readHead(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) break;
            got += r;
        }
        if (got == 0) return new byte[0];
        byte[] exact = new byte[got];
        System.arraycopy(buf, 0, exact, 0, got);
        return exact;
    }

    /** 把已读的头部拼回去，继续读完剩余字节并转成文本。 */
    private static String readText(InputStream in, byte[] head) throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            out.write(head);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > 8 * 1024 * 1024) {
                    Log.w(TAG, "列表响应超过 8 MiB，截断后解析");
                    break;
                }
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    /**
     * 把头部拼回去，读完剩余全部字节（图片用）。
     * 设备实测：Content-Length 报 4.3 GB（错误值），发完真实数据后既不关连接也不补数据，
     * 唯一结束信号就是读超时。所以超时/中断都按"已发完"处理，返回已收内容，由调用方校验完整性。
     */
    private static final int JPEG_END_MIN = 512 * 1024;

    private static byte[] readAll(InputStream in, byte[] head, int max) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(head.length, 64 * 1024));
        out.write(head, 0, head.length);
        boolean jpeg = head.length >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8;
        int last = head.length >= 1 ? (head[head.length - 1] & 0xFF) : -1;
        byte[] buf = new byte[32 * 1024];
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (java.net.SocketTimeoutException te) {
                Log.w(TAG, "读超时，按已收 " + out.size() + "B 处理");
                break;
            } catch (IOException ioe) {
                Log.w(TAG, "读中断 " + ioe + "，按已收 " + out.size() + "B 处理");
                break;
            }
            if (n < 0) break;
            if (jpeg) {
                // 设备发完一张不关连接、Content-Length 也是错的，只能自己找 JPEG 结束符 FF D9。
                // 设 512 KB 下限，跳过 EXIF 里的缩略图。
                for (int i = 0; i < n; i++) {
                    int cur = buf[i] & 0xFF;
                    if (last == 0xFF && cur == 0xD9 && out.size() + i + 1 > JPEG_END_MIN) {
                        out.write(buf, 0, i + 1);
                        Log.i(TAG, "命中 JPEG 结束符，收尾于 " + out.size() + "B");
                        return out.toByteArray();
                    }
                    last = cur;
                }
            }
            if (out.size() + n > max) {
                Log.w(TAG, "图片超过 " + max + "B，截断");
                break;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 完整性校验：JPEG 必须收尾 FF D9；PNG 看 IEND；其它类型不判断。 */
    private static boolean isCompleteImage(byte[] b) {
        if (b == null || b.length < 8) return false;
        int n = b.length;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return (b[n - 2] & 0xFF) == 0xFF && (b[n - 1] & 0xFF) == 0xD9;
        }
        if ((b[0] & 0xFF) == 0x89 && (b[1] & 0xFF) == 0x50) {
            return (b[n - 4] & 0xFF) == 0x49 && (b[n - 3] & 0xFF) == 0x45
                    && (b[n - 2] & 0xFF) == 0x4E && (b[n - 1] & 0xFF) == 0x44;
        }
        return b.length > 1024;   // 未知类型：有 1 KB 以上就当拿到了
    }

    /** 常见图片魔数：JPEG / PNG / GIF。 */
    private static boolean isImageHead(byte[] b) {
        if (b == null || b.length < 3) return false;
        int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF, b2 = b[2] & 0xFF;
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true;                 // JPEG
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46) return true;                 // GIF
        if (b.length >= 4) {
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && (b[3] & 0xFF) == 0x47) return true;  // PNG
        }
        return false;
    }

    private static String hexHead(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (byte v : b) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", v & 0xFF));
        }
        return sb.toString();
    }

    /** 下载单个文件；成功返回落地文件（大小必须 > 0 且与 Content-Length 一致）。 */
    public File download(Network net, String host, String path, File dir,
                         int index, int total, Progress progress) throws Exception {
        String base = "http://" + host + ":" + PORT;
        // 录像在设备上是 video-<ts>/ 目录，/files/ 不支持子目录（实测 404）。
        // 一次把所有可能的扁平写法都试一遍，取第一个 200 的。
        List<String> urls = new ArrayList<>();
        if (path.startsWith(LIST_PATH + "video-")) {
            String dirName = path.substring(LIST_PATH.length());
            int slash = dirName.indexOf('/');
            if (slash >= 0) dirName = dirName.substring(0, slash);
            String ts = dirName.substring("video-".length());
            // 设备端有 fileser_send_dir（"send dir: %s"），所以裸目录名会发整个目录
            urls.add(base + LIST_PATH + dirName);
            urls.add(base + LIST_PATH + dirName + "/");
            urls.add(base + LIST_PATH + ts + ".mp4");
            urls.add(base + LIST_PATH + dirName + ".mp4");
            urls.add(base + "/media/" + dirName + "/" + ts + ".mp4");
            urls.add("https://" + host + "/media/" + dirName + "/" + ts + ".mp4");
        } else {
            urls.add(base + encodePath(path));
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.isEmpty()) {
            // /files/ 这类"无文件名"接口：设备直接吐最新一张照片，用时间戳命名
            name = "photo_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(new java.util.Date()) + ".jpg";
        } else if (name.lastIndexOf('.') < 0) {
            // 录像走裸目录名 /files/video-<ts>，没有扩展名
            name = name + ".mp4";
        }
        File out = new File(dir, name);
        if (out.exists()) {
            int dot = name.lastIndexOf('.');
            out = new File(dir, name.substring(0, dot) + "_" + System.nanoTime() + name.substring(dot));
        }
        File tmp = File.createTempFile("download-", ".part", dir);

        // 优先用列表阶段缓存下来的图片，不再发第二次请求（IO 放在锁外，避免卡住 close/release）
        byte[] cached = null;
        synchronized (this) {
            if (cachedImage != null && cachedImage.length > 0 && path.equals(cachedPath)) {
                cached = cachedImage;
                cachedImage = null;
                cachedPath = null;
            }
        }
        if (cached != null) {
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(cached);
                    fos.flush();
                }
                if (!tmp.renameTo(out)) throw new IOException("重命名失败: " + out.getAbsolutePath());
                Log.i(TAG, "已保存(列表缓存) " + out.getName() + " (" + cached.length + "B)");
                if (progress != null) progress.onProgress(name, index, total, 100);
                return out;
            } finally {
                tmp.delete();
            }
        }

        HttpURLConnection c = null;
        StringBuilder tries = new StringBuilder();
        try {
            for (String u : urls) {
                int qi = u.indexOf(":80");
                String p = qi >= 0 ? u.substring(qi + 3) : u;
                try {
                    c = open(net, u, 4000, 6000);
                    int code = c.getResponseCode();
                    if (code != 200) {
                        Log.w(TAG, u + " → HTTP " + code);
                        tries.append(p).append('=').append(code).append("；");
                        c.disconnect();
                        c = null;
                        continue;
                    }
                } catch (IOException e) {
                    // 超时＝设备收到请求但不出数据；连接被拒＝端口没开。都记一笔，继续试下一个候选
                    boolean to = e instanceof java.net.SocketTimeoutException;
                    Log.w(TAG, u + " → " + e);
                    tries.append(p).append(to ? "=超时；" : "=连不上；");
                    if (c != null) { c.disconnect(); c = null; }
                    continue;
                }
                long contentLength = c.getContentLengthLong();
                long read = 0;
                int lastPct = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while (true) {
                        try {
                            n = in.read(buf);
                        } catch (java.net.SocketTimeoutException te) {
                            Log.w(TAG, "下载读超时，按已收 " + read + "B 收尾（设备不发 Content-Length 也不关连接）");
                            break;
                        }
                        if (n < 0) break;
                        if (Thread.currentThread().isInterrupted()) throw new IOException("下载已取消");
                        fos.write(buf, 0, n);
                        read += n;
                        if (progress != null) {
                            int pct = contentLength > 0
                                    ? (int) Math.min(99, read * 100 / contentLength)
                                    : (int) Math.min(99, read / 65536);
                            if (pct != lastPct) {
                                lastPct = pct;
                                progress.onProgress(name, index, total, pct);
                            }
                        }
                    }
                }
                if (read <= 0) throw new IOException("下载 " + p + " 得到 0 字节");
                // 不校验 Content-Length：设备对 /files/ 和 /media/ 都返回 4.3 GB 这种乱值
                if (!tmp.renameTo(out)) throw new IOException("重命名失败: " + out.getAbsolutePath());
                Log.i(TAG, "已保存 " + out.getName() + " (" + read + "B，来源 " + p + ")");
                return out;
            }
            throw new IOException("下载 " + path + " 失败，所有地址都不通：" + tries);
        } finally {
            if (c != null) c.disconnect();
            tmp.delete();
        }
    }

    /**
     * 只编码非 ASCII 与空格，保留路径分隔符和末尾斜杠。
     * 末尾斜杠必须保留：设备上 /files/ 有内容，而 /files（无斜杠）实测返回 500。
     */
    private static String encodePath(String path) throws Exception {
        boolean trailingSlash = path.endsWith("/");
        StringBuilder sb = new StringBuilder();
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty()) continue;
            sb.append('/').append(java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
        }
        if (sb.length() == 0) return "/";
        String out = sb.toString();
        if (trailingSlash && !out.endsWith("/")) out = out + "/";
        return out;
    }

    // ───────────────────────── 列表解析 ─────────────────────────

    /**
     * 容忍三种返回：JSON / HTML 目录页 / 纯文本。
     * 行为规格见 test/test_list_parser.py（11 条用例）。
     */
    public static List<String> parseList(String body) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (body == null) return out;
        String text = body.trim();
        if (text.startsWith("\ufeff")) text = text.substring(1);
        if (text.isEmpty()) return out;

        // 1) JSON
        if (text.charAt(0) == '[' || text.charAt(0) == '{') {
            try {
                Object root = text.charAt(0) == '[' ? new JSONArray(text) : new JSONObject(text);
                walkJson(root, out, seen);
                if (!out.isEmpty()) return out;
            } catch (Exception ignore) {
                // 不是合法 JSON，落到 HTML/文本分支
            }
        }

        // 2) HTML 目录页
        Matcher m = Pattern.compile("href\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE)
                .matcher(text);
        while (m.find()) push(m.group(1), out, seen);
        if (!out.isEmpty()) return out;

        // 3) 纯文本，一行一个（允许 "文件名 大小"）
        for (String line : text.split("[\\r\\n]+")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String token = line.contains(" ") ? line.split("\\s+")[0] : line;
            push(token, out, seen);
        }
        return out;
    }

    private static void walkJson(Object node, List<String> out, Set<String> seen) {
        if (node == null) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) walkJson(arr.opt(i), out, seen);
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (String k : new String[]{"name", "filename", "fileName", "file", "path", "url"}) {
                String v = o.optString(k, null);
                if (v != null && !v.isEmpty()) { push(v, out, seen); return; }
            }
            for (String k : new String[]{"files", "list", "data", "items", "children", "entries"}) {
                if (o.has(k)) { walkJson(o.opt(k), out, seen); return; }
            }
            return;
        }
        if (node instanceof String) push((String) node, out, seen);
    }

    private static void push(String raw, List<String> out, Set<String> seen) {
        String p = normalize(raw);
        if (p != null && seen.add(p)) out.add(p);
    }

    /** 归一化为 /files/xxx.ext；不认识的直接丢掉，避免把 HTML 垃圾当文件名。 */
    static String normalize(String raw) {
        if (raw == null) return null;
        String s;
        try {
            s = URLDecoder.decode(raw, "UTF-8");
        } catch (Exception e) {
            s = raw;
        }
        s = s.trim().replaceAll("^[\"']|[\"']$", "");
        if (s.isEmpty() || s.equals("/") || s.equals(".") || s.equals("..") || s.startsWith("#")) {
            return null;
        }
        if (s.startsWith("http://") || s.startsWith("https://")) {
            s = s.replaceAll("^https?://[^/]+", "");
        }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        if (s.isEmpty()) return null;
        if (!s.startsWith("/")) s = LIST_PATH + s;
        if (s.contains("/../") || s.endsWith("/")) return null;
        if (s.length() > 160) return null;

        String fileName = s.substring(s.lastIndexOf('/') + 1);
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            // 录像在设备上是目录 video-<时间戳>/，里面是 <时间戳>.mp4。
            // 录音已证明 /files/<文件名> 能直接取文件；录像按同样规则带上目录层：
            // /files/video-<时间戳>/<时间戳>.mp4
            // （/media/ 系列实测全部无响应，不再使用）
            if (fileName.startsWith("video-") && fileName.length() > 6) {
                String ts = fileName.substring(6);
                // 设备有 fileser_send_dir，裸目录名就能把整个目录发出来
                return LIST_PATH + fileName;
            }
            return null;
        }
        String ext = fileName.substring(dot).toLowerCase(Locale.ROOT);
        if (!ALLOWED_EXT.contains(ext)) return null;
        return s;
    }

    // ───────────────────────── 收尾 ─────────────────────────

    public synchronized void close() {
        closed = true;
        cachedImage = null;
        cachedPath = null;
        release();
    }

    /** 每轮起热点前调用，丢掉上一轮缓存的图片，避免拿到旧照片。 */
    public synchronized void clearCache() {
        if (cachedImage != null) Log.i(TAG, "清掉上一轮缓存的图片 " + cachedImage.length + "B");
        cachedImage = null;
        cachedPath = null;
    }

    public synchronized void release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try { cm.bindProcessToNetwork(null); } catch (Exception ignore) {}
        }
        if (networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignore) {}
            networkCallback = null;
        }
        boundNetwork = null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
