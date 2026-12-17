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

    private final Context ctx;
    private final ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile Network boundNetwork;
    private volatile boolean closed;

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
            sb.setBand(ScanResult.WIFI_BAND_24_GHZ);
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
        if (!DEFAULT_HOST.equals(target.getHost()) || target.getPort() != PORT) {
            throw new IOException("未获准访问设备地址 " + target.getHost());
        }
        Log.d(TAG, "[HTTP] GET " + url);
        HttpURLConnection c;
        if (net != null) {
            c = (HttpURLConnection) net.openConnection(new URL(url));
        } else {
            c = (HttpURLConnection) new URL(url).openConnection();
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
        String[] paths = {LIST_PATH, "/files", "/list", "/"};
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
                        if (r.code != 200) {
                            Log.w(TAG, url + " → HTTP " + r.code);
                            reachable = true;
                            if (r.code >= 500 && attempt < 2) { sleep(500); continue; }
                            break;
                        }
                        r.body = readBody(c);
                    } finally {
                        c.disconnect();
                    }
                    reachable = true;
                    Log.i(TAG, "[HTTP] " + url + " 200，body " + r.body.length() + "B："
                            + preview(r.body));
                    List<String> files = parseList(r.body);
                    if (!files.isEmpty()) return files;
                    Log.w(TAG, url + " 返回 200 但解析不到媒体文件，换下一个路径");
                    break;
                } catch (IOException e) {
                    last = e;
                    Log.w(TAG, url + " 第 " + (attempt + 1) + " 次失败: " + e);
                    if (attempt < 2) sleep(700);
                }
            }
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
        return one.length() <= 300 ? one : one.substring(0, 300) + "...";
    }

    private static String readBody(HttpURLConnection c) throws IOException {
        try (InputStream in = c.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > 1024 * 1024) throw new IOException("设备文件列表超过 1 MiB");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    /** 下载单个文件；成功返回落地文件（大小必须 > 0 且与 Content-Length 一致）。 */
    public File download(Network net, String host, String path, File dir,
                         int index, int total, Progress progress) throws Exception {
        String url = "http://" + host + ":" + PORT + encodePath(path);
        String name = path.substring(path.lastIndexOf('/') + 1);
        File out = new File(dir, name);
        if (out.exists()) {
            int dot = name.lastIndexOf('.');
            out = new File(dir, name.substring(0, dot) + "_" + System.nanoTime() + name.substring(dot));
        }
        File tmp = File.createTempFile("download-", ".part", dir);
        HttpURLConnection c = null;
        try {
            c = open(net, url, 5000, 30000);
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("下载 " + path + " 返回 HTTP " + code);
            long contentLength = c.getContentLengthLong();
            long read = 0;
            int lastPct = -1;
            try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("下载已取消");
                    fos.write(buf, 0, n);
                    read += n;
                    if (contentLength > 0 && progress != null) {
                        int pct = (int) (read * 100 / contentLength);
                        if (pct != lastPct) {
                            lastPct = pct;
                            progress.onProgress(name, index, total, pct);
                        }
                    }
                }
            }
            if (read <= 0) throw new IOException("下载 " + path + " 得到 0 字节");
            if (contentLength > 0 && read != contentLength) {
                throw new IOException("下载不完整 " + read + "/" + contentLength);
            }
            if (!tmp.renameTo(out)) throw new IOException("重命名失败: " + out.getAbsolutePath());
            Log.i(TAG, "已保存 " + out.getName() + " (" + read + "B)");
            return out;
        } finally {
            if (c != null) c.disconnect();
            tmp.delete();
        }
    }

    /** 只编码非 ASCII 与空格，保留路径分隔符。 */
    private static String encodePath(String path) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty()) continue;
            sb.append('/').append(java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
        }
        return sb.length() == 0 ? "/" : sb.toString();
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
        if (dot < 0) return null;
        String ext = fileName.substring(dot).toLowerCase(Locale.ROOT);
        if (!ALLOWED_EXT.contains(ext)) return null;
        return s;
    }

    // ───────────────────────── 收尾 ─────────────────────────

    public synchronized void close() {
        closed = true;
        release();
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