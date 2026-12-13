package io.github.localsensorbridge;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** A camera preview rendered directly from an external OES texture. */
final class CameraPreview {
    private static final String TAG = "PhoneHWCamera";
    private static final int PREFERRED_WIDTH = 1280;
    private static final int PREFERRED_HEIGHT = 720;
    private static final long REPORT_INTERVAL_MS = 1_000L;

    private final Activity owner;
    private final FrameLayout container;
    private final String shader;
    private final Consumer<JSONObject> events;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean fatalReported = new AtomicBoolean();
    private final Object statsLock = new Object();
    private final Runnable reportStats = this::reportStats;

    private volatile RectF viewport = new RectF(0, 0, 1, 1);
    private volatile int mode;
    private volatile float amount;
    private volatile boolean cameraActive;
    private volatile boolean realtimeTimestamps;
    private volatile int frameWidth;
    private volatile int frameHeight;
    private volatile int sensorOrientation;
    private boolean started;
    private long lastReportNanos;
    private long lastReportedFrames;

    private volatile PreviewView view;
    private PreviewRenderer renderer;
    private HandlerThread cameraThread;
    private Handler cameraHandler;

    // All camera fields below are owned by cameraHandler's thread.
    private CameraDevice camera;
    private CameraCaptureSession session;
    private Surface cameraSurface;
    private boolean cameraLockHeld;
    private boolean awaitingDeviceClose;
    private boolean cleanupDone;

    CameraPreview(Activity owner, FrameLayout container, String shader, Consumer<JSONObject> events) {
        if (owner == null || container == null || shader == null || events == null) {
            throw new IllegalArgumentException("owner, container, shader, and events are required");
        }
        this.owner = owner;
        this.container = container;
        this.shader = shader;
        this.events = events;
    }

