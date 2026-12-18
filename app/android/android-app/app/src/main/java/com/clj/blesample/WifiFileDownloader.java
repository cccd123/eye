package com.clj.blesample;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通过 WiFi AP 模式从设备下载文件。
 * 流程：连接 WiFi → 获取文件列表 → 逐个下载 → 回调通知结果
 */
public class WifiFileDownloader {

    private static final String TAG = "AIGlassesActivity";

    /** 设备 AP 模式下的固定 IP */
    public static final String DEVICE_IP = "192.168.31.1";

    /** HTTP 服务端口号 */
    public static final int HTTP_PORT = 80;

    /** 文件列表接口路径 */
    private static final String LIST_PATH = "/files/";

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS    = 30_000;

    public enum FileFilter { PHOTO, VIDEO, ALL }

    public interface Callback {
        void onStatus(String message);
        /**
         * 下载进度回调（在主线程触发）。
         * @param filename  当前文件名
         * @param fileIndex 当前是第几个文件（1-based）
         * @param fileTotal 文件总数
         * @param bytePct   当前文件字节进度 0-100，-1 表示未知
         */
        void onProgress(String filename, int fileIdx, int fileTotal, int bytePct);
        void onFileDownloaded(File file);
        void onComplete(int downloadedCount);
        void onError(String message);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean cancelled = false;
    private Network boundNetwork;

    public WifiFileDownloader(Context context) {
        this.context = context.getApplicationContext();
    }

    /** 构建 HTTP 基础 URL，含端口号 */
    private String getBaseUrl() {
        return "http://" + DEVICE_IP + ":" + HTTP_PORT;
    }

    /** 连接到指定 WiFi AP，然后下载文件 */
    @SuppressLint("MissingPermission")
    public void start(String ssid, String password, FileFilter filter, File saveDir, Callback cb) {
        cancelled = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+ 使用 WifiNetworkSpecifier
            startWithNetworkSpecifier(ssid, password, filter, saveDir, cb);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            // Android 5-9 使用 WifiManager + ConnectivityManager
            startWithWifiManager(ssid, password, filter, saveDir, cb);
            postError(cb,"当前手机系统版本过低，不支持该功能，请使用Android10及以上版本设备");
        } else {
            // Android 4 及以下直接通知用户手动连接
            postStatus(cb, "请在系统设置中连接WiFi: " + ssid + "  密码: " + password);
            postStatus(cb, "连接后将自动开始下载");
            executor.execute(() -> downloadFiles(null, filter, saveDir, cb));
        }
    }

    // ==================== Android 10+ (API 29+) 连接方式 ====================

