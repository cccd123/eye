package com.clj.blesample.protocol;

import android.util.Log;

public class BleProtocolTest {
    private static final String TAG = "BleProtocolTest";

    public static void testAllCommands() {
        Log.d(TAG, "===== 开始测试BLE协议命令 =====");

        testGetVersionCommand();
        testSetTimeCommand();
        testTakePhotoCommand();
        testStartVideoCommand();
        testStopVideoCommand();
        testAIPhotoCommand();

        Log.d(TAG, "===== 测试完成 =====");
    }

    private static void testGetVersionCommand() {
        Log.d(TAG, "\n--- 测试获取版本号命令 (0x10) ---");
        byte[] cmd = BleProtocol.buildGetVersionCommand();
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "预期: 55 AA [SeqNum] 10 01 02 00 20 00");
        analyzeCommand(cmd);
    }

    private static void testSetTimeCommand() {
        Log.d(TAG, "\n--- 测试同步时间命令 (0x2F) ---");
        byte[] cmd = BleProtocol.buildSetTimeCommand();
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "格式: 55 AA [SeqNum] 2F 01 [PayloadLen] 01 [StrLen] [TimeString]");
        Log.d(TAG, "时间格式应为: yyyyMMdd'T'HHmmss+08:00");
        analyzeCommand(cmd);
    }

    private static void testTakePhotoCommand() {
        Log.d(TAG, "\n--- 测试拍照命令 (0x30) ---");
        byte[] cmd = BleProtocol.buildTakePhotoCommand(640, 360);
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "格式: 55 AA [SeqNum] 30 01 [PayloadLen] 01 04 80 02 00 00 02 04 68 01 00 00");
        Log.d(TAG, "参数: 宽度640(0x0280小端), 高度360(0x0168小端)");
        analyzeCommand(cmd);
    }

    private static void testStartVideoCommand() {
        Log.d(TAG, "\n--- 测试开始录像命令 (0x31) ---");
        byte[] cmd = BleProtocol.buildRecordVideoCommand(true, 0, 640, 360);
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "格式: 55 AA [SeqNum] 31 01 [PayloadLen]");
        Log.d(TAG, "TLV: 01 01 01 (操作类型:开始)");
        Log.d(TAG, "TLV: 03 04 80 02 00 00 (宽度640)");
        Log.d(TAG, "TLV: 04 04 68 01 00 00 (高度360)");
        analyzeCommand(cmd);
    }

    private static void testStopVideoCommand() {
        Log.d(TAG, "\n--- 测试停止录像命令 (0x31) ---");
        byte[] cmd = BleProtocol.buildRecordVideoCommand(false, 0, 0, 0);
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "格式: 55 AA [SeqNum] 31 01 [PayloadLen] 01 01 00");
        Log.d(TAG, "TLV: 01 01 00 (操作类型:停止)");
        analyzeCommand(cmd);
    }

    private static void testAIPhotoCommand() {
        Log.d(TAG, "\n--- 测试AI识图命令 (0x33) ---");
        byte[] cmd = BleProtocol.buildAIPhotoCommand(1920, 1080);
        Log.d(TAG, "命令: " + BleProtocol.bytesToHex(cmd));
        Log.d(TAG, "格式: 55 AA [SeqNum] 33 01 [PayloadLen]");
        Log.d(TAG, "TLV: 01 04 80 07 00 00 (宽度1920=0x0780小端)");
        Log.d(TAG, "TLV: 02 04 38 04 00 00 (高度1080=0x0438小端)");
        analyzeCommand(cmd);
    }

    private static void analyzeCommand(byte[] cmd) {
        if (cmd == null || cmd.length < 7) {
            Log.e(TAG, "命令格式错误！长度不足");
            return;
        }

        Log.d(TAG, "命令分析:");
        Log.d(TAG, "  Header: 0x" + String.format("%02X", cmd[0]) + " 0x" + String.format("%02X", cmd[1]));
        Log.d(TAG, "  SeqNum: 0x" + String.format("%02X", cmd[2]));
        Log.d(TAG, "  Cmd: 0x" + String.format("%02X", cmd[3]));
        Log.d(TAG, "  CmdType: 0x" + String.format("%02X", cmd[4]));

        int payloadLen = ((cmd[6] & 0xFF) << 8) | (cmd[5] & 0xFF);
        Log.d(TAG, "  PayloadLen: " + payloadLen + " (0x" + String.format("%02X%02X", cmd[6], cmd[5]) + " 小端)");

        if (cmd.length >= 7 + payloadLen) {
            Log.d(TAG, "  命令长度正确: " + cmd.length + " = 7(头) + " + payloadLen + "(payload)");

            if (payloadLen > 0) {
                StringBuilder payloadHex = new StringBuilder();
                for (int i = 7; i < cmd.length; i++) {
                    payloadHex.append(String.format("%02X ", cmd[i]));
                }
                Log.d(TAG, "  Payload: " + payloadHex.toString().trim());
            }
        } else {
            Log.e(TAG, "  命令长度错误！实际长度: " + cmd.length + ", 期望: " + (7 + payloadLen));
        }
    }

    public static void testSpecificCommand() {
        Log.d(TAG, "\n===== 手动测试示例 =====");

        Log.d(TAG, "\n测试1: 获取版本号");
        byte[] versionCmd = BleProtocol.buildGetVersionCommand();
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(versionCmd));

        Log.d(TAG, "\n测试2: 同步时间");
        byte[] timeCmd = BleProtocol.buildSetTimeCommand();
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(timeCmd));

        Log.d(TAG, "\n测试3: 拍照");
        byte[] photoCmd = BleProtocol.buildTakePhotoCommand(640, 360);
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(photoCmd));

        Log.d(TAG, "\n测试4: 开始录像");
        byte[] startVideoCmd = BleProtocol.buildRecordVideoCommand(true, 0, 640, 360);
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(startVideoCmd));

        Log.d(TAG, "\n测试5: 停止录像");
        byte[] stopVideoCmd = BleProtocol.buildRecordVideoCommand(false, 0, 0, 0);
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(stopVideoCmd));

        Log.d(TAG, "\n测试6: AI识图");
        byte[] aiCmd = BleProtocol.buildAIPhotoCommand(1920, 1080);
        Log.d(TAG, "发送: " + BleProtocol.bytesToHex(aiCmd));
    }
}
