package com.museumglasses.guide.glasses;

import java.nio.charset.StandardCharsets;

/**
 * 解析 0x11 上报中的 TLV 0x11「媒体信息 SDP」。
 *
 * 原厂文档只写了"上报媒体信息SDP，TLV"，没有定义内部字节。下面的布局来自
 * 2026-12-18 全量 logcat 12:00:13.418 的唯一样本（TLV 值 42 字节）：
 *
 *   C0 A8 1F 01 | 50 00 | 00 00 | 2F 66 69 6C 65 73 2F | 00 × 27
 *   IPv4         端口LE  未知     路径 "/files/"（0 结尾 / 0 填充）
 *
 * 时机：设备在手机加入热点之后才上报（比拿到 IPv4 早 94 ms），
 * 所以它只能作为地址来源，不能作为"热点已就绪"信号。
 *
 * 只取已确认的字段；不认识的情况返回 null，由调用方走兜底。纯 Java，可做 JVM 单测。
 */
public final class SdpInfo {

    public final String host;
    public final int port;
    /** 以 "/" 开头、以 "/" 结尾的目录路径，例如 "/files/"。 */
    public final String path;

    public SdpInfo(String host, int port, String path) {
        this.host = host;
        this.port = port;
        this.path = path;
    }

    /** 拼出目录下某个文件的 URL；name 不做编码，调用方保证是安全文件名。 */
    public String url(String name) {
        return "http://" + host + ":" + port + path + (name == null ? "" : name);
    }

    @Override public String toString() {
        return host + ":" + port + path;
    }

    /** @param value TLV 0x11 的 value（不含 type/length 两字节） */
    public static SdpInfo parse(byte[] value) {
        if (value == null || value.length < 6) return null;
        int a = value[0] & 0xFF, b = value[1] & 0xFF, c = value[2] & 0xFF, d = value[3] & 0xFF;
        if (!isPrivateIpv4(a, b)) return null;
        int port = (value[4] & 0xFF) | ((value[5] & 0xFF) << 8);
        if (port <= 0) return null;

        String path = "/files/";
        if (value.length > 8) {
            int end = 8;
            while (end < value.length && value[end] != 0) end++;
            if (end > 8) {
                String p = new String(value, 8, end - 8, StandardCharsets.US_ASCII);
                if (isSafePath(p)) path = p.endsWith("/") ? p : p + "/";
                else return null;
            }
        }
        return new SdpInfo(a + "." + b + "." + c + "." + d, port, path);
    }

    /** 从一条 0x11 Notify 的 payload（TLV 列表）里找 SDP；没有则返回 null。 */
    public static SdpInfo fromReportPayload(byte[] payload) {
        GlassesProtocol.Tlv t = GlassesProtocol.findTlv(payload, GlassesProtocol.REPORT_SDP);
        return t == null ? null : parse(t.value);
    }

    static boolean isPrivateIpv4(int a, int b) {
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
    }

    private static boolean isSafePath(String p) {
        if (p.isEmpty() || p.charAt(0) != '/' || p.contains("..") || p.length() > 64) return false;
        for (int i = 0; i < p.length(); i++) {
            char ch = p.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                    || ch == '/' || ch == '_' || ch == '-' || ch == '.';
            if (!ok) return false;
        }
        return true;
    }
}
