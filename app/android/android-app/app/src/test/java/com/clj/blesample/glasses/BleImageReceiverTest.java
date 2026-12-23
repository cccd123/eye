package com.clj.blesample.glasses;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class BleImageReceiverTest {

    static byte[] jpeg(int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte) (i * 31 % 251);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        b[size - 2] = (byte) 0xFF; b[size - 1] = (byte) 0xD9;
        return b;
    }

    static List<byte[]> split(byte[] data, int chunk, int firstSeq, boolean bigEndian, boolean sumCmd) {
        List<byte[]> out = new ArrayList<>();
        int seq = firstSeq;
        for (int off = 0; off < data.length; off += chunk, seq++) {
            int n = Math.min(chunk, data.length - off);
            byte[] p = new byte[n + 4];
            p[0] = (byte) (off + n >= data.length ? 0xA1 : 0xA0);
            p[bigEndian ? 2 : 1] = (byte) seq;
            p[bigEndian ? 1 : 2] = (byte) (seq >> 8);
            System.arraycopy(data, off, p, 3, n);
            int sum = 0;
            for (int i = sumCmd ? 0 : 1; i < p.length - 1; i++) sum += p[i] & 0xFF;
            p[p.length - 1] = (byte) sum;
            out.add(p);
        }
        return out;
    }

    private static BleImageReceiver.Step feed(BleImageReceiver r, List<byte[]> packets) {
        BleImageReceiver.Step last = BleImageReceiver.Step.IGNORED;
        for (byte[] p : packets) last = r.accept(p);
        return last;
    }

    @Test public void acceptsEverySequenceAndChecksumVariant() {
        byte[] img = jpeg(70_000);   // 超过 256 包，覆盖包序进位
        for (int first = 0; first <= 1; first++)
            for (boolean be : new boolean[]{false, true})
                for (boolean cmd : new boolean[]{false, true}) {
                    BleImageReceiver r = new BleImageReceiver();
                    assertEquals(BleImageReceiver.Step.COMPLETE, feed(r, split(img, 240, first, be, cmd)));
                    assertTrue(r.report(), r.isGood());
                    assertArrayEquals(img, r.jpeg());
                }
    }

    @Test public void rejectsMissingAndCorruptPackets() {
        List<byte[]> p = split(jpeg(5000), 240, 1, false, true);
        p.remove(5);
        BleImageReceiver r = new BleImageReceiver();
        feed(r, p);
        assertFalse(r.isGood());

        p = split(jpeg(5000), 240, 1, false, true);
        p.get(4)[10] ^= 0x55;
        r = new BleImageReceiver();
        feed(r, p);
        assertFalse(r.isGood());

        p = split(jpeg(5000), 240, 1, false, true);
        p.remove(0);
        r = new BleImageReceiver();
        feed(r, p);
        assertFalse(r.isGood());
    }

    @Test public void restartsWhenDeviceResendsFromFirstPacket() {
        byte[] img = jpeg(5000);
        List<byte[]> p = split(img, 240, 1, false, true);
        BleImageReceiver r = new BleImageReceiver();
        feed(r, p.subList(0, 8));
        assertEquals(BleImageReceiver.Step.COMPLETE, feed(r, p));
        assertTrue(r.report(), r.isGood());
        assertArrayEquals(img, r.jpeg());
    }

    @Test public void trimsPaddingAndIgnoresUnknownPackets() {
        byte[] img = jpeg(3000);
        BleImageReceiver r = new BleImageReceiver();
        assertEquals(BleImageReceiver.Step.IGNORED, r.accept(new byte[]{0x55, (byte) 0xAA, 1, 2, 3}));
        feed(r, split(Arrays.copyOf(img, 3100), 240, 0, false, true));
        assertTrue(r.isGood());
        assertArrayEquals(img, r.jpeg());
    }

    @Test public void ackMatchesProtocol() {
        assertArrayEquals(new byte[]{(byte) 0xA1, 0x00, (byte) 0xA1}, BleImageReceiver.ack(0));
        assertArrayEquals(new byte[]{(byte) 0xA1, 0x01, (byte) 0xA2}, BleImageReceiver.ack(1));
    }

    @Test public void describesFileCountReport() {
        byte[] nested = GlassesProtocol.concat(GlassesProtocol.tlvU32(0, 7), GlassesProtocol.tlvU32(1, 5));
        GlassesProtocol.Frame f = new GlassesProtocol.Frame();
        f.cmd = 0x11;
        f.cmdType = GlassesProtocol.TYPE_NOTIFY;
        f.payload = GlassesProtocol.tlv(0x0D, nested);
        assertEquals("上报 0x11 [0D 未同步文件数 全部=7 图片=5]", GlassesReportText.describe(f));
    }

    @Test public void buildsAiPhotoFrames() {
        assertEquals("01 02 80 02 02 02 E0 01", payload(GlassesProtocol.aiPhoto(640, 480, 2)));
        assertEquals("01 04 80 02 00 00 02 04 E0 01 00 00", payload(GlassesProtocol.aiPhoto(640, 480, 4)));
    }

    private static String payload(byte[] frame) {
        return GlassesProtocol.hex(Arrays.copyOfRange(frame, 7, frame.length));
    }
}
