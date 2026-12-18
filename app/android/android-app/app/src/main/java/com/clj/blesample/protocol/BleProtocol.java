package com.clj.blesample.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import android.util.Log;
import java.nio.charset.StandardCharsets;

public class BleProtocol {
    private static final String TAG = "AIGlassesActivity";//"Protocal";
    public static final byte[] HEADER = {0x55, (byte) 0xAA};

    public static final byte CMD_TYPE_REQUEST = 0x01;
    public static final byte CMD_TYPE_RESPONSE = 0x02;
    public static final byte CMD_TYPE_NOTIFY = 0x03;

    public static final byte CMD_GET_DEVICE_INFO = 0x10;
    public static final byte CMD_DEVICE_REPORT = 0x11;
    public static final byte CMD_FILE_TRANSFER = 0x12;

    public static final byte CMD_SET_TIME = 0x2F;
    public static final byte CMD_TAKE_PHOTO = 0x30;
    public static final byte CMD_RECORD_VIDEO = 0x31;
    public static final byte CMD_RECORD_AUDIO = 0x32;
    public static final byte CMD_AI_PHOTO = 0x33;

    public static final byte CMD_WIFI_SWITCH      = 0x36;
    public static final byte CMD_SET_AP_ACCOUNT   = 0x37;  // 设置AP账号（SSID/PWD）
    public static final byte CMD_SWITCH_WIFI_MODE = 0x39;

    public static final byte CMD_FILE_DATA = (byte) 0xA0;
    public static final byte CMD_FILE_DATA_LAST = (byte) 0xA1;

    public static final byte WIFI_MODE_AP  = 0x00;  // 传输AP模式（文件下载）
    public static final byte WIFI_MODE_STA = 0x01;

    private static byte currentSeqNum = 0;

    public static byte getNextSeqNum() {
        currentSeqNum = (byte) ((currentSeqNum + 1) & 0xFF);
        return currentSeqNum;
    }
    public static String bufferToHex(ByteBuffer buffer) {
        return bytesToHex(buffer.array());
    }
    public static byte[] buildCommand(byte cmd, byte cmdType, byte[] payload) {
        int payloadLen = (payload == null) ? 0 : payload.length;

        ByteBuffer buffer = ByteBuffer.allocate(7 + payloadLen);
        buffer.order(ByteOrder.LITTLE_ENDIAN);

        buffer.put(HEADER[0]);
        buffer.put(HEADER[1]);
        buffer.put(getNextSeqNum());
        buffer.put(cmd);
        buffer.put(cmdType);
        buffer.putShort((short) payloadLen);

        if (payload != null && payloadLen > 0) {
            buffer.put(payload);
        }
        Log.d(TAG, "buildCommand(Hex): " + bufferToHex(buffer));
        return buffer.array();
    }

    public static byte[] buildTLV(byte type, byte[] value) {
        int valueLen = (value == null) ? 0 : value.length;
        ByteBuffer buffer = ByteBuffer.allocate(2 + valueLen);
        buffer.put(type);
        buffer.put((byte) valueLen);
        if (value != null && valueLen > 0) {
            buffer.put(value);
        }
        Log.d(TAG, "buildTLV 输出buffer(Hex): " + bufferToHex(buffer));
        return buffer.array();
    }

    public static byte[] buildTLV(byte type, byte value) {
        return new byte[]{type, 0x01, value};
    }

    public static byte[] buildTLV(byte type, int value) {
        ByteBuffer buffer = ByteBuffer.allocate(6);
        buffer.put(type);
        buffer.put((byte) 4);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(value);
        return buffer.array();
    }

