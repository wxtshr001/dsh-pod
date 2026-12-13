package io.github.localsensorbridge;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int PERMISSIONS = 1;
    private static final int SCREEN_CAPTURE = 2;
    private TextView status;
    private Button toggle;
    private CheckBox plugins;
    private Button copy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        TextView title = new TextView(this);
        title.setText("手机传感器桥接");
        title.setTextSize(24);
        layout.addView(title);
        TextView detail = new TextView(this);
        detail.setText("同一应用内的 Ubuntu 程序可凭本次令牌访问已授权的设备接口。可以先授权所需功能，也可以直接启动。通知栏可随时停止服务。");
        layout.addView(detail);
        plugins = new CheckBox(this);
        plugins.setText("本次允许可信原生插件运行。插件可访问应用数据及已授权的设备。");
        layout.addView(plugins);
        status = new TextView(this);
        layout.addView(status);
        toggle = new Button(this);
        toggle.setOnClickListener(view -> {
            if (SensorService.token == null) {
                startBridge();
            } else {
                stopService(new Intent(this, SensorService.class));
            }
        });
        layout.addView(toggle);
        copy = new Button(this);
        copy.setText("复制令牌");
        copy.setOnClickListener(view -> {
            String token = SensorService.token;
            if (token == null) return;
            ClipData clip = ClipData.newPlainText("手机传感器令牌", token);
            android.os.PersistableBundle extras = new android.os.PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        });
        layout.addView(copy);
        addButton(layout, "授权相机与麦克风", () -> requestAccess(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO));
        addButton(layout, "授权定位与计步", () -> requestAccess(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION));
        addButton(layout, "授权蓝牙与附近设备", () -> {
            if (Build.VERSION.SDK_INT >= 33) {
                requestAccess(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.NEARBY_WIFI_DEVICES);
            } else {
                requestAccess(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
            }
        });
        if (Build.VERSION.SDK_INT >= 33) {
            addButton(layout, "允许显示服务通知", () -> requestAccess(Manifest.permission.POST_NOTIFICATIONS));
        }
        addButton(layout, "授权一次录屏", () -> {
            if (SensorService.token == null) {
                status.setText("请先启动服务，再授权录屏。");
                return;
            }
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            startActivityForResult(manager.createScreenCaptureIntent(), SCREEN_CAPTURE);
        });
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
        refresh();
    }

    private void addButton(LinearLayout layout, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        layout.addView(button);
    }

    @Override
    protected void onResume() {
        super.onResume();
        SensorService.onStateChanged = this::refresh;
        PeripheralFeatures.resumeNfc(this);
        refresh();
    }

    @Override
    protected void onPause() {
        SensorService.onStateChanged = null;
        PeripheralFeatures.pauseNfc(this);
        super.onPause();
    }

    private void requestAccess(String... permissions) {
        List<String> missing = new ArrayList<>();
        for (String permission : permissions) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == PERMISSIONS && SensorService.token != null) startBridge();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SCREEN_CAPTURE && result == RESULT_OK && data != null && SensorService.token != null) {
            ProjectionService.start(this, result, data);
        }
    }

    private void startBridge() {
        startForegroundService(new Intent(this, SensorService.class)
                .putExtra("plugins", plugins.isChecked()));
    }

    private void refresh() {
        String token = SensorService.token;
        status.setText(token == null ? SensorService.status : "共享内存 · PHW3\n令牌：" + token);
        toggle.setText(token == null ? "启动服务" : "停止服务");
        plugins.setEnabled(token == null);
        plugins.setChecked(token != null && SensorService.pluginsEnabled);
        copy.setEnabled(token != null);
    }
}
