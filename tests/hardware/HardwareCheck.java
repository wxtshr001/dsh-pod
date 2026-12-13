package io.github.localsensorbridge;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.FrameLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Signed debug-target instrumentation. Never export a test server or persist its token. */
public final class HardwareCheck extends Instrumentation {
    private String suite;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        suite = args.getString("suite", "sensors");
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        boolean ok = false;
        StringBuilder log = new StringBuilder("\n");
        try {
            Context target = getTargetContext();
            Activity screen = startActivitySync(new Intent(target,PhoneApps.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            runOnMainSync(() -> screen.getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            try {
                if ("preview".equals(suite)) {
                    preview(screen, log);
                } else if ("desktop".equals(suite)) {
                    desktop(screen, log);
                } else {
                    byte[] random = new byte[32];
                    new SecureRandom().nextBytes(random);
                    String token = Base64.encodeToString(random,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
                    try (SensorServer test = new SensorServer(target,token,true)) {
                        runGuest(target,token,log);
                    }
                }
            } finally {
                runOnMainSync(screen::finish);
            }
            ok = true;
        } catch (Throwable failure) {
            log.append("FAIL ").append(failure).append("\n");
            for (StackTraceElement frame : failure.getStackTrace())
                if (frame.getClassName().contains("HardwareCheck")) log.append(frame).append("\n");
        }
        report.putString("stream",log.toString());
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED,report);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return String.format(java.util.Locale.ROOT, "%064x", new java.math.BigInteger(1,
                MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    // The published page is opened by DSH. Its next two launches use the same
    // ACTION_VIEW document intent as PhoneApps.openApp, without pinning a real icon.
    private void desktop(Activity screen, StringBuilder log) throws Exception {
        Context app = screen.getApplicationContext();
        String ticket = UUID.randomUUID().toString();
        String id = "desktop-check-" + ticket;
        Path files = app.getFilesDir().toPath();
        Path home = Files.createDirectory(Files.createDirectories(files.resolve("phonehw-apps")).resolve(id));
        ArrayList<Activity> pages = new ArrayList<>();
        ActivityMonitor monitor = addMonitor(PluginPage.class.getName(), null, false);
        try {
            Path inbox = Files.createDirectories(files.resolve("runtime/rootfs/opt/phonehw/.inbox"));
            Path dir = Files.createDirectory(inbox.resolve(ticket));
            try {
                JSONArray assets = new JSONArray();
                for (var item : Map.of("index.html", "<!doctype html><body>Desktop test<script src='ui.js'></script>",
                        "ui.js", "if(PhoneHW.readData('mode')==='stall') PhoneHW.report('withheld ready'); else PhoneHW.ready();",
                        "style.css", "body{color:black}").entrySet()) {
                    byte[] bytes = item.getValue().getBytes(StandardCharsets.UTF_8);
                    Files.write(dir.resolve(item.getKey()), bytes);
                    assets.put(new JSONObject().put("path",item.getKey()).put("size",bytes.length).put("sha256",sha256(bytes)));
                }
                JSONObject spec = new JSONObject().put("schema",3).put("minRuntime",5).put("dataVersion",1)
                        .put("ui",new JSONObject().put("entry","index.html"))
                        .put("permissions",new JSONArray()).put("modules",new JSONArray());
                byte[] manifest = new JSONObject().put("id",id).put("version","1.0.0").put("phonehw",spec)
                        .put("files",assets).toString().getBytes(StandardCharsets.UTF_8);
                Files.write(dir.resolve(".manifest.json"),manifest);
                AppStore.handle(app, new JSONObject().put("op","publish").put("id",id)
                        .put("ticket",ticket).put("sha256",sha256(manifest)), null);
            } finally { removeFixture(dir); }
            Activity old = desktopActivity(monitor, pages);
            writeFromPage(old, "stall");
            log.append("PASS DSH page owns writes before desktop launch\n");
            Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(AppShortcut.address(id)), screen, PluginPage.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
            runOnMainSync(() -> old.startActivity(new Intent(open)));
            Activity stalled = desktopActivity(monitor, pages);
            long end = SystemClock.elapsedRealtime() + 6000;
            boolean restored = false;
            while (SystemClock.elapsedRealtime() < end) {
                JSONObject status = AppStore.handle(app, new JSONObject().put("op","status").put("id",id), null);
                String errors = status.getJSONArray("errors").toString();
                if (errors.contains("withheld ready") && errors.contains("page_open_timeout") &&
                        PageHost.resumed() == old && (stalled.isFinishing() || stalled.isDestroyed())) {
                    restored = true;
                    break;
                }
                SystemClock.sleep(50);
            }
            if (!restored) throw new IOException("desktop timeout did not restore old page");
            writeFromPage(old, "ready");
            log.append("PASS missing ready timed out and original page retained write access\n");
            runOnMainSync(() -> old.startActivity(new Intent(open)));
            Activity replacement = desktopActivity(monitor, pages);
            writeFromPage(replacement, "replaced");
            waitForIdleSync();
            if (!old.isFinishing() && !old.isDestroyed()) throw new IOException("old page not retired");
            log.append("PASS desktop ready took ownership and closed original page\n");
        } finally {
            removeMonitor(monitor);
            runOnMainSync(() -> {
                for (Activity page : pages) if (!page.isDestroyed()) page.finish();
            });
            waitForIdleSync();
            PageDiagnostics.invalidate(home);
            removeFixture(home);
        }
    }

    private Activity desktopActivity(ActivityMonitor monitor, ArrayList<Activity> pages) throws IOException {
        // ActivityMonitor also observes a resume of the previous page after a timeout.
        long end = SystemClock.elapsedRealtime() + 4000;
        while (SystemClock.elapsedRealtime() < end) {
            Activity page = monitor.waitForActivityWithTimeout(250);
            if (page == null || pages.contains(page)) continue;
            pages.add(page);
            return page;
        }
        throw new IOException("expected a new PluginPage instance");
    }

    // Exercise the actual WebView bridge. A visible Activity alone need not own the release.
    private void writeFromPage(Activity page, String mode) throws Exception {
        long end = SystemClock.elapsedRealtime() + 4000;
        while (SystemClock.elapsedRealtime() < end) {
            ArrayBlockingQueue<String> replies = new ArrayBlockingQueue<>(1);
            runOnMainSync(() -> {
                if (page.isFinishing() || page.isDestroyed() || PageHost.resumed() != page) return;
                ViewGroup content = page.findViewById(android.R.id.content);
                if (content != null && content.getChildAt(0) instanceof FrameLayout root &&
                        root.getChildAt(0) instanceof WebView web)
                    web.evaluateJavascript("(()=>{const s=JSON.parse(PhoneHW.readVersioned('mode'));"
                            + "return PhoneHW.writeIfCurrent('mode','" + mode + "',s.stateVersion)"
                            + "&&!PhoneHW.writeIfCurrent('mode','stale',s.stateVersion)"
                            + "&&PhoneHW.readData('mode')==='" + mode + "'})()",
                            value -> replies.offer(String.valueOf(value)));
            });
            if ("true".equals(replies.poll(200,TimeUnit.MILLISECONDS))) return;
            SystemClock.sleep(50);
        }
        throw new IOException("page could not write mode " + mode);
    }

    // Both paths are freshly created UUID directories. Never walk the parent or an existing app.
    private static void removeFixture(Path path) throws IOException {
        try (var tree = Files.walk(path)) {
            for (Path entry : tree.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(entry);
        }
    }

    // Keep the actual OES and camera lifecycle, but shade a known gray ramp.
    private void preview(Activity screen, StringBuilder log) throws Exception {
        FrameLayout root = new FrameLayout(screen);
        runOnMainSync(() -> screen.setContentView(root));
        String source = Files.readString(new File(screen.getFilesDir(),
                "runtime/rootfs/tmp/phonehw-check5/filter.glsl").toPath());
        String ramp = source.replace("phonehwFilter(", "grade(")
                + "\nvec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode) {"
                + "return grade(vec3(uv.x), uv, amount, mode); }\n";
        for (int delay : new int[]{0, 10, 40, 100, -1, -2}) {
            ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(4);
            CameraPreview camera = new CameraPreview(screen, root,
                    delay == -2 ? "precision mediump float;\n" + ramp : ramp,
                    event -> events.offer(event.optString("error", event.optString("state"))));
            try {
                runOnMainSync(() -> { camera.start(); camera.filter(3, 1); });
                if (delay >= 0) {
                    awaitCameraLock(true);
                    SystemClock.sleep(delay);
                } else {
                    String state = events.poll(5, TimeUnit.SECONDS);
                    if (!"running".equals(state)) throw new IOException("preview: " + state);
                    Bitmap image = Bitmap.createBitmap(100, 40, Bitmap.Config.ARGB_8888);
                    ArrayBlockingQueue<Integer> copies = new ArrayBlockingQueue<>(1);
                    runOnMainSync(() -> PixelCopy.request((SurfaceView) root.getChildAt(0), image,
                            copies::offer, new Handler(Looper.getMainLooper())));
                    if (!Integer.valueOf(PixelCopy.SUCCESS).equals(copies.poll(2, TimeUnit.SECONDS)))
                        throw new IOException("PixelCopy failed");
                    int worst = 0;
                    for (int x = 0; x < 100; x++) {
                        for (int y = 0; y < 40; y++) {
                            int pixel = image.getPixel(x,y);
                            int gray = pixel & 255;
                            if ((pixel & 0xffffff) != gray * 0x010101) throw new IOException("color cast");
                            worst = Math.max(worst, Math.abs(gray - Math.round((x+.5f)*2.55f)));
                        }
                    }
                    image.recycle();
                    if (worst > 16) throw new IOException("gray ramp max error " + worst);
                    log.append("PASS silver ramp ").append(delay == -1 ? "default" : "mediump")
                            .append(" 4000 pixels max error ").append(worst).append("\n");
                }
            } finally {
                runOnMainSync(camera::close);
                awaitCameraLock(false);
            }
            if (delay >= 0) log.append("PASS close after lock +").append(delay).append("ms\n");
        }
    }

    private void awaitCameraLock(boolean held) throws IOException {
        long end = SystemClock.elapsedRealtime() + 3000;
        while (MediaFeatures.CAMERA_LOCK.isLocked() != held) {
            if (SystemClock.elapsedRealtime() > end) throw new IOException("camera lock expected " + held);
            SystemClock.sleep(2);
        }
    }

    // Do not buffer ahead into the raw JPEG / AVC payload after an ASCII header.
    private static String readHeader(DataInputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0;) {
            if (c == '\n') return line.toString("UTF-8");
            if (line.size() >= 8192) throw new IOException("Long test header");
            line.write(c);
        }
        if (line.size() > 0) throw new EOFException("Truncated header");
        return null;
    }

    private void runGuest(Context target, String token, StringBuilder log) throws Exception {
        File runtime = new File(target.getFilesDir(),"runtime");
        File root = new File(runtime,"rootfs");
        String loader = target.getApplicationInfo().nativeLibraryDir + "/libtawcroot.so";
        ProcessBuilder pb = new ProcessBuilder(loader,"-s","-r",root.getAbsolutePath(),
                "-b",new File(runtime,"dev-view").getAbsolutePath()+":/dev",
                "-b","/proc:/proc","-b","/sys:/sys","--","/usr/bin/env","-i",
                "HOME=/root","PATH=/usr/local/bin:/usr/bin:/bin","LD_LIBRARY_PATH=/opt/phonehw",
                "python3","-B","-u","/tmp/phonehw-check5/check.py",suite);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        try {
            try (OutputStream out = proc.getOutputStream()) {
                out.write((token+"\n").getBytes(StandardCharsets.US_ASCII));
            }
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(proc.getInputStream()))) {
                for (String line; (line = readHeader(in)) != null;) {
                    if (line.startsWith("@jpeg ") || line.startsWith("@avc ")) {
                        int size = Integer.parseInt(line.split(" ")[1]);
                        if (size <= 0 || size > 12*1024*1024) throw new IOException("Invalid media length");
                        byte[] data = new byte[size];
                        in.readFully(data);
                        if (line.startsWith("@jpeg ")) {
                            Bitmap image = BitmapFactory.decodeByteArray(data,0,size);
                            if (image == null) throw new IOException("JPEG decode failed");
                            log.append("JPEG decoded ").append(image.getWidth()).append("x")
                                    .append(image.getHeight()).append(" bytes=").append(size).append("\n");
                            image.recycle();
                        } else decodeFirstFrame(data,log);
                    } else log.append(line.replace(token,"[redacted]")).append("\n");
                }
            }
            if (!proc.waitFor(4,TimeUnit.SECONDS) || proc.exitValue()!=0)
                throw new IOException("Guest checks failed");
        } finally {
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    // The guest sends the Annex B parameter sets and first IDR only.
    private static void decodeFirstFrame(byte[] sample, StringBuilder log) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        try {
            codec.configure(MediaFormat.createVideoFormat("video/avc",1280,720),null,null,0);
            codec.start();
            int index = codec.dequeueInputBuffer(2_000_000);
            codec.getInputBuffer(index).put(sample);
            codec.queueInputBuffer(index,0,sample.length,0,0);
            codec.queueInputBuffer(codec.dequeueInputBuffer(2_000_000),0,0,1,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int i=0; i<30; i++) {
                index = codec.dequeueOutputBuffer(info,100_000);
                if (index<0) continue;
                MediaFormat format = codec.getOutputFormat(index);
                codec.releaseOutputBuffer(index,false);
                if (info.size<=0) break;
                int w = format.getInteger("width"), h = format.getInteger("height");
                log.append("AVC decoded ").append(w).append("x").append(h)
                        .append(" via ").append(codec.getName()).append("\n");
                if (w!=1280 || h!=720) throw new IOException("Unexpected AVC size");
                return;
            }
            throw new IOException("No decoded AVC frame");
        } finally { codec.release(); }
    }
}
