package com.clj.blesample.glasses;

import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 测试记录文件：每次进入控制页新建一份。直接落盘，不受手机 logcat 缓冲大小影响。 */
public final class TestLog {
    private static final String TAG = "TestLog";
    private final File file;

    public TestLog(File dir) {
        file = new File(dir, "testlog-"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".txt");
        add("手机 " + Build.MANUFACTURER + " " + Build.MODEL + "，Android " + Build.VERSION.RELEASE);
    }

    public File file() { return file; }

    public synchronized void add(String line) {
        String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write((time + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "写测试记录失败: " + e.getMessage());
        }
    }
}
