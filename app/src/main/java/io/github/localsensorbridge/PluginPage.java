package io.github.localsensorbridge;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.content.pm.PackageManager;
import android.content.Context;
import android.content.Intent;
import android.content.ContentValues;
import android.net.Uri;
import android.provider.MediaStore;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.webkit.*;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import io.github.localsensorbridge.SensorServer.ApiException;

/** A private, ephemeral, offline page. Only a random handoff ID crosses Binder. */
public final class PluginPage extends Activity {
    private static final int READY_TIMEOUT_MS = 2100;
    private String origin;
    private static final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private static final class Pending {
        final Map<String, byte[]> files = new HashMap<>();
        final CountDownLatch ready = new CountDownLatch(1);
        volatile boolean readySignalled;
        final AppStore.Release release;
        final String appId;
        final String route;
        volatile boolean routeAccepted;
        volatile boolean expired;
        volatile PluginPage activity;
        boolean ir, nativeCall, session, microphone, camera, webCamera, webMicrophone, filesPick, haptic, dexSession, bluetooth, dexCamera, wasm, modelFiles;
        boolean sensors, location, systemActions;
        DexRunner dex, sessionDex;
        final java.util.Map<String, DexRunner> dexCalls = new java.util.HashMap<>();
        PluginRunner runner;
        byte[] library;
        String sha256;

        Pending(JSONObject spec, PluginRunner runner, AppStore.Release release) throws Exception {
            this.release = release;
            appId = spec.getString("id");
            route = release != null && spec.has("route") ? spec.getJSONObject("route").toString() : "";
            if (spec.has("native")) {
                if (runner == null) throw new ApiException(403, "plugins_disabled");
                this.runner = runner;
                JSONObject backend = spec.getJSONObject("native");
                if (release == null) library = android.util.Base64.decode(backend.getString("base64"), android.util.Base64.NO_WRAP);
                sha256 = backend.getString("sha256");
            }
            if (!spec.getString("id").matches("[a-z0-9][a-z0-9.-]{0,63}"))
                throw new ApiException(400, "invalid_page_id");
            JSONArray caps = spec.getJSONArray("capabilities");
            for (int i = 0; i < caps.length(); i++) {
                switch (caps.getString(i)) {
                    case "ir.transmit" -> ir = true;
                    case "camera", "camera.dex", "camera.web", "microphone.web", "files.pick", "haptic", "bluetooth", "wasm", "model.files",
                            "sensors", "location", "system.actions" -> {
                        if (release == null) throw new ApiException(403, "managed_page_required");
                        dexCamera |= "camera.dex".equals(caps.getString(i));
                        bluetooth |= "bluetooth".equals(caps.getString(i));
                        camera |= "camera".equals(caps.getString(i));
                        webCamera |= "camera.web".equals(caps.getString(i));
                        webMicrophone |= "microphone.web".equals(caps.getString(i));
                        filesPick |= "files.pick".equals(caps.getString(i));
                        haptic |= "haptic".equals(caps.getString(i));
                        sensors |= "sensors".equals(caps.getString(i));
                        location |= "location".equals(caps.getString(i));
                        systemActions |= "system.actions".equals(caps.getString(i));
                        wasm |= "wasm".equals(caps.getString(i));
                        modelFiles |= "model.files".equals(caps.getString(i));
                    }
                    case "native.call" -> nativeCall = true;
                    case "native.session" -> {
                        if (release == null || release.nativeFile == null)
                            throw new ApiException(403, "managed_session_required");
                        session = true;
                    }
                    case "microphone" -> {
                        if (release == null) throw new ApiException(403, "managed_session_required");
                        microphone = true;
                    }
                    case "dex.call", "dex.session" -> {
                        if (runner == null) throw new ApiException(403, "plugins_disabled");
                        if (spec.has("dexModules") && release != null) break;
                        dexSession = "dex.session".equals(caps.getString(i));
                        if (dexSession && release == null) throw new ApiException(403, "managed_session_required");
                        if (release == null && spec.has("native") || !spec.has("dex"))
                            throw new ApiException(400, "invalid_dex_spec");
                        DexRunner target = release == null ? new DexRunner(spec.getJSONObject("dex"), null) :
                                release.pageDex.get("dex");
                        if (dexSession) sessionDex = target;
                        else dex = target;
                    }
                    default -> throw new ApiException(403, "unsupported_capability");
                }
            }
            if (spec.has("dexModules")) {
                if (release == null) throw new ApiException(403, "managed_page_required");
                JSONObject modules = spec.getJSONObject("dexModules");
                for (java.util.Iterator<String> it = modules.keys(); it.hasNext();) {
                    String id = it.next();
                    DexRunner target = release.pageDex.get(id);
                    if (target == null) throw new ApiException(400, "invalid_dex_spec");
                    if ("session".equals(modules.getString(id))) sessionDex = target;
                    else dexCalls.put(id, target);
                }
                dexSession = sessionDex != null;
                if (dexCalls.size() == 1) dex = dexCalls.values().iterator().next();
            }
            if (spec.has("dex") && (dex == null && sessionDex == null || release == null && (nativeCall || ir)))
                throw new ApiException(400, "invalid_dex_spec");
            if (release != null) return;
            JSONObject assets = spec.getJSONObject("files");
            if (!assets.has("index.html") || assets.length() > 32)
                throw new ApiException(400, "invalid_page");
            for (Iterator<String> it = assets.keys(); it.hasNext();) {
                String key = it.next();
                if (!key.matches("[a-zA-Z0-9_-]{1,64}\\.(js|css|html)") || !(assets.get(key) instanceof String))
                    throw new ApiException(400, "invalid_asset");
                files.put(key, assets.getString(key).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    static JSONObject open(Context context, byte[] body, PluginRunner runner, boolean pagesOnly) throws Exception {
        JSONObject spec = new JSONObject(new String(body, StandardCharsets.UTF_8));
        if (spec.has("op")) {
            if (!pagesOnly) throw new ApiException(403, "page_session_required");
            return AppStore.handle(context, spec, runner);
        }
        return launch(context, spec, runner, null);
    }

    private static void startOnForeground(Context context, Intent intent, Pending page, int attempt) {
        if (page.expired) return;
        PluginPage current = foreground.get();
        Activity live = current != null && current.active && !current.isFinishing() && !current.isDestroyed()
                ? current : PageHost.resumed();
        if (live != null && !live.isFinishing() && !live.isDestroyed()) {
            live.startActivity(intent);
            return;
        }
        if (attempt < 20) {
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> startOnForeground(context, intent, page, attempt + 1), 25);
            return;
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    static JSONObject launch(Context context, JSONObject spec, PluginRunner runner,
                             AppStore.Release release) throws Exception {
        Pending page = new Pending(spec, runner, release);
        String id = UUID.randomUUID().toString();
        pending.put(id, page);
        try {
            Intent intent = new Intent(context, PluginPage.class).putExtra("page", id);
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> startOnForeground(context, intent, page, 0));
            if (!page.ready.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new ApiException(504, "page_open_timeout");
            }
            if (release != null) {
                // Wait on the launch worker, outside the store lock. activate rechecks revision.
                if (!page.route.isEmpty() && !page.routeAccepted)
                    throw new ApiException(409, "page_route_unhandled");
                release.diagnostics.awaitCandidateHealth();
                release.activate();
                release.diagnostics.afterScreenshot(page.activity::attachMenu);
            }
            JSONObject result = new JSONObject().put("opened", true);
            if (!page.route.isEmpty()) result.put("routeAccepted", true);
            return result;
        } catch (Exception failure) {
            page.expired = true;
            PluginPage failed = page.activity;
            if (failed != null) {
                if (foreground.get() == failed) foreground.clear();
                failed.runOnUiThread(failed::finish);
            }
            if (release != null) release.diagnostics.error("launch " +
                    (failure instanceof ApiException ? failure.getMessage() : failure.getClass().getSimpleName()));
            throw failure;
        } finally {
            pending.remove(id);
        }
    }

    static volatile boolean showing;
    private static volatile WeakReference<PluginPage> foreground = new WeakReference<>(null);
    private WebView web;
    private PageStreams streams;
    private PageSystem system;
    // WebView does not report when every track has stopped; reserve until this page closes.
    private PermissionRequest webMediaRequest;
    private String mainDocument;
    private AlertDialog webMediaDialog;
    private boolean webPermissionPending, webPermissionResultReady, webMediaGranted, webCameraLocked, webMicrophoneLocked;
    private static final int WEB_MEDIA_REQUEST = 76;
    private FrameLayout root;
    private CameraPreview preview;
    private long started;
    private boolean standalone;
    // Main-thread only. A prepared release has no write or hardware rights until activation.
    private boolean desktopPending;
    private final Runnable desktopTimeout = () -> failDesktop("page_open_timeout");
    private volatile boolean picking;
    private String exportKey;
    private PageFiles pendingFiles;
    private static final String ACCEPTED = "{\"accepted\":true}";
    private static final String DENIED = "{\"error\":\"permission_denied\"}";
    private static final String TAP = "{\"error\":\"tap_required\"}";
    private static final String PERMISSION_PENDING = "{\"error\":\"permission_pending\"}";
    private static final String PERMISSION_BUSY = "{\"error\":\"permission_busy\"}";
    private static final String INVALID = "{\"error\":\"invalid_parameters\"}";

    private boolean tapped() {
        return authorizedPage() && gesture.primary(SystemClock.uptimeMillis());
    }
    private boolean tappedForWebMedia() {
        return authorizedPage() && gesture.webMedia(SystemClock.uptimeMillis());
    }
    private Pending page;
    private final PageGesture gesture = new PageGesture();
    private volatile boolean active;
    private PeripheralFeatures hardware;
    private PeripheralBle ble;
    private final AtomicBoolean bleBusy = new AtomicBoolean();
    private volatile int bleGeneration;
    private DexRunner.Call currentCall;
    private final BluetoothAccess bluetoothAccess = new BluetoothAccess();
    private final PagePermissions permissionGate = new PagePermissions();
    private final DexSessionClient dexSession = new DexSessionClient(this, this::authorizedPage,
            event -> notifyPage("DexSession", event.toString()));
    private NativeSession session;
    private JSONObject latest;
    private boolean sending;

    private void record(String message) {
        if (page.release != null) page.release.diagnostics.error(message);
    }

    private boolean authorizedPage() {
        return active && !page.expired && (page.release == null || page.release.usable());
    }

    private synchronized void stopSession() {
        dexSession.cancel();
        if (session != null) session.cancel();
    }

    private void stopBle() {
        bleGeneration++;
        if (ble != null) ble.cancel();
    }

    // Only one WebView callback in flight. A busy renderer gets the latest snapshot.
    private synchronized void onSession(JSONObject message) {
        if (session == null || !session.id.equals(message.optString("id"))) return;
        if (message.has("error")) record("session " + message.optString("error"));
        latest = message;
        if (!sending) {
            sending = true;
            runOnUiThread(this::sendSession);
        }
    }

    private synchronized void sendSession() {
        if (latest == null || web == null || isDestroyed() || isFinishing()) {
            sending = false;
            return;
        }
        JSONObject message = latest;
        latest = null;
        String state = message.optString("state");
        if ("stopped".equals(state) || "error".equals(state)) session = null;
        web.evaluateJavascript("window.onPhoneHWSession(" + message + ")", ignored -> sendSession());
    }

    private synchronized String control(String action, String payload) {
        if (!page.session || !authorizedPage())
            return "{\"error\":\"inactive\"}";
        if (action == null || payload == null || payload.indexOf(0) >= 0 ||
                payload.getBytes(StandardCharsets.UTF_8).length > 4096 ||
                !Set.of("start","event","pause","resume","stop").contains(action))
            return "{\"error\":\"invalid_parameters\"}";
        boolean start = action.equals("start");
        if (start && session != null) return "{\"error\":\"session_busy\"}";
        if (!start && session == null) return "{\"error\":\"no_session\"}";
        if (start && !Set.of("none","tone","mic").contains(payload))
            return "{\"error\":\"invalid_source\"}";
        if (start || action.equals("resume")) {
            if (!tapped()) return TAP;
            if (start ? payload.equals("mic") : session.usesMic()) {
                if (!page.microphone) return "{\"error\":\"microphone_not_declared\"}";
                String mic = android.Manifest.permission.RECORD_AUDIO;
                if (checkSelfPermission(mic) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    String result = requestNativePermission("MicrophonePermission", mic, 70);
                    // A permission dialog can pause us. Never promise a resumable microphone session.
                    if (!start && PERMISSION_PENDING.equals(result)) session.cancel();
                    return result;
                }
            }
        }
        if (start) {
            session = new NativeSession(payload, this::onSession);
            session.start(page.runner, page.release.nativeFile, page.sha256, this::record);
        } else if (action.equals("stop")) session.stop();
        else if (!session.offer(action, payload)) return "{\"error\":\"session_busy\"}";
        return "{\"accepted\":true,\"id\":\"" + session.id + "\"}";
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        started = SystemClock.elapsedRealtime();
        String handoff = getIntent().getStringExtra("page");
        if (handoff == null && getIntent().getData() != null) {
            String id = getIntent().getData().getLastPathSegment();
            if (id == null || !id.equals(AppShortcut.parse(getIntent().getDataString()))) {
                finish();
                return;
            }
            standalone = true;
            desktopPending = true;
            new Thread(() -> loadInstalled(id), "phonehw-open").start();
            return;
        }
        page = handoff == null ? null : pending.remove(handoff);
        if (page != null && page.release != null) {
            page.release.retain();
            page.release.preparePage(this::retirePage);
        }
        display();
    }

    private void loadInstalled(String id) {
        AppStore.Release release = null;
        try {
            Context app = getApplicationContext();
            release = new AppStore(app,id).current();
            Pending resolved = new Pending(release.spec(),new PluginRunner(app),release);
            runOnUiThread(() -> {
                if (!desktopPending || isDestroyed() || isFinishing() || !resolved.release.usable()) {
                    resolved.release.release();
                    finish();
                    return;
                }
                resolved.release.preparePage(this::retirePage);
                page = resolved;
                try { display(); }
                catch (RuntimeException failure) {
                    failDesktop("page_startup_error");
                    return;
                }
                root.postDelayed(desktopTimeout, READY_TIMEOUT_MS);
            });
        } catch (Exception failure) {
            if (release != null) release.release();
            android.util.Log.w("PhoneHwPage","Installed app unavailable",failure);
            runOnUiThread(() -> {
                if (!desktopPending || isDestroyed() || isFinishing()) return;
                Toast.makeText(this,"工具已卸载或暂时不可用，请到「我的应用」查看",Toast.LENGTH_SHORT).show();
                finish();
            });
        }
    }

    private void failDesktop(String reason) {
        if (!desktopPending) return;
        desktopPending = false;
        if (root != null) root.removeCallbacks(desktopTimeout);
        if (page != null) {
            page.expired = true;
            record("launch " + reason);
        }
        if (active && !isFinishing() && !isDestroyed())
            Toast.makeText(this, "工具启动失败，请到「我的应用」查看", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void activateDesktop() {
        if (!desktopPending || page.expired || !active || isFinishing() || isDestroyed()) return;
        try { page.release.activate(); }
        catch (Exception stale) {
            failDesktop("inactive");
            return;
        }
        desktopPending = false;
        root.removeCallbacks(desktopTimeout);
        attachMenu();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void display() {
        if (page == null) { finish(); return; }
        page.activity = this;
        if (page.expired) { finish(); return; }
        String label = page.appId;
        if (label.length() > 63 || !label.matches("[a-z0-9][a-z0-9-]*[a-z0-9]|[a-z0-9]"))
            label = UUID.nameUUIDFromBytes(label.getBytes(StandardCharsets.UTF_8)) + ".app";
        origin = "https://" + label + (page.release == null ? ".inline" : "") + ".phonehw.invalid/";
        hardware = new PeripheralFeatures(this);
        if (page.bluetooth) ble = new PeripheralBle(getApplicationContext());
        // The host menu must never count as a page gesture for hardware or grant requests.
        web = new WebView(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_UP && authorizedPage())
                    gesture.tap(SystemClock.uptimeMillis());
                return super.dispatchTouchEvent(event);
            }
        };
        root = new FrameLayout(this);
        if (page.camera) web.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        root.addView(web);
        setContentView(root);
        if (standalone) {
            String title = page.release.manifest.optJSONObject("phonehw").optString("title",page.appId);
            setTaskDescription(new android.app.ActivityManager.TaskDescription(title));
        }
        getWindow().getInsetsController().hide(WindowInsets.Type.systemBars());
        getWindow().getInsetsController().setSystemBarsBehavior(
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        WebSettings settings = web.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setJavaScriptEnabled(true);
        if (page.webCamera || page.webMicrophone) settings.setMediaPlaybackRequiresUserGesture(false);
        if (page.sensors || page.location)
            streams = new PageStreams(this, permissionGate, this::authorizedPage, json -> notifyPage("Stream", json));
        if (page.systemActions)
            system = new PageSystem(this, this::authorizedPage, json -> notifyPage("System", json));
        web.addJavascriptInterface(new Port(), "PhoneHW");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                requestWebMedia(request);
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                if (request == webMediaRequest) cancelWebMedia(false);
            }
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                    record("console " + m.lineNumber() + " " + m.message());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                gesture.clear();
                mainDocument = url;
                if (webMediaRequest != null) cancelWebMedia(true);
                if (streams != null) streams.stopAll();
                if (system != null) system.pause();
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                String url = req.getUrl().toString();
                String key = url.startsWith(origin) ? url.substring(origin.length()).split("[?#]", 2)[0] : "";
                if (key.equals("favicon.ico")) return new WebResourceResponse("image/x-icon", null,
                        204, "No Content", Map.of(), new ByteArrayInputStream(new byte[0]));
                byte[] bytes = page.files.get(key);
                InputStream stream = bytes == null ? null : new ByteArrayInputStream(bytes);
                Path file = null;
                if (key.equals(PageBootstrap.FILE)) stream = new ByteArrayInputStream(PageBootstrap.SCRIPT);
                else if (page.release != null) {
                    file = key.startsWith("models/") ?
                            (page.modelFiles ? page.release.modelResource(key) : null) : page.release.resource(key);
                    if (file != null) {
                        try { stream = Files.newInputStream(file); }
                        catch (IOException ignored) { /* report 404 */ }
                    }
                    if (stream == null) record("404 " + (key.isEmpty() ? "(invalid origin)" : key));
                }
                if (key.equals("index.html") && stream != null) {
                    try { stream = PageBootstrap.inject(stream); }
                    catch (IOException failure) {
                        try { stream.close(); } catch (IOException ignored) { }
                        record("failed to load index.html");
                        stream = null;
                    }
                }
                String mime = key.endsWith(".js") ? "text/javascript" :
                        key.endsWith(".css") ? "text/css" : key.endsWith(".html") ? "text/html" :
                        key.endsWith(".wasm") ? "application/wasm" :
                        key.endsWith(".png") ? "image/png" : key.endsWith(".webp") ? "image/webp" :
                        key.endsWith(".jpg") || key.endsWith(".jpeg") ? "image/jpeg" : "application/octet-stream";
                boolean imported = key.startsWith("library/") || key.startsWith("imports/") || key.startsWith("files/") || key.startsWith("models/");
                if (imported && !mime.startsWith("image/")) mime = "application/octet-stream";
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                headers.put("Content-Security-Policy", "default-src 'none'; script-src 'self'" +
                        (page.wasm ? " 'wasm-unsafe-eval'" : "") +
                        (page.release == null ? "" : "; connect-src 'self'") +
                        "; style-src 'self'; img-src 'self' data:; media-src 'self' blob:; base-uri 'none'; form-action 'none'; frame-src 'none'");
                headers.put("X-Content-Type-Options", "nosniff");
                String range = null;
                for (Map.Entry<String, String> h : req.getRequestHeaders().entrySet())
                    if (h.getKey().equalsIgnoreCase("Range")) range = h.getValue();
                if (file != null && stream != null && !key.equals("index.html")) {
                    try {
                        long size = Files.size(file);
                        headers.put("Accept-Ranges", "bytes");
                        if (range != null) {
                            ResourceRange selected = ResourceRange.parse(range, size);
                            stream.close();
                            if (selected == null) {
                                headers.put("Content-Range", "bytes */" + size);
                                return new WebResourceResponse("application/octet-stream", null, 416,
                                        "Range Not Satisfiable", headers, new ByteArrayInputStream(new byte[0]));
                            }
                            stream = selected.open(file);
                            headers.put("Content-Range", "bytes " + selected.start + "-" + selected.end + "/" + size);
                            headers.put("Content-Length", Long.toString(selected.length()));
                            return new WebResourceResponse(mime, mime.startsWith("text/") ? "UTF-8" : null,
                                    206, "Partial Content", headers, stream);
                        }
                        headers.put("Content-Length", Long.toString(size));
                    } catch (IOException failure) {
                        try { stream.close(); } catch (IOException ignored) { }
                        stream = null;
                    }
                }
                return new WebResourceResponse(mime, mime.startsWith("text/") ? "UTF-8" : null,
                        stream == null ? 404 : 200, stream == null ? "Missing" : "OK", headers,
                        stream == null ? new ByteArrayInputStream(new byte[0]) : stream);
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (page.release == null && url.equals(origin + "index.html")) page.ready.countDown();
            }
        });
        web.loadUrl(origin + "index.html");
    }

    private void retirePage() {
        new android.os.Handler(getMainLooper()).post(() -> {
            stopSession();
            finish();
        });
    }

    private void attachMenu() {
        if (isFinishing() || isDestroyed() || page.expired || page.camera || !page.release.usable()) return;
        ToolMenu.attach(this, root, this::showToolMenu);
    }

    private void showToolMenu() {
        gesture.clear();
        if (!authorizedPage()) {
            Toast.makeText(this, "工具尚未激活，请稍后再试", Toast.LENGTH_SHORT).show();
            return;
        }
        String title = page.release.manifest.optJSONObject("phonehw").optString("title", page.appId);
        new AlertDialog.Builder(this).setTitle(title + " · " + page.release.version)
                .setItems(new String[]{"问 AI", "让 AI 修改", "添加到桌面", "版本与授权"}, (dialog, which) -> {
                    if (!authorizedPage()) return;
                    if (which < 2) prepareDraft(which == 1);
                    else if (which == 2) PhoneApps.pin(this, page.appId, title);
                    else ToolMenu.show(this, page.appId, title, () -> {});
                })
                .setNegativeButton("取消", null).show();
    }

    private void prepareDraft(boolean edit) {
        // A stalled renderer must not prevent asking for repairs. Both callbacks run on the UI thread.
        java.util.concurrent.atomic.AtomicBoolean consumed = new java.util.concurrent.atomic.AtomicBoolean();
        ValueCallback<String> show = raw -> {
            if (consumed.compareAndSet(false, true) && authorizedPage())
                ToolMenu.draft(this, page.appId, page.release, edit, raw);
        };
        root.postDelayed(() -> show.onReceiveValue(null), 450);
        web.evaluateJavascript("(()=>{try{const c=window.phonehwContext?.();"
                + "return c && JSON.stringify(c).length<=" + ToolDraft.MAX_CONTEXT
                + "?c:null}catch{return null}})()", show);
    }

    @Override protected void onResume() {
        super.onResume();
        if (page != null && page.release != null && page.release.retired()) {
            finish();
            return;
        }
        if (standalone && !desktopPending && page != null && !page.release.usable()) {
            recreate();
            return;
        }
        foreground = new WeakReference<>(this);
        active = true;
        showing = true;
        if (web != null) {
            web.onResume();
            web.evaluateJavascript("window.__phonehwVisibility?.(false)", null);
        }
        if (streams != null) streams.deliverPermissionResult();
        if (webPermissionResultReady) completeWebMedia();
        if (page != null && authorizedPage()) permissionGate.drain(this::notifyPage);
    }
    @Override protected void onPause() {
        if (foreground.get() == this) foreground.clear();
        active = false;
        if (streams != null) streams.stopAll();
        if (system != null) system.pause();
        if (desktopPending) failDesktop("launch_cancelled");
        stopBle();
        stopSession();
        stopCamera();
        gesture.clear();
        if (!webPermissionPending) cancelWebMedia(true);
        if (web != null) {
            web.evaluateJavascript("window.__phonehwVisibility?.(true)", null);
            web.onPause();
            if (webMediaGranted && !webPermissionPending) closeWebMediaPage();
        }
        super.onPause();
    }
    @Override protected void onStop() {
        super.onStop();
        // A system permission dialog can pause the activity without stopping it.
        if (webMediaGranted) closeWebMediaPage();
        else cancelWebMedia(true);
    }

    private void closePageServices() {
        if (streams != null) streams.close();
        if (system != null) system.close();
    }

    private void closeWebMediaPage() {
        closePageServices();
        cancelWebMedia(true);
        if (web != null) {
            // Destroying the renderer ends even tracks that the page did not stop itself.
            root.removeView(web);
            web.removeJavascriptInterface("PhoneHW");
            web.destroy();
            web = null;
        }
        releaseWebMediaLocks();
        finish();
    }
    @Override protected void onDestroy() {
        gesture.clear();
        closePageServices();
        cancelWebMedia(true);
        stopBle();
        stopSession();
        stopCamera();
        if (currentCall != null) currentCall.cancel();
        if (pendingFiles != null) {
            try { pendingFiles.close(); }
            catch (IOException e) { record("file_cleanup_failed"); }
        }
        if (web != null) {
            web.removeJavascriptInterface("PhoneHW");
            web.destroy();
            web = null;
        }
        releaseWebMediaLocks();
        if (page != null && page.release != null) page.release.release();
        showing = foreground.get() != null;
        super.onDestroy();
    }

    private void notifyPage(String name, String json) {
        if (web != null && !isDestroyed() && !isFinishing())
            web.evaluateJavascript("window.onPhoneHW" + name + "?.(" + json + ")",null);
    }

    private void stopCamera() {
        if (preview == null) return;
        CameraPreview old = preview;
        preview = null;
        old.close();
        notifyPage("Camera","{\"state\":\"stopped\"}");
    }

    private static RectF cameraViewport(String payload) throws Exception {
        if (payload == null || payload.isEmpty()) return new RectF(0,0,1,1);
        if (payload.length() > 512) throw new IllegalArgumentException();
        JSONObject args = new JSONObject(payload);
        if (!args.has("viewport")) return new RectF(0,0,1,1);
        JSONArray box = args.getJSONArray("viewport");
        RectF rect = new RectF((float) box.getDouble(0), (float) box.getDouble(1),
                (float) box.getDouble(2), (float) box.getDouble(3));
        if (box.length() != 4 || !(rect.left >= 0 && rect.top >= 0 && rect.right <= 1 && rect.bottom <= 1 &&
                rect.width() > 0 && rect.height() > 0)) throw new IllegalArgumentException();
        return rect;
    }

    private void startCamera(String shader, RectF viewport) {
        if (!authorizedPage() || isDestroyed() || isFinishing()) return;
        if (preview != null) return;
        try {
            preview = new CameraPreview(this,root,shader,event -> {
                if (preview == null) return;
                if (event.has("error")) {
                    record("camera " + event.optString("error"));
                    stopCamera();
                }
                notifyPage("Camera",event.toString());
            });
            preview.viewport(viewport);
            preview.start();
        } catch (RuntimeException e) {
            stopCamera();
            notifyPage("Camera","{\"state\":\"error\",\"error\":\"camera_unavailable\"}");
        }
    }

    private void confirmAction(String name, String description, boolean allowed) {
        if (!authorizedPage() || isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle(allowed ? "撤销无界面调用授权？" : "允许无界面调用？")
                .setMessage(page.appId + "  ·  " + page.release.version + "\n" + name + "\n\n" + description +
                        "\n\n授权后，本机助手可在不打开页面时调用此动作。其他动作需单独授权。请仅授权可信代码。更新或回滚后需要重新授权。")
                .setNegativeButton("取消", null)
                .setPositiveButton(allowed ? "撤销" : "允许", (dialog,which) -> {
                    if (!authorizedPage()) return;
                    try {
                        page.release.grant(name,!allowed);
                        Toast.makeText(this,allowed ? "已撤销" : "已允许",Toast.LENGTH_SHORT).show();
                        notifyPage("Grant","{\"action\":" + JSONObject.quote(name) + ",\"allowed\":" + !allowed + "}");
                    } catch (Exception e) { record("grant_failed"); }
                }).show();
    }

    private void requestWebMedia(PermissionRequest request) {
        String[] resources = request.getResources();
        String requestedOrigin = request.getOrigin() == null ? null : request.getOrigin().toString();
        if (page.release == null || !authorizedPage() || web == null ||
                !WebMediaPolicy.isRoute(origin, mainDocument, web.getUrl()) ||
                !WebMediaPolicy.allowed(origin.substring(0, origin.length() - 1), requestedOrigin,
                        resources, page.webCamera, page.webMicrophone)) {
            record("web_media policy_blocked");
            request.deny();
            return;
        }
        if (webMediaRequest != null || webPermissionPending || !permissionGate.begin(WEB_MEDIA_REQUEST)) {
            record("web_media permission_busy");
            request.deny();
            return;
        }
        if (!tappedForWebMedia()) {
            permissionGate.finish(WEB_MEDIA_REQUEST);
            record("web_media tap_required");
            Toast.makeText(this, "请再次点按相机或麦克风的开启按钮", Toast.LENGTH_SHORT).show();
            request.deny();
            return;
        }
        webMediaRequest = request;
        boolean video = Arrays.asList(resources).contains(WebMediaPolicy.VIDEO);
        boolean audio = Arrays.asList(resources).contains(WebMediaPolicy.AUDIO);
        String title = page.release.manifest.optJSONObject("phonehw").optString("title", page.appId);
        String devices = video && audio ? "相机和麦克风" : video ? "相机" : "麦克风";
        webMediaDialog = new AlertDialog.Builder(this).setTitle("允许使用" + devices + "？")
                .setMessage(title + " 请求使用" + devices + "。仅在此页面打开期间允许，离开页面后停止。")
                .setNegativeButton("拒绝", (dialog, which) -> cancelWebMedia(true))
                .setPositiveButton("允许", (dialog, which) -> {
                    webMediaDialog = null;
                    if (webMediaRequest != request) return;
                    if (!authorizedPage() || web == null || !WebMediaPolicy.isRoute(origin, mainDocument, web.getUrl())) {
                        cancelWebMedia(true);
                        return;
                    }
                    ArrayList<String> missing = new ArrayList<>();
                    if (video && !cameraGranted()) missing.add(android.Manifest.permission.CAMERA);
                    if (audio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED)
                        missing.add(android.Manifest.permission.RECORD_AUDIO);
                    if (missing.isEmpty()) completeWebMedia();
                    else try {
                        webPermissionPending = true;
                        requestPermissions(missing.toArray(new String[0]), WEB_MEDIA_REQUEST);
                    } catch (RuntimeException failure) {
                        webPermissionPending = false;
                        cancelWebMedia(true);
                    }
                }).setOnCancelListener(dialog -> cancelWebMedia(true)).create();
        try { webMediaDialog.show(); }
        catch (RuntimeException unavailable) {
            record("web_media permission_unavailable");
            cancelWebMedia(true);
        }
    }

    private void completeWebMedia() {
        webPermissionResultReady = false;
        PermissionRequest request = webMediaRequest;
        if (request == null) return;
        String[] resources = request.getResources();
        boolean video = Arrays.asList(resources).contains(WebMediaPolicy.VIDEO);
        boolean audio = Arrays.asList(resources).contains(WebMediaPolicy.AUDIO);
        if (!authorizedPage() || isFinishing() || isDestroyed() || web == null ||
                !WebMediaPolicy.isRoute(origin, mainDocument, web.getUrl()) ||
                video && !cameraGranted() || audio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            cancelWebMedia(true);
            return;
        }
        boolean acquireCamera = video && !webCameraLocked;
        boolean acquireMicrophone = audio && !webMicrophoneLocked;
        if (acquireCamera) {
            if (MediaFeatures.CAMERA_LOCK.isHeldByCurrentThread() || !MediaFeatures.CAMERA_LOCK.tryLock()) {
                cancelWebMedia(true);
                Toast.makeText(this, "相机正在使用中", Toast.LENGTH_SHORT).show();
                return;
            }
            webCameraLocked = true;
        }
        if (acquireMicrophone) {
            if (MediaFeatures.MICROPHONE_LOCK.isHeldByCurrentThread() || !MediaFeatures.MICROPHONE_LOCK.tryLock()) {
                if (acquireCamera) releaseWebCamera();
                cancelWebMedia(true);
                Toast.makeText(this, "麦克风正在使用中", Toast.LENGTH_SHORT).show();
                return;
            }
            webMicrophoneLocked = true;
        }
        webMediaRequest = null;
        permissionGate.finish(WEB_MEDIA_REQUEST);
        try {
            request.grant(resources);
            webMediaGranted = true;
        }
        catch (RuntimeException failure) {
            if (acquireMicrophone) releaseWebMicrophone();
            if (acquireCamera) releaseWebCamera();
        }
    }

    private void cancelWebMedia(boolean deny) {
        PermissionRequest request = webMediaRequest;
        // A cancelled WebView request does not dismiss Android's outstanding dialog.
        if (!webPermissionPending) permissionGate.finish(WEB_MEDIA_REQUEST);
        webMediaRequest = null;
        webPermissionResultReady = false;
        if (webMediaDialog != null) {
            AlertDialog dialog = webMediaDialog;
            webMediaDialog = null;
            dialog.dismiss();
        }
        if (deny && request != null) request.deny();
    }

    private void releaseWebMediaLocks() {
        releaseWebMicrophone();
        releaseWebCamera();
    }

    private void releaseWebMicrophone() {
        if (webMicrophoneLocked) {
            webMicrophoneLocked = false;
            MediaFeatures.MICROPHONE_LOCK.unlock();
        }
    }

    private void releaseWebCamera() {
        if (webCameraLocked) {
            webCameraLocked = false;
            MediaFeatures.CAMERA_LOCK.unlock();
        }
    }

    private static final int DEX_CAMERA_REQUEST = 75;

    private boolean cameraGranted() {
        return checkSelfPermission(android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void permissionResult(String event, String error) {
        deliverPermissionResult(event, error == null ? "{\"granted\":true}" :
                "{\"granted\":false,\"error\":" + JSONObject.quote(error) + "}");
    }

    private void deliverPermissionResult(String event, String json) {
        if (page == null || page.expired || (page.release != null && !page.release.usable())) return;
        if (!active) {
            permissionGate.defer(event, json);
        } else notifyPage(event, json);
    }

    private String requestNativePermission(String event, String permission, int code) {
        if (!permissionGate.begin(code)) return PERMISSION_BUSY;
        runOnUiThread(() -> {
            if (!authorizedPage() || isFinishing() || isDestroyed()) {
                permissionGate.finish(code);
                permissionResult(event, "inactive");
                return;
            }
            if (checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                permissionGate.finish(code);
                permissionResult(event, null);
                return;
            }
            try { requestPermissions(new String[]{permission}, code); }
            catch (RuntimeException e) {
                permissionGate.finish(code);
                permissionResult(event, "permission_unavailable");
            }
        });
        return PERMISSION_PENDING;
    }

    private String requestNativeBluetooth() {
        if (!permissionGate.begin(BluetoothAccess.REQUEST)) return PERMISSION_BUSY;
        runOnUiThread(() -> {
            if (!authorizedPage() || isFinishing() || isDestroyed()) {
                permissionGate.finish(BluetoothAccess.REQUEST);
                permissionResult("Bluetooth", "inactive");
                return;
            }
            bluetoothAccess.request(this, json -> {
                permissionGate.finish(BluetoothAccess.REQUEST);
                deliverPermissionResult("Bluetooth", json);
            });
        });
        return PERMISSION_PENDING;
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (streams != null) streams.permissionResult(code, grants);
        if (code == WEB_MEDIA_REQUEST && webPermissionPending) {
            webPermissionPending = false;
            if (webMediaRequest == null) {
                permissionGate.finish(code);
                return;
            }
            webPermissionResultReady = true;
            if (active) completeWebMedia();
        }
        if (code == DEX_CAMERA_REQUEST || code == 72 || code == 70) {
            if (!permissionGate.finish(code)) return;
            boolean camera = code != 70;
            boolean granted = camera ? cameraGranted() : checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED;
            permissionResult(camera ? "CameraPermission" : "MicrophonePermission",
                    granted ? null : grants == null || grants.length == 0 ? "permission_cancelled" :
                            camera ? "camera_denied" : "microphone_denied");
        }
        bluetoothAccess.result(this, code, grants);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code,result,data);
        if (!picking || (code != 71 && code != 73)) return;
        String key = exportKey;
        if ((code == 73) != (key != null)) return;
        exportKey = null;
        String event = key == null ? "File" : "Save";
        if (result != RESULT_OK || data == null || data.getData() == null) {
            picking = false;
            if (page.release.usable()) notifyPage(event,"{\"error\":\"cancelled\"}");
            return;
        }
        android.net.Uri uri = data.getData();
        new Thread(() -> {
            JSONObject reply = new JSONObject();
            try {
                if (!"content".equals(uri.getScheme()) || !page.release.usable()) throw new IOException();
                if (key != null) {
                    try (var out = getContentResolver().openOutputStream(uri, "wt")) {
                        PageFiles.export(page.release, key, out);
                    }
                    reply.put("saved", true).put("path", key);
                } else {
                    String mime = getContentResolver().getType(uri);
                    String ext = "image/png".equals(mime) ? "png" : "image/jpeg".equals(mime) ? "jpg" :
                            "image/webp".equals(mime) ? "webp" : "bin";
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException();
                        reply.put("path",page.release.importFile(in,ext)).put("mime",mime);
                    }
                }
            } catch (Exception e) {
                try { reply.put("error",e instanceof ApiException ? e.getMessage() :
                        key == null ? "import_failed" : "export_failed"); }
                catch (org.json.JSONException ignored) { }
            }
            runOnUiThread(() -> {
                picking = false;
                if (page.release.usable()) notifyPage(event,reply.toString());
            });
        },"phonehw-document").start();
    }

    private Vibrator pageVibrator() {
        VibratorManager manager = getSystemService(VibratorManager.class);
        return manager == null ? null : manager.getDefaultVibrator();
    }

    private final class Port {
        // Only expose hardware hints for this managed page's declared capabilities.
        @JavascriptInterface public String hardware(String capability) {
            if (page.release == null || capability == null) return DENIED;
            if (!authorizedPage()) return "{\"error\":\"inactive\"}";
            try {
                PackageManager pm = getPackageManager();
                boolean present;
                switch (capability) {
                    case "sensors" -> {
                        if (!page.sensors) return DENIED;
                        present = streams != null && streams.hasSupportedSensor();
                    }
                    case "location" -> {
                        if (!page.location) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_LOCATION);
                    }
                    case "camera" -> {
                        if (!page.camera) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA);
                    }
                    case "camera.web" -> {
                        if (!page.webCamera) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
                    }
                    case "microphone.web" -> {
                        if (!page.webMicrophone) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
                    }
                    case "camera.dex" -> {
                        if (!page.dexCamera) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
                    }
                    case "microphone" -> {
                        if (!page.microphone) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
                    }
                    case "bluetooth" -> {
                        if (!page.bluetooth) return DENIED;
                        present = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
                                || pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
                    }
                    case "ir.transmit" -> {
                        if (!page.ir) return DENIED;
                        android.hardware.ConsumerIrManager ir = getSystemService(android.hardware.ConsumerIrManager.class);
                        present = ir != null && ir.hasIrEmitter();
                    }
                    case "haptic" -> {
                        if (!page.haptic) return DENIED;
                        Vibrator vibrator = pageVibrator();
                        present = vibrator != null && vibrator.hasVibrator();
                    }
                    default -> { return DENIED; }
                }
                return present ? "{\"present\":true}" : "{\"present\":false}";
            } catch (RuntimeException | LinkageError error) {
                return "{\"error\":\"hardware_probe_failed\"}";
            }
        }
        @JavascriptInterface public String stream(String action, String payload) {
            String type = PageStreams.type(payload);
            if (type == null || !("start".equals(action) || "stop".equals(action))) return INVALID;
            if (streams == null || page.release == null || !authorizedPage() ||
                    ("location".equals(type) ? !page.location : !page.sensors)) return DENIED;
            if ("start".equals(action)) {
                boolean allowed = "location".equals(type) ? tapped() : gesture.sensor(type, SystemClock.uptimeMillis());
                if (!allowed) return TAP;
            }
            return streams.control(action, payload);
        }

        @JavascriptInterface public String system(String action, String payload, String requestId) {
            if (system == null || !page.systemActions || page.release == null || !authorizedPage()) return DENIED;
            if (action == null || action.length() > 32 || payload == null || payload.length() > 8192 ||
                    requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,64}")) return INVALID;
            if (!tapped()) return TAP;
            runOnUiThread(() -> {
                if (!authorizedPage() || isFinishing() || isDestroyed()) return;
                JSONObject result = system.call(action, payload, page.release);
                try {
                    notifyPage("System", new JSONObject().put("requestId", requestId)
                            .put("action", action).put("result", result).toString());
                } catch (org.json.JSONException invalid) { record("system_result_failed"); }
            });
            return ACCEPTED;
        }

        @JavascriptInterface public String requestCamera() {
            if (!page.dexCamera) return DENIED;
            if (!tapped()) return TAP;
            String result = requestNativePermission("CameraPermission", android.Manifest.permission.CAMERA, DEX_CAMERA_REQUEST);
            return PERMISSION_PENDING.equals(result) ? ACCEPTED : result;
        }

        @JavascriptInterface public String requestBluetooth() {
            if (!page.bluetooth || page.release == null) return DENIED;
            if (!BluetoothAccess.legacyDeclared(PluginPage.this)) return "{\"error\":\"bluetooth_not_declared\"}";
            if (!tapped()) return TAP;
            String result = requestNativeBluetooth();
            return PERMISSION_PENDING.equals(result) ? ACCEPTED : result;
        }

        @JavascriptInterface public String ble(String action, String payload, String requestId) {
            if (page == null || !page.bluetooth || page.release == null || !authorizedPage()) return DENIED;
            if (requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,64}")) return INVALID;
            Map<String, String> query = PageBleArgs.query(action, payload);
            if (query == null) return INVALID;
            if (!BluetoothAccess.legacyDeclared(PluginPage.this)) return "{\"error\":\"bluetooth_not_declared\"}";
            if (!tapped()) return TAP;
            if (!BluetoothAccess.granted(PluginPage.this)) return requestNativeBluetooth();
            if (ble == null || !bleBusy.compareAndSet(false, true)) return "{\"error\":\"ble_busy\"}";
            final int generation = bleGeneration;
            ble.reset();
            new Thread(() -> {
                JSONObject result;
                try {
                    result = switch (action) {
                        case "scan" -> ble.scan(Integer.parseInt(query.get("seconds")));
                        case "services" -> ble.services(query);
                        case "read" -> new JSONObject().put("value_base64", PeripheralFeatures.base64(ble.read(query)));
                        default -> throw new IllegalStateException();
                    };
                } catch (ApiException e) {
                    result = bleError(e.getMessage());
                } catch (SecurityException e) {
                    result = bleError("permission_denied");
                } catch (Exception e) {
                    result = bleError("ble_failed");
                } finally {
                    bleBusy.set(false);
                }
                JSONObject finalResult = result;
                runOnUiThread(() -> {
                    if (generation != bleGeneration || !authorizedPage() || isFinishing() || isDestroyed()) return;
                    try {
                        notifyPage("Ble", new JSONObject().put("requestId", requestId)
                                .put("action", action).put("result", finalResult).toString());
                    } catch (org.json.JSONException invalid) {
                        record("ble_result_failed");
                    }
                });
            }, "phonehw-ble").start();
            return ACCEPTED;
        }

        private JSONObject bleError(String error) {
            try {
                return new JSONObject().put("error", error == null || error.isEmpty() ? "ble_failed" : error);
            } catch (org.json.JSONException impossible) {
                return new JSONObject();
            }
        }

        @JavascriptInterface public String dexSession(String action, String payload) {
            if (!page.dexSession || !authorizedPage()) return DENIED;
            if ("start".equals(action)) {
                if (dexSession.busy()) return "{\"error\":\"session_busy\"}";
                if (payload == null || payload.length() > 8192 ||
                        payload.getBytes(StandardCharsets.UTF_8).length > 8192) return INVALID;
                if (page.bluetooth && !BluetoothAccess.legacyDeclared(PluginPage.this))
                    return "{\"error\":\"bluetooth_not_declared\"}";
                if (!tapped()) return TAP;
                if (page.dexCamera && !cameraGranted())
                    return requestNativePermission("CameraPermission", android.Manifest.permission.CAMERA, DEX_CAMERA_REQUEST);
                if (page.bluetooth && !BluetoothAccess.granted(PluginPage.this))
                    return requestNativeBluetooth();
            }
            return dexSession.control(page.sessionDex, action, payload, page.dexCamera);
        }

        @JavascriptInterface public String grantAction(String name) {
            if (page.release == null) return DENIED;
            if (!tapped()) return TAP;
            try {
                JSONObject action = page.release.action(name);
                if (action == null) return DENIED;
                String description = ("native.ir".equals(action.optString("effect")) ?
                        "此操作会实际发射红外信号，无法确认设备是否收到。\n" : "") + action.getString("description");
                boolean allowed = page.release.allowed(name);
                runOnUiThread(() -> confirmAction(name,description,allowed));
                return ACCEPTED;
            } catch (Exception e) { return DENIED; }
        }

        @JavascriptInterface public String pickFile(String mime) {
            if (!page.filesPick) return DENIED;
            if (!tapped()) return TAP;
            if (mime == null || !mime.matches("[A-Za-z0-9.*+-]{1,64}/[A-Za-z0-9.*+-]{1,96}")) return INVALID;
            return document(null, mime, null);
        }

        @JavascriptInterface public String saveFile(String path, String mime, String name) {
            if (!page.filesPick) return DENIED;
            if (!tapped()) return TAP;
            if (!PageFiles.saveAs(mime, name) || PageFiles.source(page.release, path) == null) return INVALID;
            return document(path, mime, name);
        }

        private synchronized String document(String key, String mime, String name) {
            if (picking) return "{\"error\":\"picker_busy\"}";
            picking = true;
            runOnUiThread(() -> {
                if (!authorizedPage()) { picking = false; return; }
                if (key != null && webMediaGranted) {
                    confirmMediaDownload(key, mime, name);
                    return;
                }
                exportKey = key;
                try {
                    Intent intent = new Intent(key == null ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType(mime);
                    if (key != null) intent.putExtra(Intent.EXTRA_TITLE, name);
                    startActivityForResult(intent, key == null ? 71 : 73);
                } catch (RuntimeException e) {
                    exportKey = null;
                    picking = false;
                    notifyPage(key == null ? "File" : "Save","{\"error\":\"picker_unavailable\"}");
                }
            });
            return ACCEPTED;
        }

        private void confirmMediaDownload(String key, String mime, String name) {
            try {
                new AlertDialog.Builder(PluginPage.this)
                        .setTitle("保存文件")
                        .setMessage("文件：" + name + "\n保存到：下载/DSH Pod")
                        .setNegativeButton("取消", (dialog, which) -> cancelMediaDownload())
                        .setOnCancelListener(dialog -> cancelMediaDownload())
                        .setPositiveButton("保存", (dialog, which) -> {
                            if (!authorizedPage() || page == null || page.release == null ||
                                    PageFiles.source(page.release, key) == null) {
                                picking = false;
                                if (page != null && page.release != null && page.release.usable())
                                    notifyPage("Save", "{\"error\":\"export_failed\"}");
                                return;
                            }
                            AppStore.Release release = page.release;
                            new Thread(() -> {
                                String result;
                                try {
                                    PageDownload.save(new PageDownload.Store<Uri>() {
                                        public Uri create() {
                                            ContentValues values = new ContentValues();
                                            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                                            values.put(MediaStore.Downloads.MIME_TYPE, mime);
                                            values.put(MediaStore.Downloads.RELATIVE_PATH,
                                                    android.os.Environment.DIRECTORY_DOWNLOADS + "/DSH Pod");
                                            values.put(MediaStore.Downloads.IS_PENDING, 1);
                                            return getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                                        }
                                        public java.io.OutputStream open(Uri uri) throws Exception {
                                            return getContentResolver().openOutputStream(uri, "w");
                                        }
                                        public void publish(Uri uri) throws Exception {
                                            if (!release.usable()) throw new IOException("inactive");
                                            ContentValues values = new ContentValues();
                                            values.put(MediaStore.Downloads.IS_PENDING, 0);
                                            if (getContentResolver().update(uri, values, null, null) != 1)
                                                throw new IOException("publish failed");
                                        }
                                        public void delete(Uri uri) { getContentResolver().delete(uri, null, null); }
                                    }, out -> PageFiles.export(release, key, out));
                                    result = new JSONObject().put("saved", true).put("path", key).toString();
                                } catch (Exception e) {
                                    result = "{\"error\":\"export_failed\"}";
                                }
                                String reply = result;
                                runOnUiThread(() -> {
                                    picking = false;
                                    if (release.usable()) notifyPage("Save", reply);
                                });
                            }, "phonehw-download").start();
                        }).show();
            } catch (RuntimeException unavailable) {
                picking = false;
                notifyPage("Save", "{\"error\":\"picker_unavailable\"}");
            }
        }

        private void cancelMediaDownload() {
            if (!picking) return;
            picking = false;
            if (page != null && page.release != null && page.release.usable())
                notifyPage("Save", "{\"error\":\"cancelled\"}");
        }

        @JavascriptInterface public String haptic(int ms) {
            if (!page.haptic) return DENIED;
            if (ms < 1 || ms > 200) return INVALID;
            if (!authorizedPage() || !gesture.haptic(SystemClock.uptimeMillis())) return TAP;
            try {
                Vibrator vibrator = pageVibrator();
                if (vibrator == null || !vibrator.hasVibrator()) return "{\"error\":\"vibrator_unavailable\"}";
                vibrator.vibrate(VibrationEffect.createOneShot(ms,VibrationEffect.DEFAULT_AMPLITUDE));
                return ACCEPTED;
            } catch (SecurityException denied) {
                return DENIED;
            } catch (RuntimeException unavailable) {
                return "{\"error\":\"vibrator_unavailable\"}";
            }
        }

        @JavascriptInterface public String camera(String action, String payload) {
            if (!page.camera) return DENIED;
            if (!authorizedPage()) return "{\"error\":\"inactive\"}";
            if ("stop".equals(action)) runOnUiThread(PluginPage.this::stopCamera);
            else if ("start".equals(action)) {
                if (!tapped()) return TAP;
                String shader = readAsset("assets/filter.glsl");
                if (shader.isEmpty()) return INVALID;
                try {
                    RectF viewport = cameraViewport(payload);
                    if (!cameraGranted())
                        return requestNativePermission("CameraPermission", android.Manifest.permission.CAMERA, 72);
                    runOnUiThread(() -> startCamera(shader,viewport));
                } catch (Exception e) { return INVALID; }
            } else if ("viewport".equals(action)) {
                try {
                    RectF viewport = cameraViewport(payload);
                    runOnUiThread(() -> {
                        if (authorizedPage() && preview != null) preview.viewport(viewport);
                    });
                } catch (Exception e) { return INVALID; }
            } else if ("filter".equals(action)) {
                try {
                    if (payload == null || payload.length() > 512) return INVALID;
                    JSONObject args = new JSONObject(payload);
                    int mode = args.getInt("mode");
                    float amount = (float)args.getDouble("amount");
                    if (mode < 0 || mode > 255 || !(amount >= 0 && amount <= 1)) return INVALID;
                    runOnUiThread(() -> { if (authorizedPage() && preview != null) preview.filter(mode,amount); });
                } catch (Exception e) { return INVALID; }
            } else return INVALID;
            return ACCEPTED;
        }

        @JavascriptInterface public String session(String action, String payload) {
            return control(action, payload);
        }

        @JavascriptInterface public void close() { runOnUiThread(PluginPage.this::finish); }

        @JavascriptInterface public String openRoute() {
            return page.expired ? "" : page.route;
        }

        @JavascriptInterface public void acceptRoute() {
            if (!page.expired && !page.readySignalled && !page.route.isEmpty()) page.routeAccepted = true;
        }

        @JavascriptInterface public String version() {
            return page.release == null ? "" : page.release.version;
        }

        @JavascriptInterface public void ready() {
            if (page.release == null || page.expired || page.readySignalled) return;
            page.readySignalled = true;
            if (standalone) android.util.Log.i("PhoneHwPage", "ready " + page.appId + " " +
                    (SystemClock.elapsedRealtime() - started) + "ms");
            runOnUiThread(() -> {
                if (web == null || isDestroyed() || isFinishing() || page.expired) return;
                web.postVisualStateCallback(1, new WebView.VisualStateCallback() {
                    @Override public void onComplete(long id) {
                        if (isDestroyed() || isFinishing() || page.expired || !active) return;
                        if (standalone) activateDesktop();
                        page.ready.countDown();
                        if (!page.expired) page.release.diagnostics.inspect(PluginPage.this, web);
                    }
                });
            });
        }

        @JavascriptInterface public void report(String message) {
            if (message != null) record(message.substring(0, Math.min(512, message.length())));
        }

        @JavascriptInterface public String readAsset(String key) {
            if (page.release == null) return "";
            Path file = page.release.resource(key);
            try {
                if (file != null && Files.size(file) <= 4 * 1024 * 1024)
                    return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            } catch (IOException ignored) { /* unavailable */ }
            return "";
        }

        @JavascriptInterface public String readData(String key) {
            try { return page.release == null ? "" : page.release.read(key); }
            catch (IOException ignored) { return ""; }
        }

        @JavascriptInterface public boolean writeData(String key, String value) {
            try { return active && page.release != null && page.release.write(key, value); }
            catch (Exception ignored) { return false; }
        }

        @JavascriptInterface public String readVersioned(String key) {
            try { return page.release.readVersioned(key).toString(); }
            catch (Exception ignored) { return "{\"error\":\"state_unavailable\"}"; }
        }

        @JavascriptInterface public boolean writeIfCurrent(String key, String value, long expected) {
            try { return active && expected >= 0 && page.release != null && page.release.writeIfCurrent(key, value, expected); }
            catch (Exception ignored) { return false; }
        }

        @JavascriptInterface public String requestAsync(String method, String payload, String requestId) {
            if (!"dex.call".equals(method)) return DENIED;
            return callDex(page.dex, null, payload, requestId);
        }

        @JavascriptInterface public String requestFile(String path, String payload, String requestId) {
            if (!page.filesPick) return DENIED;
            if (path == null || !path.isEmpty() && !PageFiles.reference(path)) return INVALID;
            return callDex(page.dex, path, payload, requestId);
        }

        @JavascriptInterface public String requestDex(String module, String payload, String requestId) {
            return callDex(page.dexCalls.get(module), null, payload, requestId);
        }

        @JavascriptInterface public String requestDexFile(String module, String path, String payload, String requestId) {
            if (!page.filesPick) return DENIED;
            if (path == null || !path.isEmpty() && !PageFiles.reference(path)) return INVALID;
            return callDex(page.dexCalls.get(module), path, payload, requestId);
        }

        private String callDex(DexRunner target, String path, String payload, String requestId) {
            if (target == null) return DENIED;
            if (requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,64}") ||
                    payload == null || payload.length() > 32768)
                return "{\"error\":\"invalid_parameters\"}";
            if (!tapped()) return TAP;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                if (!authorizedPage() || currentCall != null) {
                    deliver(requestId, !authorizedPage() ? "{\"error\":\"inactive\"}" : "{\"error\":\"dex_busy\"}");
                    return;
                }
                String argument = payload;
                if (path != null) {
                    try {
                        PageFiles job = new PageFiles(getCacheDir().toPath(), page.release, path);
                        argument = job.arguments(payload);
                        pendingFiles = job;
                    } catch (Exception e) {
                        deliver(requestId, "{\"error\":\"file_unavailable\"}");
                        return;
                    }
                }
                currentCall = target.new Call(PluginPage.this, argument, result -> completeDex(requestId, result));
                currentCall.start();
            });
            return ACCEPTED;
        }