    @SuppressLint("MissingPermission")
    private void startWithNetworkSpecifier(String ssid, String password,
                                           FileFilter filter, File saveDir, Callback cb) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);

        WifiNetworkSpecifier.Builder specBuilder = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(password);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            specBuilder.setBand(ScanResult.WIFI_BAND_24_GHZ);
        }

        WifiNetworkSpecifier specifier = specBuilder.build();

        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                Log.d(TAG, "[WiFi连接] onAvailable: " + ssid);
                boundNetwork = network;
                // 绑定进程到该网络，确保 HTTP 请求走此网络
                bindToNetwork(network);
                postStatus(cb, "WiFi已连接: " + ssid + "，正在获取文件列表...");
                executor.execute(() -> downloadFiles(network, filter, saveDir, cb));
            }

            @Override
            public void onUnavailable() {
                Log.e(TAG, "[WiFi连接] onUnavailable: 无法连接 " + ssid);
                postError(cb, "无法连接到设备WiFi: " + ssid);
            }

            @Override
            public void onLost(Network network) {
                Log.w(TAG, "[WiFi连接] onLost: 网络断开");
                boundNetwork = null;
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                Log.d(TAG, "[WiFi连接] onCapabilitiesChanged: " + networkCapabilities);
            }
        };

        postStatus(cb, "正在连接设备WiFi: " + ssid + " ...");
        Log.d(TAG, "[WiFi连接] requestNetwork for SSID: " + ssid);
        cm.requestNetwork(request, networkCallback);
    }

    // ==================== Android 5-9 (API 21-28) 连接方式 ====================

    @SuppressLint("MissingPermission")
    private void startWithWifiManager(String ssid, String password,
                                      FileFilter filter, File saveDir, Callback cb) {
        WifiManager wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);

        // 开启 WiFi
        if (!wifiManager.isWifiEnabled()) {
            wifiManager.setWifiEnabled(true);
            postStatus(cb, "正在开启WiFi...");
            // 等待 WiFi 开启
            int retry = 0;
            while (!wifiManager.isWifiEnabled() && retry < 20) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                retry++;
            }
        }

        // 检查是否已连接目标 SSID
        String currentSsid = wifiManager.getConnectionInfo().getSSID();
        if (currentSsid != null && (currentSsid.equals("\"" + ssid + "\"") || currentSsid.equals(ssid))) {
            Log.d(TAG, "[WiFi连接] 已连接到目标SSID: " + currentSsid);
            postStatus(cb, "已连接到: " + ssid + "，开始下载...");
            executor.execute(() -> downloadFiles(null, filter, saveDir, cb));
            return;
        }

        // 创建 WiFi 配置
        WifiConfiguration wifiConfig = new WifiConfiguration();
        wifiConfig.SSID = "\"" + ssid + "\"";
        wifiConfig.preSharedKey = "\"" + password + "\"";
        wifiConfig.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);

        // 添加/更新网络配置
        int netId = wifiManager.addNetwork(wifiConfig);
        if (netId == -1) {
            // 尝试查找已存在的配置
            List<WifiConfiguration> configuredNetworks = wifiManager.getConfiguredNetworks();
            if (configuredNetworks != null) {
                for (WifiConfiguration config : configuredNetworks) {
                    if (config.SSID != null && config.SSID.equals("\"" + ssid + "\"")) {
                        netId = config.networkId;
                        break;
                    }
                }
            }
        }

        if (netId == -1) {
            postError(cb, "无法添加WiFi配置: " + ssid);
            return;
        }

        // 断开当前连接，连接目标网络
        wifiManager.disconnect();
        boolean enabled = wifiManager.enableNetwork(netId, true);
        boolean connected = wifiManager.reconnect();

        Log.d(TAG, "[WiFi连接] enableNetwork=" + enabled + ", reconnect=" + connected + ", netId=" + netId);

        if (enabled && connected) {
            postStatus(cb, "已请求连接: " + ssid + "，等待连接成功...");
            // 等待连接成功
            executor.execute(() -> {
                int retry = 0;
                while (retry < 30) {
                    if (cancelled) return;
                    String connectedSsid = wifiManager.getConnectionInfo().getSSID();
                    if (connectedSsid != null && connectedSsid.equals("\"" + ssid + "\"")) {
                        Log.d(TAG, "[WiFi连接] 连接成功: " + connectedSsid);
                        postStatus(cb, "WiFi已连接: " + ssid + "，开始下载...");
                        Log.d(TAG, "[WiFi连接] saveDir: " + saveDir);

                        Network currentNet = null;
                        if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.M){
                            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                            currentNet = cm.getActiveNetwork();
                            if(currentNet != null){
                                bindToNetwork(currentNet);
                                Log.d(TAG,"[WiFi连接] bind activeNetwork success");
                                // =====增加延时，等待系统网络路由完成=====
                                try {
                                    Thread.sleep(500);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                        downloadFiles(currentNet, filter, saveDir, cb);
                        return;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    retry++;
                }
                postError(cb, "连接WiFi超时: " + ssid);
            });
        } else {
            postError(cb, "连接WiFi失败: " + ssid);
        }
    }

    /** 绑定进程到指定网络（Android 5+） */
    @SuppressLint("NewApi")
    private void bindToNetwork(Network network) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.bindProcessToNetwork(network);
            Log.d(TAG, "[WiFi连接] bindProcessToNetwork: " + network);
        }
    }

    /** 解除网络绑定 */
    @SuppressLint("NewApi")
    private void unbindFromNetwork() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.bindProcessToNetwork(null);
            Log.d(TAG, "[WiFi连接] unbindProcessToNetwork");
        }
    }

    // ==================== 下载逻辑 ====================

    /** 连接到 WiFi 后的主下载逻辑（在后台线程执行） */

    /** 从设备获取文件列表，返回文件名列表 */
    private List<String> fetchFileList(Network network, Callback cb) {
        String[] endpoints = {LIST_PATH, "/files", "/list", "/"};
        boolean hasAnyResponse = false; //标记：是否有任意接口拿到非空body

        for (String ep : endpoints) {
            try {
                String url = getBaseUrl() + ep;
                Log.d(TAG, "[HTTP] 获取文件列表: " + url);
                String body = httpGet(network, url);
                if (body == null || body.isEmpty()) {
                    Log.d(TAG, ep + " response body null/empty, skip");
                    continue;
                }
                hasAnyResponse = true; // 成功拿到http响应
                Log.d(TAG, "[HTTP] 列表响应(" + ep + "): " + body.substring(0, Math.min(body.length(), 200)));

                List<String> result = parseFileList(body);
                if (!result.isEmpty()) {
                    Log.d(TAG, "[HTTP] 解析到 " + result.size() + " 个文件");
                    return result;
                } else {
                    Log.d(TAG, ep + " http访问成功，但解析未提取到文件名");
                }
            } catch (Exception e) {
                Log.w(TAG, "fetchFileList failed for " + ep + ": " + e.getMessage(), e);
                if(e instanceof android.os.NetworkOnMainThreadException){
                    postError(cb,"内部错误：网络请求运行在UI线程");
                }
            }
        }

        if(hasAnyResponse){
            // ✅网络通、接口返回数据，但是解析不到任何文件名 → 解析失败
            postError(cb, "已连接设备，但解析不到文件，请检查 /files 返回的数据格式");
        }else{
            // ❌全部接口都拿不到响应，网络层面失败
            postError(cb, "无法连接设备，请确认设备IP为 " + DEVICE_IP + ":" + HTTP_PORT);
        }
        return null;
    }
    /** 解析文件列表响应（JSON 数组 / 文本行 / HTML href） */
    /** 解析文件列表响应（JSON 数组 / 文本行 / HTML href） */
    private List<String> parseFileList(String body) {
        List<String> list = new ArrayList<>();
        body = body.trim();

        // 尝试 JSON 数组
        if (body.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(body);
                for (int i = 0; i < arr.length(); i++) {
                    String name;
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) {
                        name = obj.optString("name", "");
                    } else {
                        name = arr.optString(i, "");
                    }
                    if (!name.isEmpty()) {
                        list.add(name);
                    }
                }
                if (!list.isEmpty()) {
                    Log.d(TAG, "parseFileList: json parse ok, count=" + list.size());
                    return list;
                }
            } catch (Exception e) {
                Log.w(TAG, "parse json array failed", e);
            }
        }

        // 尝试 HTML <a href="filename">
        Pattern href = Pattern.compile("href=[\"']([^\"'?#]+)[\"']");
        Matcher m = href.matcher(body);
        while (m.find()) {
            String name = m.group(1);
            if (name != null && name.length() > 0 && name.length() < 50) {
                String fn = name.replaceAll("^/", "");
                if(!"..".equals(fn)){
                    list.add(fn);
                }
            }
        }
        if (!list.isEmpty()) {
            Log.d(TAG, "parseFileList: html href parse ok, count=" + list.size());
            return list;
        }

        // 尝试纯文本，每行一个文件名
        for (String line : body.split("[\r\n]+")) {
            line = line.trim();
            if (!line.isEmpty()) {
                list.add(line);
            }
        }
        Log.d(TAG, "parseFileList: plain text parse ok, count=" + list.size());
        return list;
    }
    /** 字节进度监听（后台线程回调，调用方自行 post 到主线程） */
    interface ByteProgressListener {
        void onPct(int pct);
    }

    /** 下载单个文件，通过 listener 实时上报字节进度 0-100 */
    /** 连接到 WiFi 后的主下载逻辑（在后台线程执行） */
    private void downloadFiles(Network network, FileFilter filter, File saveDir, Callback cb) {
        if (cancelled) return;
        try {
            List<String> fileList = fetchFileList(network, cb);
            if (fileList == null) {
                postStatus(cb, "获取文件列表失败");
                postComplete(cb, 0);
                return; // 删掉 unbindProcessNet();
            }

            List<String> targets = new ArrayList<>();
            for (String name : fileList) {
                if (matchesFilter(name, filter)) {
                    targets.add(name);
                }
            }
            Log.d(TAG,"原始解析文件数："+fileList.size()+"，过滤后jpg文件数："+targets.size());

            if (targets.isEmpty()) {
                postStatus(cb, "设备上没有找到匹配的jpg文件");
                postComplete(cb, 0);
                return; // 删掉 unbindProcessNet();
            }

            postStatus(cb, "共 " + targets.size() + " 个文件，开始下载...");
            int downloaded = 0;

            for (int i = 0; i < targets.size(); i++) {
                if (cancelled) break;
                String filename = targets.get(i);
                final int fileIdx = i + 1;
                final int fileTotal = targets.size();
                mainHandler.post(() -> cb.onProgress(filename, fileIdx, fileTotal, 0));

                File outFile = downloadFile(network, filename, saveDir, new ByteProgressListener() {
                    @Override
                    public void onPct(final int pct) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                cb.onProgress(filename, fileIdx, fileTotal, pct);
                            }
                        });
                    }
                });

                if (outFile != null) {
                    downloaded++;
                    final File f = outFile;
                    mainHandler.post(() -> cb.onFileDownloaded(f));
                }
            }

            final int total = downloaded;
            postStatus(cb, "下载完成，共 " + total + " 个文件");
            postComplete(cb, total);

        } finally {
            cleanNetworkCallback();
        }
        // =========【全部业务逻辑结束，统一在这里解绑进程网络】=========
        unbindProcessNet();
    }
  /** 下载单个文件，通过 listener 实时上报字节进度 0-100 */
    private File downloadFile(Network network, String filename, File saveDir,
                              ByteProgressListener listener) {
        File outFile = new File(saveDir, filename);
        String url = "http://" + DEVICE_IP + "/" + filename;
        try {
            HttpURLConnection conn = openConnection(network, url);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.connect();

            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "Download " + filename + " returned " + code);
                return null;
            }

            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(outFile)) {
                long contentLength = conn.getContentLengthLong();
                long bytesRead = 0;
                int lastPct = -1;
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled) return null;
                    out.write(buf, 0, n);
                    bytesRead += n;
                    if (contentLength > 0 && listener != null) {
                        int pct = (int) (bytesRead * 100 / contentLength);
                        if (pct != lastPct) {
                            lastPct = pct;
                            listener.onPct(pct);
                        }
                    }
                }
            }
            conn.disconnect();
            Log.d(TAG, "Downloaded: " + outFile.getAbsolutePath());
            return outFile;
        } catch (Exception e) {
            Log.e(TAG, "Failed to download " + filename + ": " + e.getMessage());
            if (outFile.exists()) outFile.delete();
            return null;
        }
    }
    private String httpGet(Network network, String urlStr) throws Exception {
        Log.d(TAG, "[HTTP] GET: " + urlStr);
        HttpURLConnection conn = openConnection(network, urlStr);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.connect();
        int responseCode = conn.getResponseCode();
        Log.d(TAG, "[HTTP] Response: " + responseCode);
        if (responseCode != 200) {
            conn.disconnect();
            return null;
        }
        try (InputStream in = conn.getInputStream()) {
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                sb.append(new String(buf,0,n));
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }


    private HttpURLConnection openConnection(Network network, String urlStr) throws Exception {
        URL url = new URL(urlStr);
        Log.d(TAG,"openConnection network="+network);
        if (network != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Log.d(TAG,"使用network.openConnection");
            return (HttpURLConnection) network.openConnection(url);
        }
        Log.d(TAG,"使用系统默认url.openConnection");
        return (HttpURLConnection) url.openConnection();
    }
    private boolean matchesFilter(String name, FileFilter filter) {
        if (filter == FileFilter.ALL) return true;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        //String lowerName = filename.toLowerCase();
        if (filter == FileFilter.PHOTO) {
            return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png");
        }
        return lower.endsWith(".mp4") || lower.endsWith(".avi")
                || lower.endsWith(".ts") || lower.endsWith(".mov");
    }
    public void cancel() {
        cancelled = true;
        cleanNetworkCallback();
        unbindProcessNet();
    }
    private void releaseNetwork() {
        unbindFromNetwork();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {}
            networkCallback = null;
        }
        boundNetwork = null;
    }

    private void postStatus(Callback cb, String msg) {
        mainHandler.post(() -> cb.onStatus(msg));
    }

    private void postError(Callback cb, String msg) {
        mainHandler.post(() -> cb.onError(msg));
    }

    private void postComplete(Callback cb, int count) {
        mainHandler.post(() -> cb.onComplete(count));
    }

    /** 仅清理NetworkCallback，不解除进程网络绑定（Android Q+） */
    private void cleanNetworkCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {}
            networkCallback = null;
        }
    }

    /** 真正解除进程绑定，业务全部结束后调用 */
    @SuppressLint("NewApi")
    private void unbindProcessNet() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.bindProcessToNetwork(null);
            Log.d(TAG, "[WiFi连接] unbindProcessToNetwork complete");
        }
        boundNetwork = null;
    }
}
