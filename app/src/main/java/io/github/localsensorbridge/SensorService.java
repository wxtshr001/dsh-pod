package io.github.localsensorbridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;

public final class SensorService extends Service {
    private static final String CHANNEL = "sensor_bridge";
    private static final String STOP = "io.github.localsensorbridge.STOP";
    static volatile String token;
    static volatile boolean pluginsEnabled;
    static String status = "服务已停止";
    static Runnable onStateChanged;
    private SensorServer server;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(18767, notification(), serviceTypes());
            if (server != null) return START_NOT_STICKY;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String newToken = Base64.encodeToString(random, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            pluginsEnabled = intent != null && intent.getBooleanExtra("plugins", false);
            server = new SensorServer(this, newToken, pluginsEnabled);
            if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                Files.write(debugTokenFile().toPath(), newToken.getBytes(StandardCharsets.US_ASCII));
            }
            publish(newToken, "服务运行中");
        } catch (IOException | RuntimeException error) {
            Log.w("SensorBridge", "Unable to start sensor service", error);
            publish(null, "启动失败，请检查系统权限和共享内存配置。");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private int serviceTypes() {
        int types = Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
        if (granted(Manifest.permission.CAMERA)) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        if (granted(Manifest.permission.RECORD_AUDIO)) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        if (granted(Manifest.permission.ACCESS_COARSE_LOCATION)) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        if (granted(Manifest.permission.BLUETOOTH_CONNECT) || granted(Manifest.permission.BLUETOOTH_SCAN)) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        }
        return types;
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private File debugTokenFile() {
        return new File(getNoBackupFilesDir(), "phonehw-token");
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "手机传感器桥接", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, SensorService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("手机传感器桥接正在运行")
                .setContentText("此手机上的授权 Ubuntu 程序可访问已启用的设备接口。")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止服务", stop).build())
                .build();
    }

    private static void publish(String newToken, String message) {
        token = newToken;
        status = message;
        if (onStateChanged != null) onStateChanged.run();
    }

    @Override
    public void onDestroy() {
        if (server != null) {
            server.close();
            publish(null, "服务已停止");
        }
        stopService(new Intent(this, ProjectionService.class));
        try {
            Files.deleteIfExists(debugTokenFile().toPath());
        } catch (IOException error) {
            Log.w("SensorBridge", "Unable to clear the private debug token file", error);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