    public static byte[] combineTLVs(byte[]... tlvs) {
        int totalLen = 0;
        for (byte[] tlv : tlvs) {
            if (tlv != null) {
                totalLen += tlv.length;
            }
        }

        ByteBuffer buffer = ByteBuffer.allocate(totalLen);
        for (byte[] tlv : tlvs) {
            if (tlv != null) {
                buffer.put(tlv);
            }
        }
        return buffer.array();
    }
    public static byte[] buildSetTimeCommand() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmssZ", Locale.getDefault());
        String timeStr = sdf.format(new Date());
        byte[] timeBytes = timeStr.getBytes(StandardCharsets.UTF_8);
        byte[] timeTLV = buildTLV((byte) 0x01, timeBytes);//buildTLV((byte) 0x01, timeStr.getBytes());
        Log.d(TAG,timeStr);
        return buildCommand(CMD_SET_TIME, CMD_TYPE_REQUEST, timeTLV);
    }

    public static byte[] buildTakePhotoCommand(int thumbnailWidth, int thumbnailHeight) {
        if (thumbnailWidth > 0 && thumbnailHeight > 0) {
            byte[] widthTLV = buildTLV((byte) 0x01, thumbnailWidth);
            byte[] heightTLV = buildTLV((byte) 0x02, thumbnailHeight);
            byte[] payload = combineTLVs(widthTLV, heightTLV);
            return buildCommand(CMD_TAKE_PHOTO, CMD_TYPE_REQUEST, payload);
        } else {
            return buildCommand(CMD_TAKE_PHOTO, CMD_TYPE_REQUEST, null);
        }
    }

    public static byte[] buildRecordVideoCommand(boolean start, int duration, int thumbnailWidth, int thumbnailHeight) {
        List<byte[]> tlvList = new ArrayList<>();

        byte[] opTLV = buildTLV((byte) 0x01, start ? (byte) 0x01 : (byte) 0x00);
        tlvList.add(opTLV);

        if (duration > 0) {
            byte[] durationTLV = buildTLV((byte) 0x02, duration);
            tlvList.add(durationTLV);
        }

        if (thumbnailWidth > 0 && thumbnailHeight > 0) {
            byte[] widthTLV = buildTLV((byte) 0x03, thumbnailWidth);
            byte[] heightTLV = buildTLV((byte) 0x04, thumbnailHeight);
            tlvList.add(widthTLV);
            tlvList.add(heightTLV);
        }

        byte[] payload = combineTLVs(tlvList.toArray(new byte[0][]));
        return buildCommand(CMD_RECORD_VIDEO, CMD_TYPE_REQUEST, payload);
    }

    public static byte[] buildAIPhotoCommand(int width, int height) {
        if (width > 0 && height > 0) {
            byte[] widthTLV = buildTLV((byte) 0x01, width);
            byte[] heightTLV = buildTLV((byte) 0x02, height);
            byte[] payload = combineTLVs(widthTLV, heightTLV);
            return buildCommand(CMD_AI_PHOTO, CMD_TYPE_REQUEST, payload);
        } else {
            return buildCommand(CMD_AI_PHOTO, CMD_TYPE_REQUEST, null);
        }
    }

    public static byte[] buildGetDeviceInfoCommand(byte... infoTypes) {
        List<byte[]> tlvList = new ArrayList<>();
        for (byte type : infoTypes) {
            tlvList.add(new byte[]{type, 0x00});
        }
        byte[] payload = combineTLVs(tlvList.toArray(new byte[0][]));
        return buildCommand(CMD_GET_DEVICE_INFO, CMD_TYPE_REQUEST, payload);
    }

    public static byte[] buildGetVersionCommand() {
        byte[] tlv = new byte[]{0x20, 0x00};
        return buildCommand(CMD_GET_DEVICE_INFO, CMD_TYPE_REQUEST, tlv);
    }

    // 查询 AP 账号（SSID/PWD），0x10 指令 TLV type=0x14
    public static byte[] buildQueryApAccountCommand() {
        return buildCommand(CMD_GET_DEVICE_INFO, CMD_TYPE_REQUEST, new byte[]{0x14, 0x00});
    }

    // 切换 WiFi 模式：WIFI_MODE_AP(0x00) / WIFI_MODE_STA(0x01)
    public static byte[] buildSwitchWifiModeCommand(byte mode) {
        return buildCommand(CMD_SWITCH_WIFI_MODE, CMD_TYPE_REQUEST, new byte[]{mode});
    }

    /**
     * 0x37 设置 AP 账号（SSID + 密码），immediate=0x00 立即生效。
     * 协议要求先切换AP模式(0x39)成功后再调用此命令。
     */
    public static byte[] buildSetApAccountCommand(String ssid, String password) {
        byte[] ssidBytes = ssid.getBytes(StandardCharsets.UTF_8);
        byte[] pwdBytes  = password.getBytes(StandardCharsets.UTF_8);
        byte[] tlvSsid = buildTLV((byte) 0x01, ssidBytes);
        byte[] tlvPwd  = buildTLV((byte) 0x02, pwdBytes);
        byte[] tlvImm  = buildTLV((byte) 0x03, (byte) 0x00);  // 立即生效
        return buildCommand(CMD_SET_AP_ACCOUNT, CMD_TYPE_REQUEST,
                combineTLVs(tlvSsid, tlvPwd, tlvImm));
    }

    // WiFi 开关：enable=true 开启，false 关闭
    public static byte[] buildWifiSwitchCommand(boolean enable) {
        return buildCommand(CMD_WIFI_SWITCH, CMD_TYPE_REQUEST,
                new byte[]{enable ? (byte) 0x01 : (byte) 0x00});
    }

    public static byte[] buildGetFileCountCommand() {
        byte[] tlv = new byte[]{0x17, 0x00};
        return buildCommand(CMD_GET_DEVICE_INFO, CMD_TYPE_REQUEST, tlv);
    }

    // 构建文件传输请求：通知设备开始传输指定文件（0x12指令）
    public static byte[] buildFileTransferCommand(String fileName) {
        if (fileName != null && !fileName.isEmpty()) {
            byte[] nameBytes = fileName.getBytes(StandardCharsets.UTF_8);
            byte[] tlv = buildTLV((byte) 0x01, nameBytes);
            return buildCommand(CMD_FILE_TRANSFER, CMD_TYPE_REQUEST, tlv);
        }
        return buildCommand(CMD_FILE_TRANSFER, CMD_TYPE_REQUEST, null);
    }

    // 构建文件传输ACK（0xA1回复）：含正确校验和
    public static byte[] buildFileAck(byte status) {
        // 协议：0xA1 + status(1byte) + checksum
        byte checksum = (byte) (((0xA1 & 0xFF) + (status & 0xFF)) & 0xFF);
        return new byte[]{(byte) 0xA1, status, checksum};
    }

    public static byte calculateChecksum(byte[] data, int offset, int length) {
        int sum = 0;
        for (int i = offset; i < offset + length; i++) {
            sum += (data[i] & 0xFF);
        }
        return (byte) (sum & 0xFF);
    }

    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02X ", b));
        }
        return sb.toString().trim();
    }

    public static class BleResponse {
        public byte seqNum;
        public byte cmd;
        public byte cmdType;
        public int payloadLength;
        public byte[] payload;

        public boolean isSuccess() {
            if (payload != null && payload.length > 0) {
                return payload[0] == 0x00;
            }
            return false;
        }
    }

    public static BleResponse parseResponse(byte[] data) {
        if (data == null || data.length < 7) {
            return null;
        }

        if (data[0] != HEADER[0] || data[1] != HEADER[1]) {
            return null;
        }

        BleResponse response = new BleResponse();
        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.order(ByteOrder.LITTLE_ENDIAN);

        buffer.get();
        buffer.get();
        response.seqNum = buffer.get();
        response.cmd = buffer.get();
        response.cmdType = buffer.get();
        response.payloadLength = buffer.getShort() & 0xFFFF;

        if (response.payloadLength > 0 && data.length >= 7 + response.payloadLength) {
            response.payload = new byte[response.payloadLength];
            buffer.get(response.payload);
        }

        return response;
    }

    public static class TLVItem {
        public byte type;
        public int length;
        public byte[] value;
    }

    public static List<TLVItem> parseTLV(byte[] data) {
        List<TLVItem> items = new ArrayList<>();
        if (data == null || data.length < 2) {
            return items;
        }

        int offset = 0;
        while (offset + 2 <= data.length) {
            TLVItem item = new TLVItem();
            item.type = data[offset];
            item.length = data[offset + 1] & 0xFF;
            offset += 2;

            if (offset + item.length <= data.length) {
                item.value = new byte[item.length];
                System.arraycopy(data, offset, item.value, 0, item.length);
                offset += item.length;
                items.add(item);
            } else {
                break;
            }
        }

        return items;
    }

    public static String parseVersionFromTLV(byte[] payload) {
        List<TLVItem> items = parseTLV(payload);
        StringBuilder sb = new StringBuilder();

        for (TLVItem item : items) {
            if (item.type == 0x00) {
                sb.append("支持OTA: ").append(item.value[0] == 0x01 ? "是" : "否").append("\n");
            } else if (item.type == 0x01) {
                sb.append("支持蓝牙OTA: ").append(item.value[0] == 0x01 ? "是" : "否").append("\n");
            } else if (item.type == 0x02) {
                sb.append("支持WIFI OTA: ").append(item.value[0] == 0x01 ? "是" : "否").append("\n");
            } else if (item.type == 0x03) {
                String btVersion = new String(item.value);
                sb.append("蓝牙芯片版本: ").append(btVersion).append("\n");
            } else if (item.type == 0x04) {
                String wifiVersion = new String(item.value);
                sb.append("WIFI芯片版本: ").append(wifiVersion).append("\n");
            }
        }

        return sb.toString();
    }
}
