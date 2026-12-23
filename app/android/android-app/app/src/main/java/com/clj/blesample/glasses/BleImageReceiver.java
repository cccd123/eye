package com.clj.blesample.glasses;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Locale;

/**
 * FFF3 图片数据通道的收包与组包（厂家协议 v1.2「文件数据传输部分」）。
 *
 *   设备 → App：A0 | 包序(2) | 数据 | 校验和      中间包，不需要回复
 *   设备 → App：A1 | 包序(2) | 数据 | 校验和      最后一包，需要回复
 *   App → 设备：A1 | 结果(1) | 校验和             0 成功，1 失败，2 强制终止
 *
 * 文档没写清的地方（包序从 0 还是 1 开始、大小端、校验和是否含命令字节）按实际数据判断，
 * 并写进 {@link #report()}，供真机确认。纯 Java，可做 JVM 单测。非线程安全，由调用方加锁。
 */
public final class BleImageReceiver {

    public static final int CMD_DATA = 0xA0;
    public static final int CMD_LAST = 0xA1;
    public static final int ACK_OK = 0;
    public static final int ACK_FAIL = 1;
    public static final int ACK_ABORT = 2;

    /** 小图上限，防止异常数据占满内存。 */
    static final int MAX_BYTES = 4 * 1024 * 1024;

    public enum Step { IGNORED, MORE, COMPLETE }

    private final ByteArrayOutputStream body = new ByteArrayOutputStream(64 * 1024);
    private int packets;
    private int gaps;
    private int duplicates;
    private int badWithCmd;      // 按「含命令字节」计算不符的包数（文档写法）
    private int badWithoutCmd;   // 按「不含命令字节」计算不符的包数
    private int firstSeq = -1;
    private int lastSeq = -1;
    private Boolean bigEndian;   // null = 还不能判断
    private boolean overflow;
    private int maxPacket;

    public void reset() {
        body.reset();
        packets = gaps = duplicates = badWithCmd = badWithoutCmd = maxPacket = 0;
        firstSeq = lastSeq = -1;
        bigEndian = null;
        overflow = false;
    }

    public Step accept(byte[] p) {
        if (p == null || p.length < 4) return Step.IGNORED;
        int cmd = p[0] & 0xFF;
        if (cmd != CMD_DATA && cmd != CMD_LAST) return Step.IGNORED;

        int le = (p[1] & 0xFF) | ((p[2] & 0xFF) << 8);
        int be = ((p[1] & 0xFF) << 8) | (p[2] & 0xFF);
        if (packets > 0 && isRestart(le, be)) reset();   // 设备从头重发

        int seq;
        if (packets == 0) {
            if (le == be) seq = le;                       // 00 00，等下一包再判断大小端
            else {
                bigEndian = le > 1 && be <= 1;
                seq = bigEndian ? be : le;
            }
            firstSeq = seq;
            if (seq > 1) gaps++;                          // 开头就丢了包
        } else {
            if (bigEndian == null && le != be) bigEndian = be == lastSeq + 1 && le != lastSeq + 1;
            seq = Boolean.TRUE.equals(bigEndian) ? be : le;
            if (seq == lastSeq) {
                duplicates++;
                return cmd == CMD_LAST ? Step.COMPLETE : Step.MORE;
            }
            if (seq != ((lastSeq + 1) & 0xFFFF)) gaps++;
        }
        lastSeq = seq;
        packets++;
        maxPacket = Math.max(maxPacket, p.length);

        int sum = 0;
        for (int i = 0; i < p.length - 1; i++) sum += p[i] & 0xFF;
        int got = p[p.length - 1] & 0xFF;
        if ((sum & 0xFF) != got) badWithCmd++;
        if (((sum - cmd) & 0xFF) != got) badWithoutCmd++;

        int n = p.length - 4;
        if (body.size() + n > MAX_BYTES) overflow = true;
        else body.write(p, 3, n);
        return cmd == CMD_LAST ? Step.COMPLETE : Step.MORE;
    }

    private boolean isRestart(int le, int be) {
        if (packets < 2 || lastSeq == 0xFFFF) return false;
        return (Boolean.TRUE.equals(bigEndian) ? be : le) == firstSeq && lastSeq != firstSeq;
    }

    public int packets() { return packets; }
    public int size() { return body.size(); }
    public byte[] raw() { return body.toByteArray(); }

    /** 校验和是否可接受：按任一种算法全部相符，或两种都全不符（说明算法与文档不同，改看 JPEG 本身）。 */
    private boolean checksumOk() {
        return badWithCmd == 0 || badWithoutCmd == 0
                || (badWithCmd == packets && badWithoutCmd == packets);
    }

    public boolean isGood() {
        return packets > 0 && gaps == 0 && !overflow && checksumOk() && jpeg() != null;
    }

    /** 取出 JPEG：允许前面有少量头部、末尾有填充；不是完整 JPEG 返回 null。 */
    public byte[] jpeg() {
        byte[] b = body.toByteArray();
        int start = -1;
        for (int i = 0; i + 2 < Math.min(b.length, 256); i++) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD8 && (b[i + 2] & 0xFF) == 0xFF) {
                start = i;
                break;
            }
        }
        if (start < 0) return null;
        for (int i = b.length - 2; i > start + 2 && i >= b.length - 2048; i--) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD9) return Arrays.copyOfRange(b, start, i + 2);
        }
        return null;
    }

    public static byte[] ack(int result) {
        return new byte[]{(byte) CMD_LAST, (byte) result, (byte) (CMD_LAST + result)};
    }

    /** 一行诊断结果，直接写进测试记录。 */
    public String report() {
        String order = bigEndian == null ? "未知" : bigEndian ? "大端" : "小端";
        String checksum = packets == 0 ? "无数据"
                : badWithCmd == 0 ? "正确"
                : badWithoutCmd == 0 ? "正确（不含命令字节）"
                : badWithCmd == packets && badWithoutCmd == packets ? "算法与文档不同"
                : "错误 " + badWithCmd + " 包";
        return String.format(Locale.US,
                "包数=%d 字节=%d 最大包=%d 首包序=%d 末包序=%d 包序=%s 断序=%d 重复=%d 校验=%s JPEG=%s%s",
                packets, body.size(), maxPacket, firstSeq, lastSeq, order, gaps, duplicates, checksum,
                jpeg() != null ? "完整" : "不完整", overflow ? " 超过上限" : "");
    }
}
