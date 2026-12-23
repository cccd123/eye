package com.clj.blesample.glasses;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * V821 AI 眼镜 BLE 协议编解码。
 *
 * 帧结构（协议文档 表3）：
 *   55 AA | Seq(1) | Cmd(1) | CmdType(1) | PayloadLen(2, 小端) | Payload
 *
 * 与旧 BleProtocol 的区别：
 *   1. 0x30 缩略图 TLV 用 2 字节 Value（对齐文档 表34 的唯一实测示例）；
 *   2. 补齐 0x34 删除、0x35 清空、0x32 录音、0x10 查询、0xA0 上电；
 *   3. 解析带分包重组（一条 notify 里可能是半帧，也可能粘了两帧）。
 */
public final class GlassesProtocol {

    public static final byte[] HEADER = {0x55, (byte) 0xAA};

    public static final int TYPE_REQ    = 0x01;
    public static final int TYPE_RESP   = 0x02;
    public static final int TYPE_NOTIFY = 0x03;

    // 控制
    public static final int CMD_GET_INFO      = 0x10;
    public static final int CMD_REPORT        = 0x11;
    public static final int CMD_FILE_INFO     = 0x12;   // 设备 → App 的请求，App 须应答
    public static final int CMD_SET_TIME      = 0x2F;
    public static final int CMD_PHOTO         = 0x30;
    public static final int CMD_VIDEO         = 0x31;
    public static final int CMD_AUDIO         = 0x32;
    public static final int CMD_AI_PHOTO      = 0x33;
    public static final int CMD_DELETE_FILE   = 0x34;
    public static final int CMD_CLEAR_FILES   = 0x35;
    public static final int CMD_WIFI_SWITCH   = 0x36;
    public static final int CMD_SET_AP        = 0x37;
    public static final int CMD_WIFI_MODE     = 0x39;
    public static final int CMD_V821_POWER    = 0xA0;

    // 0x10 查询项（协议 表72）
    public static final int INFO_BATTERY       = 0x01;
    public static final int INFO_DATETIME      = 0x02;
    public static final int INFO_BT_NAME       = 0x03;
    public static final int INFO_VIDEO_STATE   = 0x10;
    public static final int INFO_AUDIO_STATE   = 0x11;
    public static final int INFO_WIFI_SWITCH   = 0x13;
    public static final int INFO_AP_ACCOUNT    = 0x14;
    public static final int INFO_WIFI_MODE     = 0x16;
    public static final int INFO_FILE_COUNT    = 0x17;
    public static final int INFO_STORAGE       = 0x18;
    public static final int INFO_AI_SUPPORT    = 0x19;
    public static final int INFO_VERSION       = 0x20;

    // 0x11 上报项（协议 表74）——注意 0x01 是电量，不是 SSID！
    public static final int REPORT_BATTERY       = 0x01;
    public static final int REPORT_VIDEO_STATE   = 0x0B;
    public static final int REPORT_AUDIO_STATE   = 0x0C;
    public static final int REPORT_V821_POWER    = 0x0F;
    public static final int REPORT_HOTSPOT_READY = 0x10;

    // WIFI 模式
    public static final int WIFI_MODE_AP  = 0x00;
    public static final int WIFI_MODE_STA = 0x01;

    private static int sSeq = 0;

    private GlassesProtocol() {}

    public static synchronized int nextSeq() {
        sSeq = (sSeq + 1) & 0xFF;
        return sSeq;
    }

    public static synchronized void resetSeq() {
        sSeq = 0;
    }

    // ───────────────────────── 组帧 ─────────────────────────

    public static byte[] frame(int cmd, int cmdType, byte[] payload, int seq) {
        int len = payload == null ? 0 : payload.length;
        ByteBuffer b = ByteBuffer.allocate(7 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.put(HEADER[0]);
        b.put(HEADER[1]);
        b.put((byte) (seq & 0xFF));
        b.put((byte) (cmd & 0xFF));
        b.put((byte) (cmdType & 0xFF));
        b.putShort((short) len);
        if (len > 0) b.put(payload);
        return b.array();
    }

    public static byte[] frame(int cmd, int cmdType, byte[] payload) {
        return frame(cmd, cmdType, payload, nextSeq());
    }

    public static byte[] tlv(int type, byte[] value) {
        int len = value == null ? 0 : value.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + len);
        out.write(type & 0xFF);
        out.write(len & 0xFF);
        if (len > 0) out.write(value, 0, len);
        return out.toByteArray();
    }

    public static byte[] tlv(int type, int oneByte) {
        return new byte[]{(byte) type, 0x01, (byte) oneByte};
    }