        private void completeDex(String id, JSONObject result) {
            if (result.has("error")) {
                record(result.optString("error") + " " + result.optString("detail"));
                result.remove("detail");
            }
            PageFiles job = pendingFiles;
            pendingFiles = null;
            if (job == null) {
                currentCall = null;
                deliver(id, result.toString());
                return;
            }
            new Thread(() -> {
                try (job) {
                    if (!result.has("error")) result.put("path", job.commit(page.release));
                } catch (Exception e) {
                    try { result.put("error", e instanceof ApiException ? e.getMessage() : "file_output_failed"); }
                    catch (org.json.JSONException ignored) { }
                }
                runOnUiThread(() -> {
                    currentCall = null;
                    if (page.release.usable()) deliver(id, result.toString());
                });
            }, "phonehw-output").start();
        }

        private void deliver(String id, String result) {
            if (web != null && !isDestroyed() && !isFinishing()) {
                web.evaluateJavascript("window.onPhoneHWResult(" + JSONObject.quote(id)
                        + "," + result + ")", null);
            }
        }

        @JavascriptInterface public String request(String method, String payload) {
            return performRequest(method, payload, -1);
        }

        @JavascriptInterface public String requestIfCurrent(String method, String payload, long expected) {
            if (expected < 0 || !"native.ir".equals(method) || page.release == null) return DENIED;
            return performRequest(method, payload, expected);
        }

