package io.github.localsensorbridge;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

public final class ProjectionService extends Service {
    private static final String CHANNEL = "phonehw_projection";
    private static final String STOP = "io.github.localsensorbridge.STOP_PROJECTION";
    private static final String RESULT = "result";
    private static final String CONSENT = "consent";
    private static final Object LOCK = new Object();
    private static ProjectionService current;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable expire = this::expireUnused;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            invalidate();
            stopSelf();
        }
    };
    private MediaProjection projection; // Service lifecycle and callback run on the main thread.
    private boolean claimed;
    private volatile boolean active;

    static void start(Context context, int resultCode, Intent consent) {
        context.startForegroundService(new Intent(context, ProjectionService.class)
                .putExtra(RESULT, resultCode).putExtra(CONSENT, consent));
    }

    static boolean isReady() {
        synchronized (LOCK) {
            return current != null && current.active && !current.claimed;
        }
    }

    static Capture claim() throws SensorServer.ApiException {
        synchronized (LOCK) {
            ProjectionService service = current;
            if (service == null || !service.active || service.claimed) {
                throw new SensorServer.ApiException(403, "screen_capture_consent_required_in_android_app");
            }
            service.claimed = true;
            service.handler.removeCallbacks(service.expire);
            return new Capture(service, service.projection);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, ProjectionService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            invalidate();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection != null) return START_NOT_STICKY;
        int code = intent.getIntExtra(RESULT, Activity.RESULT_CANCELED);
        Intent consent = consentFrom(intent);
        if (code != Activity.RESULT_OK || consent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            startForeground(18768, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(code, consent);
            if (projection == null) throw new IllegalStateException("Missing MediaProjection after consent");
            projection.registerCallback(callback, handler);
            synchronized (LOCK) {
                active = true;
                current = this;
            }
            handler.postDelayed(expire, 120_000);
        } catch (IllegalStateException | SecurityException error) {
            Log.w("PhoneHwProjection", "Unable to prepare the screen capture session", error);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent consentFrom(Intent intent) {
        return Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(CONSENT, Intent.class)
                : intent.getParcelableExtra(CONSENT);
    }

    private void expireUnused() {
        synchronized (LOCK) {
            if (claimed) return;
            invalidate();
        }
        stopSelf();
    }

    private void invalidate() {
        synchronized (LOCK) {
            active = false;
            if (current == this) current = null;
        }
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "手机屏幕采集", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ProjectionService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("屏幕采集已获授权")
                .setContentText("本次屏幕采集授权仅供已连接手机桥接的程序使用一次。")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止采集", stop).build())
                .build();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(expire);
        invalidate();
        if (projection != null) {
            projection.unregisterCallback(callback);
            projection.stop();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    record Capture(ProjectionService owner, MediaProjection projection) implements AutoCloseable {
        boolean active() {
            return owner.active;
        }

        @Override
        public void close() {
            owner.invalidate();
            owner.stopSelf();
        }
    }
}