    public static byte[] tlvU16(int type, int v) {
        return new byte[]{(byte) type, 0x02, (byte) (v & 0xFF), (byte) ((v >> 8) & 0xFF)};
    }

    public static byte[] tlvU32(int type, int v) {
        return new byte[]{(byte) type, 0x04,
                (byte) (v & 0xFF), (byte) ((v >> 8) & 0xFF),
                (byte) ((v >> 16) & 0xFF), (byte) ((v >> 24) & 0xFF)};
    }

    public static byte[] tlvEmpty(int type) {
        return new byte[]{(byte) type, 0x00};
    }

    public static byte[] tlvStr(int type, String s) {
        return tlv(type, s.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) if (p != null) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    // ───────────────────────── 指令构造 ─────────────────────────

    /**
     * 0x2F 时间同步。必须在拍照/录像/录音之前调用，否则文件名时间戳是乱的。
     * 格式：yyyyMMdd'T'HHmmssZ，如 20251208T143000+0800（20 字节）。
     * 注意 Locale.US：某些系统语言下 SimpleDateFormat 会输出非 ASCII 数字。
     */
    public static byte[] setTime() {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd'T'HHmmssZ", Locale.US);
        String ts = f.format(new Date());
        return frame(CMD_SET_TIME, TYPE_REQ, tlvStr(0x01, ts));
    }

    /** 0x30 拍照（不带缩略图参数，最稳）。缩略图只有走 BLE FFF3 预览时才需要。 */
    public static byte[] takePhoto() {
        return frame(CMD_PHOTO, TYPE_REQ, null);
    }

    /**
     * 0x30 拍照 + 指定缩略图尺寸。
     * 文档 表32 写 Length=4，但 表34 的唯一实测示例是 Length=2（640→0x0280）。
     * 这里按实测示例走 2 字节；若设备回 0x01 失败，改用 takePhoto() 不带参数。
     */
    public static byte[] takePhotoWithThumb(int width, int height) {
        return frame(CMD_PHOTO, TYPE_REQ, concat(tlvU16(0x01, width), tlvU16(0x02, height)));
    }

    public static byte[] recordVideo(boolean start, int durationSec, int thumbW, int thumbH) {
        List<byte[]> list = new ArrayList<>();
        list.add(tlv(0x01, start ? 0x01 : 0x00));
        if (durationSec > 0) list.add(tlvU32(0x02, durationSec));
        if (thumbW > 0 && thumbH > 0) {
            list.add(tlvU32(0x03, thumbW));
            list.add(tlvU32(0x04, thumbH));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] b : list) out.write(b, 0, b.length);
        return frame(CMD_VIDEO, TYPE_REQ, out.toByteArray());
    }

    public static byte[] recordAudio(boolean start, int durationSec) {
        byte[] op = tlv(0x01, start ? 0x01 : 0x00);
        if (durationSec > 0) {
            return frame(CMD_AUDIO, TYPE_REQ, concat(op, tlvU32(0x02, durationSec)));
        }
        return frame(CMD_AUDIO, TYPE_REQ, op);
    }

    public static byte[] aiPhoto() {
        return frame(CMD_AI_PHOTO, TYPE_REQ, null);
    }

    /**
     * 0x33 识图拍照 + 指定分辨率，图片经 FFF3 返回。
     * @param valueBytes 宽高字段长度：文档 0x33 表写 4 字节，0x30 的示例用 2 字节，两种都要能试
     */
    public static byte[] aiPhoto(int width, int height, int valueBytes) {
        return frame(CMD_AI_PHOTO, TYPE_REQ, valueBytes == 4
                ? concat(tlvU32(0x01, width), tlvU32(0x02, height))
                : concat(tlvU16(0x01, width), tlvU16(0x02, height)));
    }

    public static byte[] wifiSwitch(boolean on) {
        return frame(CMD_WIFI_SWITCH, TYPE_REQ, new byte[]{(byte) (on ? 0x01 : 0x00)});
    }

    /** 0x37 设置 AP 账号，立即生效。命令总长 26B，MTU 23 时无法单包发送，必须先协商 MTU。 */
    public static byte[] setApAccount(String ssid, String pwd) {
        return frame(CMD_SET_AP, TYPE_REQ, concat(
                tlvStr(0x01, ssid),
                tlvStr(0x02, pwd),
                tlv(0x03, 0x00)));   // 0x00 = 立即生效
    }

    public static byte[] wifiMode(int mode) {
        return frame(CMD_WIFI_MODE, TYPE_REQ, new byte[]{(byte) mode});
    }