    /** Must be called on the Activity's main thread. */
    void start() {
        requireMainThread();
        if (started || closing.get()) return;
        started = true;

        cameraThread = new HandlerThread("phonehw-preview-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        renderer = new PreviewRenderer();
        view = new PreviewView(owner);
        view.setEGLContextClientVersion(2);
        view.setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        view.getHolder().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        view.setPreserveEGLContextOnPause(false);
        view.setRenderer(renderer);
        view.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        view.setClickable(false);
        view.setFocusable(false);
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        container.addView(view, 0, params);
        view.requestRender();
    }

    /** Must be called on the Activity's main thread. */
    void viewport(RectF bounds) {
        viewport = bounds;
    }

    void filter(int mode, float amount) {
        requireMainThread();
        if (closing.get()) return;
        boolean modeChanged = this.mode != mode;
        this.mode = mode;
        this.amount = amount;
        if (modeChanged) {
            if (renderer != null) renderer.resetStats();
            lastReportedFrames = 0;
            lastReportNanos = SystemClock.elapsedRealtimeNanos();
        }
        // The next camera frame picks up the parameters.
    }

    /** Must be called on the Activity's main thread. Safe to call more than once. */
    void close() {
        requireMainThread();
        if (!closing.compareAndSet(false, true)) return;

        mainHandler.removeCallbacks(reportStats);
        cameraActive = false;

        if (view != null) {
            view.onPause();
            if (view.getParent() == container) container.removeView(view);
            view = null;
        }
        // Never wait for camera-service Binder calls on the UI thread. Keep the
        // callback looper and the shared lock until the device reports onClosed,
        // including when onOpened arrives after this cleanup.
        if (cameraHandler != null) cameraHandler.post(() -> {
            try {
                releaseCameraOnCameraThread();
            } finally {
                cleanupDone = true;
                finishCloseIfReady();
                if (renderer != null) renderer.releaseAfterPause();
            }
        });
    }

    private void finishCloseIfReady() {
        if (!cleanupDone || awaitingDeviceClose) return;
        if (cameraLockHeld) {
            cameraLockHeld = false;
            MediaFeatures.CAMERA_LOCK.unlock();
        }
        cameraThread.quitSafely();
    }

    private void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("CameraPreview methods must run on the main thread");
        }
    }

    @SuppressLint("MissingPermission") // The owning Activity performs the permission flow.
    private void openCameraOnCameraThread(SurfaceTexture texture, Surface output) {
        if (closing.get()) {
            output.release();
            return;
        }
        try {
            if (!MediaFeatures.CAMERA_LOCK.tryLock(300,TimeUnit.MILLISECONDS)) {
                output.release();
                fail("camera_busy");
                return;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            output.release();
            fail("camera_cancelled");
            return;
        }
        cameraLockHeld = true;
        cameraSurface = output;
        if (closing.get()) return; // close() already queued the cleanup on this handler.

        try {
            CameraManager manager = owner.getSystemService(CameraManager.class);
            CameraChoice choice = chooseRearCamera(manager);
            if (choice == null) {
                fail("rear_camera_unavailable");
                return;
            }

            texture.setDefaultBufferSize(choice.size.getWidth(), choice.size.getHeight());
            frameWidth = choice.size.getWidth();
            frameHeight = choice.size.getHeight();
            sensorOrientation = choice.sensorOrientation;
            realtimeTimestamps = choice.realtimeTimestamps;

            manager.openCamera(choice.id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice opened) {
                    if (closing.get()) {
                        opened.close();
                        return;
                    }
                    camera = opened;
                    configureSession(opened, output);
                }

                @Override
                public void onDisconnected(CameraDevice disconnected) {
                    disconnected.close();
                    if (camera == disconnected) camera = null;
                    fail("camera_disconnected");
                }

                @Override
                public void onError(CameraDevice failed, int error) {
                    failed.close();
                    if (camera == failed) camera = null;
                    fail("camera_open_failed_" + error);
                }

                @Override
                public void onClosed(CameraDevice closed) {
                    awaitingDeviceClose = false;
                    finishCloseIfReady();
                }
            }, cameraHandler);
            // These callbacks run on this same handler. A synchronous exception
            // from openCamera leaves no device to wait for.
            awaitingDeviceClose = true;
        } catch (SecurityException error) {
            fail("camera_permission_missing");
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            fail("camera_open_failed");
        } catch (RuntimeException error) {
            fail("camera_open_failed_" + error.getClass().getSimpleName());
        }
    }

    private CameraChoice chooseRearCamera(CameraManager manager) throws CameraAccessException {
        if (manager == null) return null;
        CameraChoice best = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            android.hardware.camera2.params.StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) continue;
            Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
            if (sizes == null || sizes.length == 0) continue;
            Size chosen = choosePreviewSize(sizes);
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            Integer timestampSource = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            CameraChoice candidate = new CameraChoice(id, chosen, orientation == null ? 0 : orientation,
                    timestampSource != null && timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME);
            if (best == null || (isPreferred(candidate.size) && !isPreferred(best.size))) best = candidate;
            if (isPreferred(chosen)) return candidate;
        }
        return best;
    }

    private static Size choosePreviewSize(Size[] sizes) {
        for (Size size : sizes) {
            if (isPreferred(size)) return size;
        }
        Size best = sizes[0];
        double bestScore = sizeScore(best);
        for (int index = 1; index < sizes.length; index++) {
            double score = sizeScore(sizes[index]);
            if (score < bestScore) {
                best = sizes[index];
                bestScore = score;
            }
        }
        return best;
    }

    private static boolean isPreferred(Size size) {
        return size.getWidth() == PREFERRED_WIDTH && size.getHeight() == PREFERRED_HEIGHT;
    }

    private static double sizeScore(Size size) {
        double aspect = size.getWidth() / (double) size.getHeight();
        double area = (double) size.getWidth() * size.getHeight();
        return Math.abs(aspect - (PREFERRED_WIDTH / (double) PREFERRED_HEIGHT)) * 1_000.0
                + Math.abs(area - PREFERRED_WIDTH * (double) PREFERRED_HEIGHT)
                / (PREFERRED_WIDTH * (double) PREFERRED_HEIGHT);
    }

    private void configureSession(CameraDevice opened, Surface output) {
        try {
            SessionConfiguration configuration = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    List.of(new OutputConfiguration(output)), cameraHandler::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession configured) {
                            if (closing.get()) {
                                configured.close();
                                return;
                            }
                            session = configured;
                            try {
                                CaptureRequest.Builder request = opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                request.addTarget(output);
                                configured.setRepeatingRequest(request.build(), null, cameraHandler);
                                cameraActive = true;
                                mainHandler.post(() -> {
                                    if (closing.get()) return;
                                    lastReportNanos = SystemClock.elapsedRealtimeNanos();
                                    lastReportedFrames = 0;
                                    mainHandler.removeCallbacks(reportStats);
                                    mainHandler.postDelayed(reportStats, REPORT_INTERVAL_MS);
                                });
                            } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
                                fail("camera_preview_start_failed");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession configured) {
                            configured.close();
                            fail("camera_preview_configuration_failed");
                        }
                    });
            opened.createCaptureSession(configuration);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            fail("camera_preview_configuration_failed");
        }
    }

    private void releaseCameraOnCameraThread() {
        cameraActive = false;
        if (session != null) {
            try {
                session.stopRepeating();
            } catch (CameraAccessException | IllegalStateException ignored) {
                // Closing the session below is sufficient if repeating already stopped.
            }
            session.close();
            session = null;
        }
        if (camera != null) {
            camera.close();
            camera = null;
        }
        if (cameraSurface != null) {
            cameraSurface.release();
            cameraSurface = null;
        }

    }

    private void reportStats() {
        if (closing.get() || !cameraActive || renderer == null) return;
        // A configured session may never deliver a frame. Keep the page's startup timer armed.
        if (!renderer.hasDrawn) {
            mainHandler.postDelayed(reportStats, REPORT_INTERVAL_MS);
            return;
        }
        PreviewStats stats = renderer.snapshotStats();
        long now = SystemClock.elapsedRealtimeNanos();
        long elapsed = Math.max(1L, now - lastReportNanos);
        long frameDelta = Math.max(0L, stats.rendered - lastReportedFrames);
        double fps = frameDelta * 1_000_000_000.0 / elapsed;
        lastReportNanos = now;
        lastReportedFrames = stats.rendered;

        try {
            JSONObject event = new JSONObject()
                    .put("state", "running")
                    .put("mode", mode)
                    .put("rotation", renderer.rotation)
                    .put("fps", rounded(fps))
                    .put("received", stats.received)
                    .put("rendered", stats.rendered)
                    .put("dropped", stats.dropped)
                    .put("width", frameWidth)
                    .put("height", frameHeight);
            if (realtimeTimestamps) event.put("latencyMs", rounded(stats.latencyMs));
            else event.put("frameIntervalMs", rounded(stats.frameIntervalMs));
            Log.i(TAG, event.toString());
            try {
                events.accept(event);
            } catch (RuntimeException error) {
                Log.w(TAG, "preview event consumer failed", error);
            }
        } catch (Exception error) {
            Log.w(TAG, "preview stats encoding failed", error);
        }

        if (!closing.get() && cameraActive) mainHandler.postDelayed(reportStats, REPORT_INTERVAL_MS);
    }

    private static double rounded(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private void fail(String message) {
        if (closing.get() || !fatalReported.compareAndSet(false, true)) return;
        mainHandler.post(() -> {
            if (closing.get()) return;
            try {
                JSONObject event = new JSONObject().put("state", "error").put("error", message);
                Log.e(TAG, event.toString());
                events.accept(event);
            } catch (Exception error) {
                Log.e(TAG, "preview failed: " + message, error);
            }
            close();
        });
    }

    private final class PreviewView extends GLSurfaceView {
        PreviewView(Activity context) {
            super(context);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (!closing.get()) mainHandler.post(CameraPreview.this::close);
        }
    }

    private final class PreviewRenderer implements GLSurfaceView.Renderer,
            SurfaceTexture.OnFrameAvailableListener {
        private static final String VERTEX_SHADER =
                "attribute vec4 aPosition;\n"
                        + "attribute vec2 aTexCoord;\n"
                        + "varying vec2 vTexCoord;\n"
                        + "varying vec2 vSourceUv;\n"
                        + "void main() { gl_Position = aPosition; vTexCoord = aPosition.xy * 0.5 + 0.5;"
                        + " vSourceUv = aTexCoord; }\n";

        private final FloatBuffer vertices = ByteBuffer.allocateDirect(16 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        private final float[] surfaceMatrix = new float[16];
        private final AtomicBoolean released = new AtomicBoolean();
        private int textureId;
        private int program;
        private int positionLocation;
        private int texCoordLocation;
        private int samplerLocation;
        private final float[] coordinates = new float[8];
        private int amountLocation;
        private int modeLocation;
        private SurfaceTexture surfaceTexture;
        private int viewportWidth = 1;
        private int viewportHeight = 1;
        private volatile int rotation;
        private boolean framePending;
        private boolean hasImage;
        private volatile boolean hasDrawn;
        private long previousTimestampNanos;
        private double latencyMs;
        private double frameIntervalMs;
        private long received;
        private long rendered;
        private long dropped;

        PreviewRenderer() {
            vertices.put(new float[]{
                    -1.0f, -1.0f, 0.0f, 0.0f,
                     1.0f, -1.0f, 1.0f, 0.0f,
                    -1.0f,  1.0f, 0.0f, 1.0f,
                     1.0f,  1.0f, 1.0f, 1.0f
            }).position(0);
        }

        @Override
        public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            if (surfaceTexture != null) {
                fail("preview_surface_recreated");
                return;
            }
            try {
                GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
                GLES20.glGenTextures(1, textureIds, 0);
                textureId = textureIds[0];
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

                program = createProgram(VERTEX_SHADER, fragmentShader(shader));
                positionLocation = GLES20.glGetAttribLocation(program, "aPosition");
                texCoordLocation = GLES20.glGetAttribLocation(program, "aTexCoord");
                samplerLocation = GLES20.glGetUniformLocation(program, "uTexture");
                amountLocation = GLES20.glGetUniformLocation(program, "uAmount");
                modeLocation = GLES20.glGetUniformLocation(program, "uMode");
                if (positionLocation < 0 || texCoordLocation < 0 || samplerLocation < 0) {
                    throw new IllegalStateException("preview shader is missing required inputs");
                }

                SurfaceTexture created = new SurfaceTexture(textureId);
                created.setDefaultBufferSize(PREFERRED_WIDTH, PREFERRED_HEIGHT);
                created.setOnFrameAvailableListener(this, cameraHandler);
                surfaceTexture = created;
                Surface output = new Surface(created);
                Handler handler = cameraHandler;
                if (handler == null || !handler.post(() -> openCameraOnCameraThread(created, output))) {
                    output.release();
                    created.release();
                }
            } catch (Throwable error) {
                fail("preview_gl_init_failed: " + errorMessage(error));
            }
        }

        private final int[] textureIds = new int[1];

        @Override
        public void onSurfaceChanged(GL10 unused, int width, int height) {
            try {
                viewportWidth = Math.max(1, width);
                viewportHeight = Math.max(1, height);

            } catch (Throwable error) {
                fail("preview_gl_resize_failed: " + errorMessage(error));
            }
        }

        @Override
        public void onDrawFrame(GL10 unused) {
            try {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                SurfaceTexture texture = surfaceTexture;
                if (closing.get() || released.get() || texture == null || program == 0) return;

                // Frame readiness is independent of the per-filter statistics.
                // Resetting the counters mid-draw must never stall the producer.
                boolean update;
                synchronized (statsLock) {
                    update = framePending;
                    framePending = false;
                    if (update) rendered++;
                }
                if (update) {
                    texture.updateTexImage();
                    texture.getTransformMatrix(surfaceMatrix);
                    hasImage = true;
                    long timestamp = texture.getTimestamp();
                    synchronized (statsLock) {
                        if (previousTimestampNanos > 0 && timestamp > previousTimestampNanos)
                            frameIntervalMs = (timestamp - previousTimestampNanos) / 1_000_000.0;
                        previousTimestampNanos = timestamp;
                        if (realtimeTimestamps)
                            latencyMs = Math.max(0, SystemClock.elapsedRealtimeNanos() - timestamp) / 1_000_000.0;
                    }
                }
                if (!hasImage) return;
                updateTextureTransform();
                GLES20.glUseProgram(program);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
                GLES20.glUniform1i(samplerLocation, 0);
                if (amountLocation >= 0) GLES20.glUniform1f(amountLocation, amount);
                if (modeLocation >= 0) GLES20.glUniform1i(modeLocation, mode);

                vertices.position(0);
                GLES20.glEnableVertexAttribArray(positionLocation);
                GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 16, vertices);
                vertices.position(2);
                GLES20.glEnableVertexAttribArray(texCoordLocation);
                GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 16, vertices);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                hasDrawn = true;
                GLES20.glDisableVertexAttribArray(positionLocation);
                GLES20.glDisableVertexAttribArray(texCoordLocation);
            } catch (Throwable error) {
                fail("preview_gl_render_failed: " + errorMessage(error));
            }
        }

        @Override
        public void onFrameAvailable(SurfaceTexture texture) {
            if (closing.get() || released.get()) return;
            synchronized (statsLock) {
                if (framePending) dropped++;
                framePending = true;
                received++;
            }
            PreviewView current = view;
            if (current != null) current.requestRender();
        }

        void resetStats() {
            synchronized (statsLock) {
                received = framePending ? 1 : 0;
                rendered = 0;
                dropped = 0;
                previousTimestampNanos = 0;
                latencyMs = 0;
                frameIntervalMs = 0;
            }
        }

        PreviewStats snapshotStats() {
            synchronized (statsLock) {
                return new PreviewStats(received, rendered, dropped, latencyMs, frameIntervalMs);
            }
        }

        void releaseAfterPause() {
            if (!released.compareAndSet(false, true)) return;
            SurfaceTexture texture = surfaceTexture;
            surfaceTexture = null;
            if (texture != null) {
                try {
                    texture.setOnFrameAvailableListener(null);
                    texture.release();
                } catch (RuntimeException error) {
                    Log.w(TAG, "preview texture release failed", error);
                }
            }
        }

        private void updateTextureTransform() {
            RectF box = viewport;
            int left = Math.round(box.left * viewportWidth);
            int top = Math.round(box.top * viewportHeight);
            int bottom = Math.round(box.bottom * viewportHeight);
            int w = Math.max(1, Math.round(box.right * viewportWidth) - left);
            int h = Math.max(1, bottom - top);
            GLES20.glViewport(left, viewportHeight - bottom, w, h);
            rotation = (sensorOrientation - displayRotationDegrees() + 360) % 360;
            CameraGeometry.map(frameWidth, frameHeight, w, h, rotation, surfaceMatrix, coordinates);
            for (int i = 0; i < 4; i++) {
                vertices.put(4 * i + 2, coordinates[2 * i]);
                vertices.put(4 * i + 3, coordinates[2 * i + 1]);
            }
        }

        private int displayRotationDegrees() {
            try {
                int rotation = owner.getWindowManager().getDefaultDisplay().getRotation();
                switch (rotation) {
                    case Surface.ROTATION_90: return 90;
                    case Surface.ROTATION_180: return 180;
                    case Surface.ROTATION_270: return 270;
                    default: return 0;
                }
            } catch (RuntimeException ignored) {
                return 0;
            }
        }
    }

    private static String fragmentShader(String filterSource) {
        return "#extension GL_OES_EGL_image_external : require\n"
                + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
                + "precision highp float;\n"
                + "#else\n"
                + "precision mediump float;\n"
                + "#endif\n"
                + "varying vec2 vTexCoord;\n"
                + "uniform samplerExternalOES uTexture;\n"
                + "varying vec2 vSourceUv;\n"
                + "uniform float uAmount;\n"
                + "uniform int uMode;\n"
                + filterSource + "\n"
                + "void main() {\n"
                + "  vec4 cameraColor = texture2D(uTexture, vSourceUv);\n"
                + "  vec3 rgb = cameraColor.rgb;\n"
                + "  if (uMode != 0) rgb = phonehwFilter(rgb, vTexCoord, uAmount, uMode);\n"
                + "  gl_FragColor = vec4(rgb, cameraColor.a);\n"
                + "}\n";
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        int vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        if (program == 0) throw new IllegalStateException("glCreateProgram failed");
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        if (status[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("preview program link failed: " + log);
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) throw new IllegalStateException("glCreateShader failed");
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("preview shader compile failed: " + log);
        }
        return shader;
    }

    private static String errorMessage(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    private static final class CameraChoice {
        final String id;
        final Size size;
        final int sensorOrientation;
        final boolean realtimeTimestamps;

        CameraChoice(String id, Size size, int sensorOrientation, boolean realtimeTimestamps) {
            this.id = id;
            this.size = size;
            this.sensorOrientation = sensorOrientation;
            this.realtimeTimestamps = realtimeTimestamps;
        }
    }

    private static final class PreviewStats {
        final long received;
        final long rendered;
        final long dropped;
        final double latencyMs;
        final double frameIntervalMs;

        PreviewStats(long received, long rendered, long dropped, double latencyMs, double frameIntervalMs) {
            this.received = received;
            this.rendered = rendered;
            this.dropped = dropped;
            this.latencyMs = latencyMs;
            this.frameIntervalMs = frameIntervalMs;
        }
    }
}
