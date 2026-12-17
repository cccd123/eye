import com.clj.blesample.glasses.GlassesProtocol;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public class ProtocolCheck {
    private static int checks;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) {
        GlassesProtocol.resetSeq();
        check(GlassesProtocol.nextSeq() == 1, "first sequence");
        for (int i = 0; i < 254; i++) GlassesProtocol.nextSeq();
        check(GlassesProtocol.nextSeq() == 0, "sequence wraps at 256");
        byte[] photo = GlassesProtocol.takePhoto();
        check(Arrays.equals(photo, new byte[]{0x55, (byte) 0xaa, 1, 0x30, 1, 0, 0}), "photo exact bytes");
        byte[] ap = GlassesProtocol.setApAccount("AIAP", "12345678");
        check(ap.length == 26, "AP frame is 26 bytes");
        check((ap[5] & 255) == 19 && ap[6] == 0, "payload length is little endian");
        byte[] tlvs = Arrays.copyOfRange(ap, 7, ap.length);
        check("AIAP".equals(GlassesProtocol.findTlv(tlvs, 1).str()), "AP SSID TLV");
        check(GlassesProtocol.findTlv(tlvs, 3).intLE() == 0, "AP immediate mode");
        check(Arrays.equals(GlassesProtocol.tlvU16(1, 640), new byte[]{1, 2, (byte) 0x80, 2}), "U16 TLV");
        check(Arrays.equals(GlassesProtocol.tlvU32(2, 0x12345678), new byte[]{2, 4, 0x78, 0x56, 0x34, 0x12}), "U32 TLV");
        byte[] time = GlassesProtocol.setTime();
        String timestamp = new String(time, 9, time.length - 9, StandardCharsets.US_ASCII);
        check(timestamp.matches("[0-9]{8}T[0-9]{6}[+-][0-9]{4}"), "time includes real timezone");
        check(time.length == 29, "time requires negotiated MTU");
        byte[] response = GlassesProtocol.frame(0x30, 2, new byte[]{0}, 7);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        buffer.write(response, 0, 5);
        check(GlassesProtocol.drain(buffer).isEmpty() && buffer.size() == 5, "partial frame retained");
        buffer.write(response, 5, response.length - 5);
        List<GlassesProtocol.Frame> frames = GlassesProtocol.drain(buffer);
        check(frames.size() == 1 && buffer.size() == 0, "partial frame reassembled");
        check(frames.get(0).seq == 7 && frames.get(0).cmd == 0x30 && frames.get(0).success(), "response fields and success");
        byte[] notify = GlassesProtocol.frame(0x11, 3, GlassesProtocol.tlv(0x10, 1), 8);
        byte[] joined = GlassesProtocol.concat(response, notify);
        buffer.write(joined, 0, joined.length);
        frames = GlassesProtocol.drain(buffer);
        check(frames.size() == 2 && frames.get(1).isNotify(), "coalesced response and notify");
        buffer.write(new byte[]{1, 2, 3}, 0, 3);
        buffer.write(response, 0, response.length);
        check(GlassesProtocol.drain(buffer).size() == 1, "noise before header");
        byte[] failure = GlassesProtocol.frame(0x30, 2, new byte[]{1}, 9);
        buffer.write(failure, 0, failure.length);
        check(!GlassesProtocol.drain(buffer).get(0).success(), "device failure not success");
        check(GlassesProtocol.parseTlv(new byte[]{1, 4, 1}).isEmpty(), "truncated TLV discarded");
        byte[] stopVideo = GlassesProtocol.recordVideo(false, 0, 0, 0);
        check(Arrays.equals(Arrays.copyOfRange(stopVideo, 7, stopVideo.length), new byte[]{1, 1, 0}), "video stop bytes");
        byte[] stopAudio = GlassesProtocol.recordAudio(false, 0);
        check(Arrays.equals(Arrays.copyOfRange(stopAudio, 7, stopAudio.length), new byte[]{1, 1, 0}), "audio stop bytes");
        System.out.println(checks + "/" + checks + " Java protocol checks passed");
    }
}
