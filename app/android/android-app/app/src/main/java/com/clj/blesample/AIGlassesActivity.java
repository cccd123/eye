package com.clj.blesample;

import android.content.Intent;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.FileProvider;

import com.clj.blesample.glasses.GlassesFlow;
import com.clj.fastble.data.BleDevice;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class AIGlassesActivity extends AppCompatActivity implements View.OnClickListener {
    public static final String KEY_DATA = "key_data";
    private static final String TAG = "HardwareDebug";
    private final List<String> fileNames = new ArrayList<>();
    private final List<Button> actions = new ArrayList<>();
    private GlassesFlow flow;
    private TextView status;
    private TextView trace;
    private TextView fileCount;
    private ImageView preview;
    private TextView previewInfo;
    private long actionStartedAt;
    private ListView files;
    private ArrayAdapter<String> adapter;
    private boolean ready;
    private boolean closed;
    private String currentAction = "初始化";

    private final GlassesFlow.Listener listener = new GlassesFlow.Listener() {
        @Override public void onReady() {
            if (closed) return;
            ready = true;
            setActionsEnabled(true);
        }
        @Override public void onState(String msg) {
            if (!closed) showState(msg);
        }
        @Override public void onFile(File file) {
            runOnUiThread(() -> {
                if (closed) return;
                showState("已保存 " + file.getName() + "（" + file.length() + " 字节）");
                if (file.getName().startsWith("ble-")) showPreview(file);
                refreshFiles();
            });
        }
        @Override public void onFinished(int count) {
            if (closed) return;
            showState(currentAction + "完成（" + count + " 项，用时 " + elapsed() + "）；设备文件保留");
            refreshFiles();
            setActionsEnabled(ready);
        }
        @Override public void onError(String msg, Throwable error) {
            if (closed) return;
            showState("失败（用时 " + elapsed() + "）：" + msg);
            setActionsEnabled(ready);
            Toast.makeText(AIGlassesActivity.this, msg, Toast.LENGTH_LONG).show();
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_ai_glasses);
        BleDevice device = getIntent().getParcelableExtra(KEY_DATA);
        if (device == null) {
            finish();
            return;
        }
        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        toolbar.setTitle("眼镜安全联调");
        if (getSupportActionBar() != null) getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        toolbar.setNavigationOnClickListener(v -> finish());
        ((TextView) findViewById(R.id.tv_device_name)).setText("设备名称：" + device.getName());
        ((TextView) findViewById(R.id.tv_device_mac)).setText("设备地址：" + device.getMac());
        status = findViewById(R.id.tv_status);
        trace = findViewById(R.id.tv_version_info);
        fileCount = findViewById(R.id.tv_file_count);
        files = findViewById(R.id.lv_received_files);
        preview = findViewById(R.id.iv_ble_preview);
        previewInfo = findViewById(R.id.tv_ble_preview);
        trace.setText("只做硬件联调：不升级固件、不删除设备文件、不调用模型。\n");
        addAction(R.id.btn_ble_image, "测试 1：蓝牙传小图");
        addAction(R.id.btn_record_keys, "测试 2：记录眼镜按键（60 秒）");
        findViewById(R.id.btn_share_log).setOnClickListener(v -> shareLog());
        addAction(R.id.btn_get_version, "探测设备文件列表");
        addAction(R.id.btn_sync_time, "同步手机时间");
        addAction(R.id.btn_take_photo, "拍照（先同步时间）");
        addAction(R.id.btn_start_video, "录像 5 秒（自动停止）");
        addAction(R.id.btn_stop_video, "录音 3 秒（自动停止）");
        addAction(R.id.btn_get_photo_files, "取回最新 1 张照片");
        addAction(R.id.btn_get_video_files, "取回最新 1 个录像");
        addAction(R.id.btn_ai_recognition, "拍照并取回");
        addAction(R.id.btn_check_ota, "取回最新 1 个录音");
        findViewById(R.id.btn_view_files).setOnClickListener(v -> refreshFiles());
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, fileNames);
        files.setAdapter(adapter);
        files.setOnItemClickListener((parent, view, position, id) -> openFile(fileNames.get(position)));
        refreshFiles();
        setActionsEnabled(false);
        showState("等待 FFF2 通知订阅和 MTU 协商");
        flow = new GlassesFlow(this, device);
        flow.deleteAfterDownload = false;
        flow.maxFiles = 1;
        flow.autoSyncTime = true;
        flow.open(listener);
    }

    private void addAction(int id, String label) {
        Button button = findViewById(id);
        button.setText(label);
        button.setOnClickListener(this);
        actions.add(button);
    }

    private void setActionsEnabled(boolean enabled) {
        for (Button button : actions) button.setEnabled(enabled);
    }

    @Override public void onClick(View view) {
        if (!ready || flow == null || flow.isBusy()) return;
        currentAction = ((Button) view).getText().toString();
        actionStartedAt = SystemClock.elapsedRealtime();
        setActionsEnabled(false);
        int id = view.getId();
        if (id == R.id.btn_ble_image) {
            flow.testBleImage(listener);
        } else if (id == R.id.btn_record_keys) {
            flow.recordKeys(listener);
        } else if (id == R.id.btn_sync_time) {
            flow.syncTime(listener);
        } else if (id == R.id.btn_take_photo) {
            flow.capture(GlassesFlow.Media.PHOTO, 0, listener);
        } else if (id == R.id.btn_start_video) {
            flow.capture(GlassesFlow.Media.VIDEO, 5, listener);
        } else if (id == R.id.btn_stop_video) {
            flow.capture(GlassesFlow.Media.AUDIO, 3, listener);
        } else if (id == R.id.btn_get_photo_files) {
            flow.fetchExisting(GlassesFlow.Media.PHOTO, listener);
        } else if (id == R.id.btn_get_video_files) {
            flow.fetchExisting(GlassesFlow.Media.VIDEO, listener);
        } else if (id == R.id.btn_check_ota) {
            flow.fetchExisting(GlassesFlow.Media.AUDIO, listener);
        } else if (id == R.id.btn_ai_recognition) {
            flow.captureAndFetch(GlassesFlow.Media.PHOTO, 0, listener);
        } else if (id == R.id.btn_get_version) {
            flow.probeList(listener);
        }
    }

    private String elapsed() {
        if (actionStartedAt == 0) return "--";
        return String.format(Locale.US, "%.1f 秒", (SystemClock.elapsedRealtime() - actionStartedAt) / 1000f);
    }

    private void showPreview(File file) {
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath());
        if (bitmap == null) {
            previewInfo.setText("图片无法解码：" + file.getName());
        } else {
            preview.setImageBitmap(bitmap);
            preview.setVisibility(View.VISIBLE);
            previewInfo.setText(bitmap.getWidth() + "×" + bitmap.getHeight() + "，"
                    + file.length() / 1024 + " KB，" + file.getName());
        }
        previewInfo.setVisibility(View.VISIBLE);
    }

    /** 分享测试记录和本次经蓝牙收到的图片。 */
    private void shareLog() {
        if (flow == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        List<File> shared = new ArrayList<>();
        shared.add(flow.logFile());
        shared.addAll(flow.bleImages());
        try {
            for (File file : shared) {
                if (file.exists()) uris.add(FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file));
            }
            Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "发送测试记录"));
        } catch (Exception error) {
            Toast.makeText(this, "无法分享：" + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void showState(String msg) {
        Log.i(TAG, msg);
        status.setText("状态：" + msg);
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String text = trace.getText().toString() + time + " " + msg + "\n";
        trace.setText(text.length() > 2400 ? text.substring(text.length() - 2400) : text);
    }

    private File saveDirectory() {
        File directory = new File(getExternalFilesDir(null), "AIGlasses");
        if (!directory.exists()) directory.mkdirs();
        return directory;
    }

    private void refreshFiles() {
        fileNames.clear();
        File[] saved = saveDirectory().listFiles();
        if (saved != null) {
            for (File file : saved) {
                if (file.isFile() && !file.getName().endsWith(".part")) fileNames.add(file.getName());
            }
        }
        Collections.sort(fileNames, Collections.reverseOrder());
        fileCount.setText("本应用已保存 " + fileNames.size() + " 个文件（点击打开）");
        adapter.notifyDataSetChanged();
        int height = 0;
        for (int i = 0; i < adapter.getCount(); i++) {
            View row = adapter.getView(i, null, files);
            row.measure(View.MeasureSpec.makeMeasureSpec(files.getWidth(), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            height += row.getMeasuredHeight();
        }
        android.view.ViewGroup.LayoutParams params = files.getLayoutParams();
        params.height = height + Math.max(0, adapter.getCount() - 1) * files.getDividerHeight();
        files.setLayoutParams(params);
    }

    private void openFile(String name) {
        File file = new File(saveDirectory(), name);
        String lower = name.toLowerCase(Locale.ROOT);
        String mime = lower.matches(".*\\.(jpg|jpeg|png)$") ? "image/*"
                : lower.matches(".*\\.(mp4|avi|mov|ts)$") ? "video/*"
                : lower.endsWith(".txt") ? "text/plain"
                : lower.endsWith(".bin") ? "*/*" : "audio/*";
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (Exception error) {
            Toast.makeText(this, "没有可打开该文件的应用", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onDestroy() {
        closed = true;
        if (flow != null) flow.close();
        super.onDestroy();
    }
}
