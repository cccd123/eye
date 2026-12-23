package com.museumglasses.guide.glasses;

import java.security.SecureRandom;

/**
 * 眼镜热点账号。
 *
 * 调试 App 写死 AIAP / 12345678，任何人都能连上同型号眼镜的热点。产品版为每副眼镜
 * 生成独立账号并保存在本机（见 SettingsStore），通过 0x37 写入眼镜。
 *
 * 注意：原厂文档没有给出 SSID/密码的字符集和长度上限（待厂家确认）。这里刻意保守：
 * SSID = "AIAP_" + 4 位大写十六进制（9 字节），密码 = 12 位字母数字。
 * 若某版固件不接受，设置页可切回"兼容模式"使用 AIAP / 12345678（已真机验证）。
 * 纯 Java，可做 JVM 单测。
 */
public final class ApCredentials {

    public static final ApCredentials LEGACY = new ApCredentials("AIAP", "12345678");

    private static final String ALNUM = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final String HEX = "0123456789ABCDEF";

    public final String ssid;
    public final String password;

    public ApCredentials(String ssid, String password) {
        this.ssid = ssid;
        this.password = password;
    }

    public static ApCredentials generate(SecureRandom rnd) {
        StringBuilder s = new StringBuilder("AIAP_");
        for (int i = 0; i < 4; i++) s.append(HEX.charAt(rnd.nextInt(HEX.length())));
        StringBuilder p = new StringBuilder();
        for (int i = 0; i < 12; i++) p.append(ALNUM.charAt(rnd.nextInt(ALNUM.length())));
        return new ApCredentials(s.toString(), p.toString());
    }

    /** 0x37 整帧长度：7 字节帧头 + (2+ssid) + (2+pwd) + 3。必须 ≤ MTU − 3。 */
    public int frameLength() {
        int s = ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int p = password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        return 7 + (2 + s) + (2 + p) + 3;
    }
}
