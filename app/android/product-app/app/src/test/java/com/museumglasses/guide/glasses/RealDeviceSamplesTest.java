package com.museumglasses.guide.glasses;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

/**
 * 全部用 2026-12-18 真机全量 logcat 中的原始数据（手机时区 UTC+8）。
 * 行号指《全量logcat原文.txt》。
 */
public class RealDeviceSamplesTest {

    private static final TimeZone TZ = TimeZone.getTimeZone("GMT+08:00");

    /** logcat 8838：上报 0x11 payload（44 字节）。 */
    private static final String SDP_REPORT_HEX =
            "11 2A C0 A8 1F 01 50 00 00 00 2F 66 69 6C 65 73 2F 00 00 00 00 00 00 00 00 00 00 00 00 "
            + "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00";

    /** logcat 10334：media.config 可见部分（日志行被截断，原文 1476 B 只印出前 36 个）。 */
    private static final String MEDIA_CONFIG_VISIBLE =
            "19700101080004672.jpg 19700101080001122.jpg 19700101080001119.jpg 19700101080001120.jpg "
            + "19700101080001113.jpg 19700101080001118.jpg 19700101080001110.jpg 19700101080001118.jpg "
            + "19700101080001119.jpg 19700101080001128.jpg 19700101080001115.jpg 19700101080001169.jpg "
            + "19700101080001109.jpg 19700101080001129.jpg 20250820192930000.jpg 19700101080001129.jpg "
            + "19700101080001140.jpg 19700101080001126.jpg 19700101080001136.jpg 19700101080001127.jpg "
            + "19700101080001140.jpg 19700101080001147.jpg 19700101080001142.jpg 19700101080001145.jpg "
            + "19700101080001141.jpg 19700101080001144.jpg 19700101080001124.jpg 19700101080001135.jpg "
            + "19700101080001142.jpg 19700101080001128.jpg 19700101080001139.jpg 19700101080001137.jpg "
            + "19700101080001149.jpg 19700101080001132.jpg 19700101080001137.jpg 19700101080001135.jpg";

    private static byte[] hex(String s) {
        String[] parts = s.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        return out;
    }

    /** 0x30 发出时刻：logcat 156，12-19 11:59:43.666。 */
    private static long captureAt() {
        Calendar c = Calendar.getInstance(TZ);
        c.clear();
        c.set(2026, Calendar.DECEMBER, 19, 11, 59, 43);
        c.set(Calendar.MILLISECOND, 666);
        return c.getTimeInMillis();
    }

    // ───────────── SDP ─────────────

    @Test public void sdpFromRealReport() {
        byte[] payload = hex(SDP_REPORT_HEX);
        assertEquals(44, payload.length);   // logcat 8836：RX cmd=0x11 type=3 len=44
        SdpInfo sdp = SdpInfo.fromReportPayload(payload);
        assertNotNull(sdp);
        assertEquals("192.168.31.1", sdp.host);
        assertEquals(80, sdp.port);
        assertEquals("/files/", sdp.path);
        assertEquals("http://192.168.31.1:80/files/media.config", sdp.url("media.config"));
    }

    @Test public void sdpRejectsPublicAddressAndBadPath() {
        byte[] pub = {8, 8, 8, 8, 0x50, 0x00, 0, 0, '/', 'f', '/', 0};
        assertNull(SdpInfo.parse(pub));
        byte[] traversal = {(byte) 192, (byte) 168, 31, 1, 0x50, 0x00, 0, 0, '/', '.', '.', '/', 0};
        assertNull(SdpInfo.parse(traversal));
        assertNull(SdpInfo.parse(new byte[]{1, 2, 3}));
    }

    @Test public void sdpWithoutPathDefaultsToFiles() {
        byte[] v = {10, 0, 0, 1, (byte) 0x90, 0x1F};   // 10.0.0.1:8080
        SdpInfo sdp = SdpInfo.parse(v);
        assertNotNull(sdp);
        assertEquals("10.0.0.1", sdp.host);
        assertEquals(8080, sdp.port);
        assertEquals("/files/", sdp.path);
    }

