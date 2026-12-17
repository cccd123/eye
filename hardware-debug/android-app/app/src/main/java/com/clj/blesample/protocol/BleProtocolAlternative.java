package com.clj.blesample.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * BLE协议备用方法 - 提供不同格式的命令构建
 * 用于测试和排查协议兼容性问题
 */
public class BleProtocolAlternative {

    /**
     * 时间同步 - 格式1: +0800 (无冒号)
     */
    public static byte[] buildSetTimeCommand_Format1() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmssZ", Locale.getDefault());
        String timeStr = sdf.format(new Date());
        byte[] timeTLV = BleProtocol.buildTLV((byte) 0x01, timeStr.getBytes());
        return BleProtocol.buildCommand(BleProtocol.CMD_SET_TIME, BleProtocol.CMD_TYPE_REQUEST, timeTLV);
    }

    /**
     * 时间同步 - 格式2: +08:00 (有冒号)
     */
    public static byte[] buildSetTimeCommand_Format2() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmssXXX", Locale.getDefault());
        String timeStr = sdf.format(new Date());
        byte[] timeTLV = BleProtocol.buildTLV((byte) 0x01, timeStr.getBytes());
        return BleProtocol.buildCommand(BleProtocol.CMD_SET_TIME, BleProtocol.CMD_TYPE_REQUEST, timeTLV);
    }

    /**
     * 时间同步 - 格式3: 固定+08:00
     */
    public static byte[] buildSetTimeCommand_Format3() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.getDefault());
        String timeStr = sdf.format(new Date()) + "+08:00";
        byte[] timeTLV = BleProtocol.buildTLV((byte) 0x01, timeStr.getBytes());
        return BleProtocol.buildCommand(BleProtocol.CMD_SET_TIME, BleProtocol.CMD_TYPE_REQUEST, timeTLV);
    }

    /**
     * 停止录像 - 方案1: 只传操作类型
     */
    public static byte[] buildStopVideoCommand_V1() {
        byte[] opTLV = BleProtocol.buildTLV((byte) 0x01, (byte) 0x00);
        return BleProtocol.buildCommand(BleProtocol.CMD_RECORD_VIDEO, BleProtocol.CMD_TYPE_REQUEST, opTLV);
    }

    /**
     * 停止录像 - 方案2: 空payload
     */
    public static byte[] buildStopVideoCommand_V2() {
        return BleProtocol.buildCommand(BleProtocol.CMD_RECORD_VIDEO, BleProtocol.CMD_TYPE_REQUEST, null);
    }

    /**
     * 停止录像 - 方案3: 传操作类型+空分辨率
     */
    public static byte[] buildStopVideoCommand_V3() {
        ByteBuffer buffer = ByteBuffer.allocate(3);
        buffer.put((byte) 0x01); // Type
        buffer.put((byte) 0x01); // Length
        buffer.put((byte) 0x00); // Value: stop
        return BleProtocol.buildCommand(BleProtocol.CMD_RECORD_VIDEO, BleProtocol.CMD_TYPE_REQUEST, buffer.array());
    }

    /**
     * AI识图 - 方案1: 不传分辨率
     */
    public static byte[] buildAIPhotoCommand_V1() {
        return BleProtocol.buildCommand(BleProtocol.CMD_AI_PHOTO, BleProtocol.CMD_TYPE_REQUEST, null);
    }

    /**
     * AI识图 - 方案2: 640x360
     */
    public static byte[] buildAIPhotoCommand_V2() {
        return BleProtocol.buildAIPhotoCommand(640, 360);
    }

    /**
     * AI识图 - 方案3: 1280x720
     */
    public static byte[] buildAIPhotoCommand_V3() {
        return BleProtocol.buildAIPhotoCommand(1280, 720);
    }

    /**
     * AI识图 - 方案4: 1920x1080
     */
    public static byte[] buildAIPhotoCommand_V4() {
        return BleProtocol.buildAIPhotoCommand(1920, 1080);
    }

    /**
     * 测试所有时间格式
     */
    public static void testTimeFormats() {
        android.util.Log.d("BleProtocolAlt", "=== 测试时间格式 ===");

        android.util.Log.d("BleProtocolAlt", "\n格式1 (Z): " +
            BleProtocol.bytesToHex(buildSetTimeCommand_Format1()));

        android.util.Log.d("BleProtocolAlt", "\n格式2 (XXX): " +
            BleProtocol.bytesToHex(buildSetTimeCommand_Format2()));

        android.util.Log.d("BleProtocolAlt", "\n格式3 (固定+08:00): " +
            BleProtocol.bytesToHex(buildSetTimeCommand_Format3()));
    }

    /**
     * 测试所有停止录像方案
     */
    public static void testStopVideoCommands() {
        android.util.Log.d("BleProtocolAlt", "=== 测试停止录像命令 ===");

        android.util.Log.d("BleProtocolAlt", "\n方案1 (只传操作): " +
            BleProtocol.bytesToHex(buildStopVideoCommand_V1()));

        android.util.Log.d("BleProtocolAlt", "\n方案2 (空payload): " +
            BleProtocol.bytesToHex(buildStopVideoCommand_V2()));

        android.util.Log.d("BleProtocolAlt", "\n方案3 (手动构建): " +
            BleProtocol.bytesToHex(buildStopVideoCommand_V3()));
    }

    /**
     * 测试所有AI识图方案
     */
    public static void testAIPhotoCommands() {
        android.util.Log.d("BleProtocolAlt", "=== 测试AI识图命令 ===");

        android.util.Log.d("BleProtocolAlt", "\n方案1 (无参数): " +
            BleProtocol.bytesToHex(buildAIPhotoCommand_V1()));

        android.util.Log.d("BleProtocolAlt", "\n方案2 (640x360): " +
            BleProtocol.bytesToHex(buildAIPhotoCommand_V2()));

        android.util.Log.d("BleProtocolAlt", "\n方案3 (1280x720): " +
            BleProtocol.bytesToHex(buildAIPhotoCommand_V3()));

        android.util.Log.d("BleProtocolAlt", "\n方案4 (1920x1080): " +
            BleProtocol.bytesToHex(buildAIPhotoCommand_V4()));
    }
}
