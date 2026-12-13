package io.github.localsensorbridge;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.view.Window;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Private, bounded diagnostics for managed local pages. */
final class PageDiagnostics {
    private static final String STORE_NAME = "page-diagnostics.json";
    private static final String SCREENSHOT_NAME = "page-diagnostics.png";
    private static final int MAX_STORE_BYTES = 4 * 1024;
    private static final int MAX_MESSAGE_CHARS = 512;
    private static final int MAX_ERRORS = 48;
    private static final int SCREENSHOT_WIDTH = 540;
    private static final int SCREENSHOT_MAX_HEIGHT = 1600;

    private static final Pattern URI = Pattern.compile(
            "(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\\\"'<>]+|\\b(?:data|javascript):[^\\s\\\"'<>]+");
    private static final Pattern QUERY = Pattern.compile("[?&][^\\s\\\"'<>#]+");
    private static final Pattern AUTHORIZATION = Pattern.compile(
            "(?i)\\b(?:proxy-authorization|authorization)\\b\\s*[:=]\\s*(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+(?:\\s+[^\\s,;]+)?)");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|secret|client[_-]?secret|password|passwd|api[_-]?key|auth[_-]?key)\\b\\s*[:=]\\s*(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+)");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/-]+=*");
    private static final Pattern JWT = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b");
    private static final Pattern LONG_TOKEN = Pattern.compile("\\b[A-Za-z0-9_-]{48,}\\b");

    private static final Object STORE_LOCK = new Object();
    private static final ConcurrentHashMap<String, AtomicLong> INSPECTION_GENERATIONS =
            new ConcurrentHashMap<>();
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(256), task -> {
                Thread thread = new Thread(task, "page-diagnostics-io");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final ExecutorService SCREEN_IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "page-diagnostics-image-io");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private static final ConcurrentHashMap<String, Boolean> SCREENSHOT_AVAILABLE =
            new ConcurrentHashMap<>();

    private final Path home;
    private final String homeKey;
    private final AtomicLong installation;
    private final String version;
    private final boolean trial;
    private final CompletableFuture<Void> screenshot;
    private final CountDownLatch inspected = new CountDownLatch(1);
    private String rejection = "page_health_unavailable";

    // Keep the existing 2.1 s ready budget. Neither screenshot nor diagnostics I/O blocks activation.
    void awaitCandidateHealth() throws InterruptedException, SensorServer.ApiException {
        if (!trial) return;
        if (!inspected.await(1500, TimeUnit.MILLISECONDS))
            throw new SensorServer.ApiException(504, "page_health_timeout");
        if (!rejection.isEmpty()) throw new SensorServer.ApiException(422, rejection);
    }

    PageDiagnostics(Path home, String version, boolean trial) {
        this.home = home == null ? Paths.get("").toAbsolutePath().normalize() : home.toAbsolutePath().normalize();
        this.homeKey = this.home.toString();
        installation = INSPECTION_GENERATIONS.computeIfAbsent(homeKey, ignored -> new AtomicLong());
        this.version = bounded(sanitize(version == null ? "" : version), 96);
        this.trial = trial;
        screenshot = trial ? new CompletableFuture<>() : null;
    }

    // Fence queued writes from a removed installation, including delayed PixelCopy results.
    static void invalidate(Path home) {
        String key = home.toAbsolutePath().normalize().toString();
        synchronized (STORE_LOCK) {
            AtomicLong old = INSPECTION_GENERATIONS.computeIfAbsent(key, ignored -> new AtomicLong());
            synchronized (old) {
                INSPECTION_GENERATIONS.put(key, new AtomicLong(old.get() + 1));
                SCREENSHOT_AVAILABLE.remove(key);
            }
        }
    }

    /** Records a redacted message without performing disk I/O on the callback thread. */
    void error(String message) {
        final String safe = sanitize(message == null ? "unknown" : message);
        submit(() -> {
            synchronized (STORE_LOCK) {
                if (installation != INSPECTION_GENERATIONS.get(homeKey)) return;
                JSONObject store = readStoreLocked(home);
                JSONArray errors = store.optJSONArray("errors");
                if (errors == null) errors = new JSONArray();
                try {
                    JSONObject item = new JSONObject();
                    item.put("timeMs", System.currentTimeMillis());
                    item.put("message", safe);
                    item.put("version", version);
                    item.put("trial", trial);
                    errors.put(item);
                    store.put("errors", errors);
                    store.put("version", version);
                    store.put("trial", trial);
                    writeStoreLocked(home, store);
                } catch (JSONException | IOException ignored) {
                    // Diagnostics must never interfere with page callbacks.
                }
            }
        });
    }

    /** Collects DOM health metrics asynchronously; call after the managed page is ready. */
    void inspect(Activity activity, WebView web) {
        if (activity == null || web == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            activity.runOnUiThread(() -> inspect(activity, web));
            return;
        }
        if (activity.isFinishing() || activity.isDestroyed()) return;

        final long generation;
        synchronized (installation) {
            if (installation != INSPECTION_GENERATIONS.get(homeKey)) return;
            generation = installation.incrementAndGet();
            if (trial) beginScreenshotCandidate(home, homeKey, generation);
        }
        try {
            web.evaluateJavascript(INSPECTION_SCRIPT + "(" + trial + ")", value -> {
                final JSONObject report;
                try {
                    if (value == null || activity.isFinishing() || activity.isDestroyed()) return;
                    JSONObject dom = new JSONObject(value);
                    // A concurrent open can supersede the diagnostics file, never this candidate's verdict.
                    rejection = dom.getString("rejection");
                    if (!isCurrent(homeKey, generation)) return;
                    report = buildInspection(activity, web, dom, version, trial);
                } catch (Exception ignored) {
                    error("inspection_result_unavailable");
                    return;
                } finally {
                    inspected.countDown();
                }
                submit(() -> persistInspection(home, homeKey, generation, report));
            });
        } catch (RuntimeException ignored) {
            inspected.countDown();
            error("inspection_unavailable");
        }

        if (trial) captureAfterFirstDraw(activity, web, generation);
    }

    /** Copies the most recently completed private trial screenshot to a new target file. */
    static void exportScreenshot(Path home, Path target) throws IOException {
        if (home == null || target == null) throw new IOException("screenshot path unavailable");
        Path source = screenshotPath(home.toAbsolutePath().normalize());
        Path destination = target.toAbsolutePath().normalize();
        if (source.equals(destination)) throw new IOException("target must be a new file");
        Boolean available = SCREENSHOT_AVAILABLE.get(home.toAbsolutePath().normalize().toString());
        if (Boolean.FALSE.equals(available)) throw new IOException("screenshot unavailable");
        JSONObject store = readStoreLocked(home.toAbsolutePath().normalize());
        if (!store.optBoolean("screenshotAvailable", false))
            throw new IOException("screenshot unavailable");
        if (!Files.isRegularFile(source)) throw new IOException("screenshot unavailable");
        Files.copy(source, destination);
    }

    /** Reads the bounded private report into the caller's status object. */
    static void status(Path home, JSONObject out) {
        if (out == null) return;
        JSONArray errors = new JSONArray();
        JSONObject inspection = new JSONObject();
        if (home != null) {
            JSONObject store = readStoreLocked(home.toAbsolutePath().normalize());
            JSONArray storedErrors = store.optJSONArray("errors");
            JSONObject storedInspection = store.optJSONObject("inspection");
            if (storedErrors != null) errors = storedErrors;
            if (storedInspection != null) inspection = storedInspection;
        }
        try {
            out.put("errors", errors);
            out.put("inspection", inspection);
        } catch (JSONException ignored) {
            // JSONObject is supplied by the caller; status is best effort.
        }
    }

    // PixelCopy reads the entire window. A committed page can display its controls as soon
    // as pixels are copied, without waiting for PNG encoding or blocking activation.
    void afterScreenshot(Runnable action) {
        Handler main = new Handler(Looper.getMainLooper());
        if (!trial || screenshot.isDone()) {
            main.post(action);
            return;
        }
        screenshot.thenRunAsync(action, main::post);
        // If the window never draws, let the menu appear and discard any late screenshot.
        main.postDelayed(() -> screenshot.complete(null), 1500);
    }

    private void captureAfterFirstDraw(Activity activity, WebView web, long generation) {
        View decor = activity.getWindow().getDecorView();
        ViewTreeObserver observer = decor.getViewTreeObserver();
        if (!observer.isAlive()) {
            screenshot.complete(null);
            return;
        }
        AtomicBoolean drawn = new AtomicBoolean();
        ViewTreeObserver.OnDrawListener listener = new ViewTreeObserver.OnDrawListener() {
            @Override public void onDraw() {
                if (!drawn.compareAndSet(false, true)) return;
                decor.post(() -> {
                    if (observer.isAlive()) observer.removeOnDrawListener(this);
                    decor.postOnAnimation(() -> requestPixelCopy(activity, web, generation));
                });
            }
        };
        observer.addOnDrawListener(listener);
        decor.invalidate();
    }

    private void requestPixelCopy(Activity activity, WebView web, long generation) {
        if (screenshot.isDone() || !isCurrent(homeKey, generation) || activity.isFinishing() || activity.isDestroyed()) {
            screenshot.complete(null);
            return;
        }
        Window ownWindow = activity.getWindow();
        View decor = ownWindow.getDecorView();
        int sourceWidth = decor.getWidth();
        int sourceHeight = decor.getHeight();
        if (sourceWidth <= 0 || sourceHeight <= 0 || web.getWidth() <= 0 || web.getHeight() <= 0) {
            screenshot.complete(null);
            return;
        }
        int outputHeight = Math.max(1, Math.min(SCREENSHOT_MAX_HEIGHT,
                Math.round((float) SCREENSHOT_WIDTH * sourceHeight / sourceWidth)));
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(SCREENSHOT_WIDTH, outputHeight, Bitmap.Config.ARGB_8888);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            screenshot.complete(null);
            return;
        }
        try {
            PixelCopy.request(ownWindow, bitmap, result -> {
                if (!screenshot.complete(null) || result != PixelCopy.SUCCESS || !isCurrent(homeKey, generation)) {
                    bitmap.recycle();
                    return;
                }
                submitScreenshot(() -> writeScreenshot(home, homeKey, generation, bitmap));
            }, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException | OutOfMemoryError ignored) {
            bitmap.recycle();
            screenshot.complete(null);
        }
    }

    private static JSONObject buildInspection(Activity activity, WebView web, JSONObject dom,
                                              String version, boolean trial) throws JSONException {
        JSONObject performance = new JSONObject();
        performance.put("domContentLoadedMs", finiteNumber(dom, "domContentLoadedMs"));
        performance.put("loadMs", finiteNumber(dom, "loadMs"));
        performance.put("elapsedMs", finiteNumber(dom, "elapsedMs"));

        JSONObject dimensions = new JSONObject();
        dimensions.put("viewportWidth", nonnegative(dom.optInt("viewportWidth", 0)));
        dimensions.put("viewportHeight", nonnegative(dom.optInt("viewportHeight", 0)));
        dimensions.put("documentWidth", nonnegative(dom.optInt("documentWidth", 0)));
        dimensions.put("documentHeight", nonnegative(dom.optInt("documentHeight", 0)));
        dimensions.put("webViewWidthPx", nonnegative(web.getWidth()));
        dimensions.put("webViewHeightPx", nonnegative(web.getHeight()));
        dimensions.put("density", finiteDensity(activity.getResources().getDisplayMetrics().density));

        JSONObject health = new JSONObject();
        health.put("blank", dom.optBoolean("blank", true));
        if (!dom.optString("rejection").isEmpty()) health.put("rejection", dom.optString("rejection"));
        health.put("horizontalOverflow", dom.optBoolean("horizontalOverflow", false));
        health.put("brokenImages", nonnegative(dom.optInt("brokenImages", 0)));
        health.put("zeroSizeElements", nonnegative(dom.optInt("zeroSizeElements", 0)));
        health.put("offscreenElements", nonnegative(dom.optInt("offscreenElements", 0)));
        health.put("inspectedElements", nonnegative(dom.optInt("inspectedElements", 0)));

        JSONObject report = new JSONObject();
        report.put("version", version);
        report.put("trial", trial);
        report.put("capturedAtMs", System.currentTimeMillis());
        report.put("performance", performance);
        report.put("dimensions", dimensions);
        report.put("health", health);
        return report;
    }

    private static int finiteNumber(JSONObject object, String key) {
        double value = object.optDouble(key, -1);
        if (!Double.isFinite(value) || value < 0 || value > Integer.MAX_VALUE) return -1;
        return (int) Math.round(value);
    }

    private static int nonnegative(int value) {
        return Math.max(0, value);
    }

    private static double finiteDensity(float value) {
        return Float.isFinite(value) && value > 0 ? Math.round(value * 1000.0) / 1000.0 : 1.0;
    }

    private static void persistInspection(Path home, String key, long generation, JSONObject report) {
        synchronized (STORE_LOCK) {
            if (!isCurrent(key, generation)) return;
            JSONObject store = readStoreLocked(home);
            try {
                store.put("inspection", report);
                store.put("version", report.optString("version"));
                store.put("trial", report.optBoolean("trial"));
                writeStoreLocked(home, store);
            } catch (JSONException | IOException ignored) {
                // Best effort; a later diagnostic event may persist the report.
            }
        }
    }

    private static void writeScreenshot(Path home, String key, long generation, Bitmap bitmap) {
        Path temp = null;
        try {
            FileOutputStream file;
            synchronized (STORE_LOCK) {
                if (!isCurrent(key, generation)) return;
                Files.createDirectories(home);
                temp = Files.createTempFile(home, ".page-diagnostics-", ".tmp");
                file = new FileOutputStream(temp.toFile());
            }
            try (FileOutputStream output = file) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    throw new IOException("PNG encoding failed");
                output.flush();
                output.getFD().sync();
            }
            synchronized (STORE_LOCK) {
                if (!isCurrent(key, generation)) return;
                moveReplaceAtomically(temp, screenshotPath(home));
                JSONObject store = readStoreLocked(home);
                store.put("screenshotAvailable", true);
                store.put("screenshotGeneration", generation);
                writeStoreLocked(home, store);
                SCREENSHOT_AVAILABLE.put(key, true);
                temp = null;
            }
        } catch (IOException | RuntimeException | JSONException | OutOfMemoryError ignored) {
            if (isCurrent(key, generation)) SCREENSHOT_AVAILABLE.put(key, false);
            // Screenshot capture is optional and must not affect the page.
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            }
            if (!bitmap.isRecycled()) bitmap.recycle();
        }
    }

    private static void beginScreenshotCandidate(Path home, String key, long generation) {
        SCREENSHOT_AVAILABLE.put(key, false);
        submitScreenshot(() -> {
            synchronized (STORE_LOCK) {
                if (!isCurrent(key, generation)) return;
                try {
                    Files.createDirectories(home);
                    JSONObject store = readStoreLocked(home);
                    store.put("screenshotAvailable", false);
                    store.put("screenshotGeneration", generation);
                    writeStoreLocked(home, store);
                    Files.deleteIfExists(screenshotPath(home));
                } catch (IOException | JSONException ignored) {
                    // Candidate invalidation is best effort; in-memory export gating remains active.
                }
            }
        });
    }

    private static JSONObject readStoreLocked(Path home) {
        Path file = storePath(home);
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_STORE_BYTES) return new JSONObject();
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length > MAX_STORE_BYTES) return new JSONObject();
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static void writeStoreLocked(Path home, JSONObject store) throws IOException, JSONException {
        Files.createDirectories(home);
        JSONArray errors = store.optJSONArray("errors");
        if (errors == null) errors = new JSONArray();
        store.put("errors", errors);
        if (!(store.opt("inspection") instanceof JSONObject)) store.put("inspection", new JSONObject());

        byte[] bytes = store.toString().getBytes(StandardCharsets.UTF_8);
        while (bytes.length > MAX_STORE_BYTES && errors.length() > 0) {
            errors.remove(0);
            bytes = store.toString().getBytes(StandardCharsets.UTF_8);
        }
        while (errors.length() > MAX_ERRORS) {
            errors.remove(0);
            bytes = store.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length > MAX_STORE_BYTES) {
            store.put("inspection", new JSONObject());
            bytes = store.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length > MAX_STORE_BYTES) {
            store.put("version", "");
            bytes = store.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length > MAX_STORE_BYTES) throw new IOException("diagnostics report too large");

        Path temp = Files.createTempFile(home, ".page-diagnostics-", ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temp.toFile())) {
                output.write(bytes);
                output.flush();
                output.getFD().sync();
            }
            moveReplaceAtomically(temp, storePath(home));
            temp = null;
        } finally {
            if (temp != null) Files.deleteIfExists(temp);
        }
    }

    private static void moveReplaceAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path storePath(Path home) {
        return home.resolve(STORE_NAME);
    }

    private static Path screenshotPath(Path home) {
        return home.resolve(SCREENSHOT_NAME);
    }

    private static boolean isCurrent(String key, long generation) {
        AtomicLong current = INSPECTION_GENERATIONS.get(key);
        return current != null && current.get() == generation;
    }

    private static void submit(Runnable task) {
        try { IO.execute(task); } catch (RuntimeException ignored) { }
    }

    private static void submitScreenshot(Runnable task) {
        try { SCREEN_IO.execute(task); } catch (RuntimeException ignored) { }
    }

    private static String sanitize(String input) {
        StringBuilder clean = new StringBuilder(Math.min(input.length(), MAX_MESSAGE_CHARS * 2));
        boolean space = true;
        for (int offset = 0; offset < input.length();) {
            int codePoint = input.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isISOControl(codePoint) || Character.isWhitespace(codePoint)) {
                if (!space && clean.length() < MAX_MESSAGE_CHARS * 2) clean.append(' ');
                space = true;
            } else {
                clean.appendCodePoint(codePoint);
                space = false;
            }
            if (clean.length() >= MAX_MESSAGE_CHARS * 2) break;
        }
        String value = clean.toString().trim();
        value = URI.matcher(value).replaceAll("[uri redacted]");
        value = AUTHORIZATION.matcher(value).replaceAll("authorization=[redacted]");
        value = SECRET.matcher(value).replaceAll("secret=[redacted]");
        value = BEARER.matcher(value).replaceAll("[token redacted]");
        value = JWT.matcher(value).replaceAll("[token redacted]");
        value = LONG_TOKEN.matcher(value).replaceAll("[token redacted]");
        value = QUERY.matcher(value).replaceAll("[query redacted]");
        value = value.replaceAll("\\s+", " ").trim();
        if (value.isEmpty()) value = "unknown";
        return bounded(value, MAX_MESSAGE_CHARS);
    }

    private static String bounded(String value, int maxChars) {
        if (value.length() <= maxChars) return value;
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }

    private static final String INSPECTION_SCRIPT = """
        (function(trial) {
          const d = document, de = d.documentElement, body = d.body
          const vw = Math.max(0, de.clientWidth || window.innerWidth || 0)
          const vh = Math.max(0, window.innerHeight || 0)
          const dw = Math.max(de.scrollWidth, body?.scrollWidth || 0)
          const dh = Math.max(de.scrollHeight, body?.scrollHeight || 0)
          function onScreen(r) {
            return r.width > 0 && r.height > 0 && r.right > 0 && r.left < vw && r.bottom > 0 && r.top < vh
          }
          function visible(e) {
            if (getComputedStyle(e).visibility !== 'visible') return false
            for (; e; e = e.parentElement) if (getComputedStyle(e).opacity === '0') return false
            return true
          }
          let broken = 0, zero = 0, off = 0, inspected = 0, blank = true
          const nodes = d.querySelectorAll('*')
          for (let i = 0; i < Math.min(nodes.length, 5000); i++) {
            const e = nodes[i]
            if (/^(SCRIPT|STYLE|LINK|META|TITLE|HEAD|NOSCRIPT)$/.test(e.tagName)) continue
            const failedImage = e.tagName === 'IMG' && e.complete && !e.naturalWidth
            if (failedImage) broken++
            const r = e.getBoundingClientRect()
            inspected++
            if (r.width <= 0 || r.height <= 0) { zero++; continue }
            if (!onScreen(r)) { off++; continue }
            if (blank && !failedImage && e.matches('button,input,select,textarea,a[href],summary,[role=button],[contenteditable=true],img,canvas,video,svg') && visible(e)) blank = false
          }
          if (blank && body) {
            const texts = d.createTreeWalker(body, NodeFilter.SHOW_TEXT)
            const range = d.createRange()
            for (let i = 0, text; i < 5000 && (text = texts.nextNode()); i++) {
              if (!text.data.trim()) continue
              range.selectNodeContents(text)
              if (onScreen(range.getBoundingClientRect()) && visible(text.parentElement)) { blank = false; break }
            }
          }
          let rejection = ''
          if (trial) {
            if (window.__phonehwStartupError !== false) rejection = 'page_startup_error'
            else if (blank) rejection = 'page_blank'
            else if (window.phonehwHealthCheck !== undefined) {
              try {
                if (window.phonehwHealthCheck() !== true) rejection = 'page_assertion_failed'
              } catch { rejection = 'page_assertion_failed' }
            }
          }
          const nav = window.performance?.getEntriesByType?.('navigation')[0]
          return {
            viewportWidth:vw, viewportHeight:vh, documentWidth:dw, documentHeight:dh,
            horizontalOverflow:dw > vw, brokenImages:broken, zeroSizeElements:zero,
            offscreenElements:off, inspectedElements:inspected, blank, rejection,
            domContentLoadedMs:nav?.domContentLoadedEventEnd > 0 ? Math.round(nav.domContentLoadedEventEnd) : -1,
            loadMs:nav?.loadEventEnd > 0 ? Math.round(nav.loadEventEnd) : -1,
            elapsedMs:Math.round(window.performance?.now?.() ?? -1)
          }
        })
        """;
}