    @Test public void sdpReportSurvivesFrameDrain() {
        // 整帧：55 AA | seq=3 | 0x11 | type=3 | len=44 | payload，并故意拆成两段送入
        byte[] payload = hex(SDP_REPORT_HEX);
        byte[] frame = GlassesProtocol.frame(0x11, GlassesProtocol.TYPE_NOTIFY, payload, 3);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(frame, 0, 20);
        assertTrue(GlassesProtocol.drain(buf).isEmpty());          // 半帧不解析
        buf.write(frame, 20, frame.length - 20);
        List<GlassesProtocol.Frame> frames = GlassesProtocol.drain(buf);
        assertEquals(1, frames.size());
        GlassesProtocol.Frame f = frames.get(0);
        assertEquals(3, f.seq);
        assertEquals(0x11, f.cmd);
        assertTrue(f.isNotify());
        assertEquals("192.168.31.1", SdpInfo.fromReportPayload(f.payload).host);
    }

    // ───────────── media.config ─────────────

    @Test public void parsesNewlineAndSpaceSeparatedNamesAndDedups() {
        List<String> names = MediaConfig.parseNames(MEDIA_CONFIG_VISIBLE.replace(' ', '\n'));
        assertTrue(names.contains("20250820192930000.jpg"));
        assertEquals(names.size(), new java.util.HashSet<>(names).size());   // 原文里有重复名
        assertEquals(MediaConfig.parseNames(MEDIA_CONFIG_VISIBLE), names);
    }

    @Test public void selectsTonightsPhotoAndIgnoresHistoricalOnes() {
        List<String> names = new ArrayList<>(MediaConfig.parseNames(MEDIA_CONFIG_VISIBLE));
        names.add("20261219115943981.jpg");   // logcat 10347：实际下载的文件
        String picked = MediaConfig.selectCapturedPhoto(names, captureAt(), 5_000, 30_000, TZ);
        assertEquals("20261219115943981.jpg", picked);
    }

    @Test public void returnsNullInsteadOfFallingBackToAnOldPhoto() {
        // 只有历史文件（含 1970 和 2025）时，绝不返回"最新一张"
        List<String> names = MediaConfig.parseNames(MEDIA_CONFIG_VISIBLE);
        assertNull(MediaConfig.selectCapturedPhoto(names, captureAt(), 5_000, 30_000, TZ));
    }

    @Test public void picksClosestWhenTwoPhotosAreInWindow() {
        List<String> names = new ArrayList<>();
        names.add("20261219115940000.jpg");   // 早 3.7 s（另一位游客刚拍的）
        names.add("20261219115944100.jpg");   // 晚 0.4 s
        assertEquals("20261219115944100.jpg",
                MediaConfig.selectCapturedPhoto(names, captureAt(), 5_000, 30_000, TZ));
    }

    @Test public void rejectsUnsafeNames() {
        List<String> names = MediaConfig.parseNames("../etc/passwd\nok_1.jpg\n<script>.jpg\n/files/a.jpg");
        assertEquals(2, names.size());
        assertEquals("ok_1.jpg", names.get(0));
        assertEquals("a.jpg", names.get(1));
    }

    // ───────────── 热点账号 / 帧长 ─────────────

    @Test public void legacyApFrameIs26Bytes() {
        assertEquals(26, ApCredentials.LEGACY.frameLength());   // logcat 1073：TX cmd=0x37 len=26
        assertEquals(26, GlassesProtocol.setApAccount("AIAP", "12345678").length);
    }

    @Test public void generatedCredentialsFitInNegotiatedMtu() {
        ApCredentials c = ApCredentials.generate(new SecureRandom());
        assertTrue(c.ssid.matches("AIAP_[0-9A-F]{4}"));
        assertTrue(c.password.matches("[A-Za-z0-9]{12}"));
        assertEquals(35, c.frameLength());
        assertTrue(c.frameLength() <= 247 - 3);
        assertEquals(c.frameLength(), GlassesProtocol.setApAccount(c.ssid, c.password).length);
    }

    @Test public void realTxFrameLengthsMatch() {
        // logcat 125/156/600/1107/1830：0x2F len=29、0x30 len=7、0x36 len=8、0x39 len=8、0x10 len=9
        assertEquals(29, GlassesProtocol.setTime().length);
        assertEquals(7, GlassesProtocol.takePhoto().length);
        assertEquals(8, GlassesProtocol.wifiSwitch(true).length);
        assertEquals(8, GlassesProtocol.wifiMode(GlassesProtocol.WIFI_MODE_AP).length);
        assertEquals(9, GlassesProtocol.query(GlassesProtocol.INFO_WIFI_SWITCH).length);
    }
}