    /** 0x34 删除单个文件；id 用文件列表里拿到的原始标识（如 20250820192930000.jpg）。 */
    public static byte[] deleteFile(String id) {
        return frame(CMD_DELETE_FILE, TYPE_REQ, tlvStr(0x01, id));
    }

    public static byte[] clearFiles() {
        return frame(CMD_CLEAR_FILES, TYPE_REQ, new byte[]{0x00});
    }

    public static byte[] query(int... infoTypes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int t : infoTypes) {
            byte[] b = tlvEmpty(t);
            out.write(b, 0, b.length);
        }
        return frame(CMD_GET_INFO, TYPE_REQ, out.toByteArray());
    }

    public static byte[] v821Power(boolean on) {
        return frame(CMD_V821_POWER, TYPE_REQ, new byte[]{(byte) (on ? 0x01 : 0x00)});
    }

    // ───────────────────────── 解帧 ─────────────────────────

    public static final class Frame {
        public int seq;
        public int cmd;
        public int cmdType;
        public byte[] payload;

        public boolean isResponse() { return cmdType == TYPE_RESP; }
        public boolean isNotify()   { return cmdType == TYPE_NOTIFY; }

        /** 控制类响应约定：payload[0]==0x00 成功。 */
        public boolean success() {
            return payload != null && payload.length > 0 && payload[0] == 0x00;
        }

        public int statusCode() {
            return (payload != null && payload.length > 0) ? (payload[0] & 0xFF) : -1;
        }

        public String hex() { return GlassesProtocol.hex(payload); }
    }

    /**
     * 从累计缓冲区里切出所有完整帧，避免"半帧解析失败"和"两帧粘连只处理一帧"。
     * @return 完整帧列表；不完整的尾巴留在 buffer 里
     */
    public static List<Frame> drain(ByteArrayOutputStream buffer) {
        List<Frame> frames = new ArrayList<>();
        byte[] data = buffer.toByteArray();
        int off = 0;
        while (data.length - off >= 7) {
            if (data[off] != HEADER[0] || data[off + 1] != HEADER[1]) {
                // 丢字节对齐：向后找包头
                int next = -1;
                for (int i = off + 1; i < data.length - 1; i++) {
                    if (data[i] == HEADER[0] && data[i + 1] == HEADER[1]) { next = i; break; }
                }
                if (next < 0) { off = data.length - 1; break; }
                off = next;
                continue;
            }
            int len = (data[off + 5] & 0xFF) | ((data[off + 6] & 0xFF) << 8);
            int total = 7 + len;
            if (data.length - off < total) break;   // 半帧，等下一包

            Frame f = new Frame();
            f.seq = data[off + 2] & 0xFF;
            f.cmd = data[off + 3] & 0xFF;
            f.cmdType = data[off + 4] & 0xFF;
            f.payload = new byte[len];
            System.arraycopy(data, off + 7, f.payload, 0, len);
            frames.add(f);
            off += total;
        }
        buffer.reset();
        if (off < data.length) buffer.write(data, off, data.length - off);
        return frames;
    }

    public static final class Tlv {
        public int type;
        public byte[] value;
        public int intLE() {
            if (value == null || value.length == 0) return 0;
            int v = 0;
            for (int i = Math.min(value.length, 4) - 1; i >= 0; i--) v = (v << 8) | (value[i] & 0xFF);
            return v;
        }
        public long longLE() {
            if (value == null) return 0;
            long v = 0;
            for (int i = Math.min(value.length, 8) - 1; i >= 0; i--) v = (v << 8) | (value[i] & 0xFFL);
            return v;
        }
        public String str() {
            return value == null ? "" : new String(value, StandardCharsets.UTF_8);
        }
    }

    public static List<Tlv> parseTlv(byte[] payload) {
        List<Tlv> items = new ArrayList<>();
        if (payload == null) return items;
        int i = 0;
        while (i + 2 <= payload.length) {
            int type = payload[i] & 0xFF;
            int len = payload[i + 1] & 0xFF;
            if (i + 2 + len > payload.length) break;
            Tlv t = new Tlv();
            t.type = type;
            t.value = new byte[len];
            System.arraycopy(payload, i + 2, t.value, 0, len);
            items.add(t);
            i += 2 + len;
        }
        return items;
    }

    public static Tlv findTlv(byte[] payload, int type) {
        for (Tlv t : parseTlv(payload)) if (t.type == type) return t;
        return null;
    }

    public static String hex(byte[] data) {
        if (data == null) return "null";
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (byte b : data) sb.append(String.format(Locale.US, "%02X ", b));
        return sb.toString().trim();
    }
}