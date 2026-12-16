package io.github.localsensorbridge;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Added to the launcher only in the separate, deliberately debuggable CI build. */
public final class DexWitnessLauncher extends Activity {
    private static final String ASSETS = "dex-witness/";
    private static final List<String> FILES = List.of(".manifest.json", "index.html", "style.css", "ui.js",
            "modules/observe/backend.dex", "modules/query/backend.dex");
    private TextView status;
    private Button open;
    private boolean attempted;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        status = new TextView(this);
        status.setText("DSH Pod · 双 DEX 并行验收");
        panel.addView(status);
        open = new Button(this);
        open.setText("打开双 DEX 验收");
        open.setOnClickListener(v -> launch());
        panel.addView(open);
        setContentView(panel);
        attempted = state != null;
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        if (!attempted) {
            attempted = true;
            open.post(this::launch);
        }
    }

    private void launch() {
        if (!open.isEnabled() || isFinishing() || isDestroyed()) return;
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0 ||
                !getPackageName().equals("io.github.dshpod.app.dexwitness")) {
            status.setText("此入口仅在单独的调试验收包中启用");
            return;
        }
        open.setEnabled(false);
        status.setText("正在加载内置的两个 DEX…");
        Context app = getApplicationContext();
        new Thread(() -> {
            try {
                publish(app);
                showStatus("已打开。返回后可以重新运行。");
            } catch (Exception e) {
                Log.e("DexWitness", "Cannot open bundled witness", e);
                showStatus("未能打开验收页：" + e.getMessage());
            }
        }, "phonehw-dex-witness").start();
    }

    private void showStatus(String message) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                status.setText(message);
                open.setEnabled(true);
            }
        });
    }

    private static void publish(Context app) throws Exception {
        Path inbox = app.getFilesDir().toPath().resolve("phonehw-witness-staging");
        Path ticket = inbox.resolve(UUID.randomUUID().toString());
        Files.createDirectories(inbox);
        Files.createDirectory(ticket);
        try {
            for (String name : FILES) {
                Path destination = ticket.resolve(name);
                Files.createDirectories(destination.getParent());
                try (InputStream input = app.getAssets().open(ASSETS + (name.equals(".manifest.json") ? "manifest.json" : name))) {
                    Files.copy(input, destination);
                }
            }
            byte[] raw = Files.readAllBytes(ticket.resolve(".manifest.json"));
            String digest = String.format(Locale.ROOT, "%064x",
                    new java.math.BigInteger(1, MessageDigest.getInstance("SHA-256").digest(raw)));
            AppStore.launchDexWitness(app, inbox, ticket.getFileName().toString(), digest);
        } finally {
            for (String name : FILES) Files.deleteIfExists(ticket.resolve(name));
            Files.deleteIfExists(ticket.resolve("modules/observe"));
            Files.deleteIfExists(ticket.resolve("modules/query"));
            Files.deleteIfExists(ticket.resolve("modules"));
            Files.deleteIfExists(ticket);
        }
    }
}
