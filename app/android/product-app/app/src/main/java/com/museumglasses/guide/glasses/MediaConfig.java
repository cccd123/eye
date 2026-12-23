package com.museumglasses.guide.glasses;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * /files/media.config 的解析与"本次照片"选取。
 *
 * 实测（2026-12-18）：media.config 是按行分隔的文件名列表，1476 B；其中大量
 * 19700101080xxxxx.jpg（设备时钟未同步时拍的），也有 20250820192930000.jpg 这类历史文件。
 * 照片文件名 = 设备本地时间 yyyyMMddHHmmssSSS（0x2F 刚同步过时钟），
 * 本次照片 20261219115943981.jpg 与 0x30 发出时刻（11:59:43.666）只差 0.3 s。
 *
 * 选取规则：只接受时间戳落在 [T - before, T + after] 内的照片，取离 T 最近的一张；
 * 窗口内没有就返回 null（绝不退回"最新一张"，避免拿到上一位游客的照片）。
 * 纯 Java，可做 JVM 单测。
 */
public final class MediaConfig {

    private static final Pattern PHOTO = Pattern.compile("^[0-9]{17}\\.(jpg|jpeg)$", Pattern.CASE_INSENSITIVE);
    /** 只认媒体文件（照片、录音）和录像目录 video-<时间戳>，其余一律丢弃。 */
    private static final Pattern SAFE_NAME = Pattern.compile(
            "^([A-Za-z0-9_-]{1,64}\\.(jpg|jpeg|png|opus|wav|mp3|m4a|mp4)|video-[0-9]{1,20})$",
            Pattern.CASE_INSENSITIVE);

    private MediaConfig() {}

    /** 按空白（换行/空格）切分，去重，只保留安全的文件名（不含路径）。 */
    public static List<String> parseNames(String body) {
        List<String> out = new ArrayList<>();
        if (body == null) return out;
        String text = body.startsWith("\ufeff") ? body.substring(1) : body;
        Set<String> seen = new LinkedHashSet<>();
        for (String token : text.split("\\s+")) {
            String t = token.trim();
            if (t.contains("..")) continue;
            int slash = t.lastIndexOf('/');
            if (slash >= 0) t = t.substring(slash + 1);
            if (!t.isEmpty() && SAFE_NAME.matcher(t).matches() && seen.add(t)) out.add(t);
        }
        return out;
    }

    /** 照片文件名 → 毫秒时间戳（按手机当前时区解析）；不是照片或无法解析返回 -1。 */
    public static long photoTimeMillis(String name, TimeZone tz) {
        if (name == null || !PHOTO.matcher(name).matches()) return -1;
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmssSSS", Locale.US);
        f.setLenient(false);
        f.setTimeZone(tz);
        ParsePosition pos = new ParsePosition(0);
        Date d = f.parse(name.substring(0, 17), pos);
        if (d == null || pos.getIndex() != 17) return -1;
        return d.getTime();
    }

    /**
     * @param captureAtMillis 发出 0x30 时的手机时间
     * @return 本次照片的文件名；窗口内没有返回 null
     */
    public static String selectCapturedPhoto(List<String> names, long captureAtMillis,
                                             long beforeMs, long afterMs, TimeZone tz) {
        String best = null;
        long bestDist = Long.MAX_VALUE;
        for (String n : names) {
            long t = photoTimeMillis(n, tz);
            if (t < 0) continue;
            long delta = t - captureAtMillis;
            if (delta < -beforeMs || delta > afterMs) continue;
            long dist = Math.abs(delta);
            if (dist < bestDist) {
                bestDist = dist;
                best = n;
            }
        }
        return best;
    }
}