        private String performRequest(String method, String payload, long expected) {
            boolean generic = "native.call".equals(method);
            boolean infrared = "ir.transmit".equals(method) || "native.ir".equals(method);
            if (!(generic && page.nativeCall || infrared && page.ir))
                return "{\"error\":\"permission_denied\"}";
            if (!tapped()) return TAP;
            try {
                if (payload.length() > 32768) throw new IllegalArgumentException();
                JSONObject nativeResult = null;
                if (generic || "native.ir".equals(method)) {
                    if (page.runner == null) throw new ApiException(403, "no_native_backend");
                    if (page.release != null && !page.nativeCall)
                        throw new ApiException(403,"no_native_backend");
                    nativeResult = page.release == null
                            ? page.runner.run(Map.of("sha256", page.sha256, "input", payload), page.library)
                            : page.runner.runManaged(page.release.nativeFile, page.sha256, payload, PluginPage.this::record);
                    if (generic) return nativeResult.toString();
                    payload = nativeResult.getString("output");
                }
                if (!authorizedPage()) throw new ApiException(403, "inactive");
                int hz = new JSONObject(payload).getInt("frequency");
                JSONObject result = nativeResult != null && page.release != null
                        ? page.release.transmit(hardware, payload, expected)
                        : hardware.transmitIr(Map.of("frequency", Integer.toString(hz)),
                                payload.getBytes(StandardCharsets.UTF_8));
                if (nativeResult != null) {
                    result.put("pid", nativeResult.getInt("pid"));
                    result.put("version", new JSONObject(payload).optInt("version"));
                }
                android.util.Log.i("PhoneHwPage", "IR " + result);
                return result.toString();
            } catch (ApiException e) {
                record("backend " + e.getMessage());
                return "{\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            } catch (Exception e) {
                record("backend " + e.getClass().getSimpleName());
                return generic ? "{\"error\":\"native_failed\"}" : "{\"error\":\"ir_failed\"}";
            }
        }
    }
}
