package io.github.localsensorbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.provider.OpenableColumns;
import android.widget.Toast;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import io.github.localsensorbridge.SensorServer.ApiException;

/** The only exported component for incoming file shares. Does not open a stream before approval. */
public final class ShareInbox extends Activity {
    static final String DELIVERY = "io.github.dshpod.SHARE_TO_TOOL";
    static final int LIMIT = 8;
    private AlertDialog chooser;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(new android.widget.FrameLayout(this));
        new Thread(this::resolve, "phonehw-share-chooser").start();
    }

    @Override protected void onDestroy() {
        if (chooser != null) chooser.dismiss();
        super.onDestroy();
    }

    private void resolve() {
        try {
            Intent intent = getIntent();
            if (!Intent.ACTION_SEND.equals(intent.getAction()) &&
                    !Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
                showFailure("不是文件分享请求"); return;
            }
            LinkedHashSet<Uri> unique = new LinkedHashSet<>();
            ClipData clip = intent.getClipData();
            if (clip != null) {
                if (clip.getItemCount() > LIMIT) { showFailure("每次最多分享 8 个文件"); return; }
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) unique.add(u);
                }
            }
            if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
                ArrayList<?> extras = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (extras != null) {
                    if (extras.size() > LIMIT) { showFailure("每次最多分享 8 个文件"); return; }
                    for (Object e : extras) if (e instanceof Uri u) unique.add(u);
                }
            } else {
                Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) unique.add(u);
            }
            if (unique.isEmpty() || unique.size() > LIMIT) {
                showFailure("请选择 1 到 8 个文件"); return;
            }
            List<Uri> uris = new ArrayList<>(unique);
            List<String> types = new ArrayList<>();
            for (Uri uri : uris) types.add(type(this, uri, intent.getType()));
            var targets = AppStore.shareTargets(getApplicationContext(), types);
            if (targets.isEmpty()) { showFailure("没有已安装的工具能接收这批文件"); return; }
            List<String> ids = new ArrayList<>(targets.keySet());
            String[] choices = ids.stream().map(id -> targets.get(id) + " · " + id).toArray(String[]::new);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                chooser = new AlertDialog.Builder(this).setTitle("分享 " + uris.size() + " 个文件到")
                    .setItems(choices, (dialog, index) -> open(ids.get(index), uris, intent.getType()))
                    .setNegativeButton("取消", (dialog, which) -> finish())
                    .setOnCancelListener(dialog -> finish()).show();
            });
        } catch (Exception unavailable) { showFailure("无法读取分享文件，请从来源应用重试"); }
    }

    private void open(String id, List<Uri> uris, String fallbackType) {
        Intent outgoing = new Intent(this, PluginPage.class).setAction(DELIVERY)
            .setDataAndType(Uri.parse(AppShortcut.address(id)), fallbackType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData clip = ClipData.newRawUri("Pod share", uris.get(0));
        for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
        outgoing.setClipData(clip);
        try { startActivity(outgoing); finish(); }
        catch (RuntimeException denied) { showFailure("无法将文件交给工具，请重新分享"); }
    }

    private void showFailure(String message) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            finish();
        });
    }

    static String type(Context context, Uri uri, String fallback) {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) ||
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("share URI read grant required");
        String mime = context.getContentResolver().getType(uri);
        return ShareMime.normalized(mime == null ? fallback : mime);
    }

    static JSONObject deliver(Context context, Intent intent, AppStore.Release release) throws Exception {
        ClipData clip = intent.getClipData();
        if (clip == null || clip.getItemCount() < 1 || clip.getItemCount() > LIMIT)
            return new JSONObject().put("state", "error").put("error", "invalid_share");
        List<String> types = new ArrayList<>();
        for (int i = 0; i < clip.getItemCount(); i++)
            types.add(type(context, clip.getItemAt(i).getUri(), intent.getType()));
        JSONObject spec = release.manifest.getJSONObject("phonehw");
        if (!ShareMime.accepts(spec.optJSONArray("shareMimeTypes"), types))
            return new JSONObject().put("state", "error").put("error", "unsupported_share");
        JSONArray files = new JSONArray();
        for (int i = 0; i < clip.getItemCount(); i++) {
            if (!release.usable() || Thread.currentThread().isInterrupted()) break;
            Uri uri = clip.getItemAt(i).getUri();
            String mime = types.get(i);
            String ext = switch (mime) {
                case "image/png" -> "png";
                case "image/jpeg" -> "jpg";
                case "image/webp" -> "webp";
                default -> "bin";
            };
            JSONObject item = new JSONObject().put("mime", mime).put("name", name(context, uri, i));
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException();
                item.put("path", release.importFile(in, ext));
            } catch (Exception failure) {
                item.put("error", failure instanceof ApiException && "file_too_large".equals(failure.getMessage())
                    ? "file_too_large" : "import_failed");
            }
            files.put(item);
        }
        return new JSONObject().put("state", "ready").put("files", files);
    }

    private static String name(Context context, Uri uri, int index) {
        try (Cursor row = context.getContentResolver().query(uri,
                    new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) {
                String name = row.getString(0).replaceAll("[/\\\\\\p{Cntrl}]", "_");
                if (!name.isBlank()) return name.substring(0, Math.min(name.length(), 180));
            }
        } catch (Exception ignored) { /* Name is for display only. */ }
        return "file-" + (index + 1);
    }
}
