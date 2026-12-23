package com.clj.blesample.glasses;

import java.util.List;
import java.util.Locale;

/** 把设备发来的帧翻译成中文，供测试记录使用。含义取自厂家协议 v1.2 的 0x10 / 0x11 表。 */
public final class GlassesReportText {

    private GlassesReportText() {}

    public static String describe(GlassesProtocol.Frame f) {
        String type = f.cmdType == GlassesProtocol.TYPE_REQ ? "请求"
                : f.cmdType == GlassesProtocol.TYPE_RESP ? "应答"
                : f.cmdType == GlassesProtocol.TYPE_NOTIFY ? "上报" : "类型" + f.cmdType;
        String head = String.format(Locale.US, "%s 0x%02X", type, f.cmd);
        if (f.cmd != GlassesProtocol.CMD_REPORT) return head;
        StringBuilder sb = new StringBuilder(head);
        for (GlassesProtocol.Tlv t : GlassesProtocol.parseTlv(f.payload)) {
            sb.append(String.format(Locale.US, " [%02X %s", t.type, reportName(t.type)));
            if (t.type == 0x0D) sb.append(' ').append(counts(t.value));
            else if (t.value.length == 1) sb.append('=').append(t.value[0] & 0xFF);
            sb.append(']');
        }
        return sb.toString();
    }

    static String reportName(int type) {
        switch (type) {
            case 0x01: return "电量";
            case 0x02: return "EQ";
            case 0x03: return "按键配置";
            case 0x04: return "音量";
            case 0x05: return "播放状态";
            case 0x06: return "工作模式";
            case 0x07: return "佩戴检测";
            case 0x08: return "降噪模式";
            case 0x0B: return "录像状态";
            case 0x0C: return "录音状态";
            case 0x0D: return "未同步文件数";
            case 0x0E: return "缩略图完成";
            case 0x0F: return "V821断电";
            case 0x10: return "热点就绪";
            case 0x11: return "文件服务地址";
            case 0x12: return "AP心跳";
            case 0x13: return "可取麦克风声音";
            case 0x14: return "直播错误";
            case 0x15: return "触发翻译";
            case 0x16: return "识图场景";
            default:   return "未知";
        }
    }

    /** 文件数 TLV：00 全部，01 图片，02 视频，03 音频。 */
    public static String counts(byte[] nested) {
        List<GlassesProtocol.Tlv> items = GlassesProtocol.parseTlv(nested);
        if (items.isEmpty()) return GlassesProtocol.hex(nested);
        StringBuilder sb = new StringBuilder();
        for (GlassesProtocol.Tlv t : items) {
            String n = t.type == 0 ? "全部" : t.type == 1 ? "图片" : t.type == 2 ? "视频"
                    : t.type == 3 ? "音频" : "类型" + t.type;
            if (sb.length() > 0) sb.append(' ');
            sb.append(n).append('=').append(t.longLE());
        }
        return sb.toString();
    }
}
