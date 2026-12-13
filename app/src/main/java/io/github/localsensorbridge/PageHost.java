package io.github.localsensorbridge;

import android.content.*;
import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import java.lang.ref.WeakReference;
import android.database.Cursor;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;

/** Private bootstrap for a trusted local DSH development build. */
public final class PageHost extends ContentProvider {
    private SensorServer server;
    // NEW_TASK can bring an existing task forward without handing the page ID to a new Activity.
    private static volatile WeakReference<Activity> foreground = new WeakReference<>(null);
    static Activity resumed() { return foreground.get(); }

    @Override public boolean onCreate() {
        Context app = getContext();
        if (app == null) return false;
        if (app.getApplicationContext() instanceof Application application)
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityResumed(Activity a) { foreground = new WeakReference<>(a); }
                @Override public void onActivityPaused(Activity a) { if (resumed() == a) foreground.clear(); }
                @Override public void onActivityCreated(Activity a, Bundle b) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityStopped(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                @Override public void onActivityDestroyed(Activity a) {}
            });
        new Thread(() -> {
            try {
                File root = new File(app.getFilesDir(), "runtime/rootfs");
                for (int i = 0; i < 600 && !root.isDirectory(); i++) Thread.sleep(500);
                if (!root.isDirectory()) return;
                byte[] nonce = new byte[32];
                new SecureRandom().nextBytes(nonce);
                String token = Base64.encodeToString(nonce, Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
                server = new SensorServer(app, token, true, true);
                File temp = File.createTempFile("page-", ".tmp", root);
                Files.write(temp.toPath(), token.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                Files.move(temp.toPath(), new File(root, ".phonehw-page-token").toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                Log.i("PhoneHwPage", "Local DSH page host ready");
            } catch (Exception error) {
                Log.e("PhoneHwPage", "Cannot initialize local pages", error);
            }
        }, "phonehw-pages").start();
        return true;
    }
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u,ContentValues v) { return null; }
    @Override public int delete(Uri u,String s,String[] a) { return 0; }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { return 0; }
}
