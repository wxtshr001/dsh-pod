package io.github.localsensorbridge;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import java.io.FileInputStream;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Foreground, user-invoked system actions. All methods are confined to the main thread. */
final class PageSystem implements AutoCloseable {
    private final Activity activity;
    private final BooleanSupplier active;
    private final Consumer<String> events;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private TextToSpeech speech;
    private boolean closed;
    private int speechGeneration;
    private int focusGeneration;
    private AudioFocusRequest focus;
    private String focusOwner;

    PageSystem(Activity activity, BooleanSupplier active, Consumer<String> events) {
        this.activity = activity;
        this.active = active;
        this.events = events;
    }

    /** Called on the main thread only, after the host verifies capability and a fresh tap. */
    JSONObject call(String action, String payload, AppStore.Release release) {
        if (closed || !active.getAsBoolean() || release == null || !release.usable()) return error("inactive");
        try {
            if (payload == null || payload.length() > 8192) return error("invalid_parameters");
            JSONObject args = new JSONObject(payload);
            switch (action) {
                case "features": return features();
                case "usbInterfaces": return usbInterfaces();
                case "settings": return settings(args.optString("panel"));
                case "audioDevices": return audioDevices();
                case "play": return play(args, release);
                case "stopAudio": stopAudio(); return accepted();
                case "speak": return speak(args);
                case "stopSpeech": stopSpeech(); return accepted();
                case "shareText": return share(args);
                case "calendar": return calendar(args);
                case "clock": return clock();
                default: return error("invalid_action");
            }
        } catch (ActivityNotFoundException | SecurityException e) {
            return error("system_app_unavailable");
        } catch (Exception e) {
            return error("invalid_parameters");
        }
    }

    private JSONObject features() throws Exception {
        PackageManager pm = activity.getPackageManager();
        return new JSONObject().put("usbHost", pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST))
                .put("ble", pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
                .put("nfc", pm.hasSystemFeature(PackageManager.FEATURE_NFC));
    }

    // No device paths, serials or permission prompts. Transfer still goes through PHW3.
    private JSONObject usbInterfaces() throws Exception {
        android.hardware.usb.UsbManager manager = activity.getSystemService(android.hardware.usb.UsbManager.class);
        if (manager == null) return error("usb_unavailable");
        JSONArray devices = new JSONArray();
        boolean truncated = false;
        int remaining = 64;
        for (android.hardware.usb.UsbDevice device : manager.getDeviceList().values()) {
            if (devices.length() >= 16 || remaining <= 0) { truncated = true; break; }
            JSONArray interfaces = new JSONArray();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                if (remaining-- <= 0) { truncated = true; break; }
                android.hardware.usb.UsbInterface item = device.getInterface(i);
                int bulkIn = 0, bulkOut = 0;
                for (int k = 0; k < item.getEndpointCount(); k++) {
                    android.hardware.usb.UsbEndpoint ep = item.getEndpoint(k);
                    if (ep.getType() != android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == android.hardware.usb.UsbConstants.USB_DIR_IN) bulkIn++;
                    else bulkOut++;
                }
                interfaces.put(new JSONObject().put("class", item.getInterfaceClass())
                        .put("subclass", item.getInterfaceSubclass()).put("protocol", item.getInterfaceProtocol())
                        .put("bulkIn", bulkIn).put("bulkOut", bulkOut));
            }
            devices.put(new JSONObject().put("interfaces", interfaces).put("permitted", manager.hasPermission(device)));
        }
        return new JSONObject().put("devices", devices).put("truncated", truncated);
    }

    private JSONObject settings(String panel) {
        String target = switch (panel) {
            case "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS;
            case "nfc" -> android.provider.Settings.ACTION_NFC_SETTINGS;
            case "sound" -> android.provider.Settings.ACTION_SOUND_SETTINGS;
            case "location" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS;
            default -> null;
        };
        if (target == null) return error("invalid_parameters");
        activity.startActivity(new Intent(target));
        return accepted();
    }

    private AudioDeviceInfo[] outputs() {
        AudioManager manager = activity.getSystemService(AudioManager.class);
        return manager == null ? new AudioDeviceInfo[0] : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
    }

    private JSONObject audioDevices() throws Exception {
        JSONArray devices = new JSONArray();
        for (AudioDeviceInfo device : outputs()) {
            devices.put(new JSONObject().put("id", device.getId()).put("type", device.getType())
                    .put("name", device.getProductName().toString()));
        }
        return new JSONObject().put("devices", devices);
    }

    private JSONObject play(JSONObject args, AppStore.Release release) throws Exception {
        String key = args.optString("path", "");
        Path file = PageFiles.source(release, key);
        if (file == null) return error("file_unavailable");
        int id = args.optInt("deviceId", 0);
        AudioDeviceInfo selected = null;
        if (id != 0) {
            for (AudioDeviceInfo device : outputs()) if (device.getId() == id) selected = device;
            if (selected == null) return error("device_unavailable");
        }
        stopAudio();
        stopSpeech();
        if (!requestFocus("audio")) return error("audio_focus_denied");
        try {
            MediaPlayer next = new MediaPlayer();
            player = next;
            next.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            if (selected != null && !next.setPreferredDevice(selected)) {
                stopAudio();
                return error("device_unavailable");
            }
            try (FileInputStream input = new FileInputStream(file.toFile())) {
                next.setDataSource(input.getFD());
            }
            next.setOnPreparedListener(p -> {
                if (player != p) return;
                if (closed || !active.getAsBoolean() || !release.usable()) { stopAudio(); return; }
                try { p.start(); emit("audio", "playing", null); }
                catch (RuntimeException e) { stopAudio(); emit("audio", "error", "playback_failed"); }
            });
            next.setOnCompletionListener(p -> {
                if (player == p) { stopAudio(); emit("audio", "ended", null); }
            });
            next.setOnErrorListener((p, what, extra) -> {
                if (player == p) { stopAudio(); emit("audio", "error", "playback_failed"); }
                return true;
            });
            next.prepareAsync();
            return accepted();
        } catch (Exception e) {
            stopAudio();
            return error("playback_failed");
        }
    }

    private void stopAudio() {
        MediaPlayer old = player;
        player = null;
        if (old != null) old.release();
        if ("audio".equals(focusOwner)) releaseFocus();
    }

    private JSONObject speak(JSONObject args) throws Exception {
        String text = args.optString("text", "");
        if (!PageSystemArgs.text(text, 2000)) return error("invalid_parameters");
        // One pending utterance at a time; replacing it invalidates older init callbacks.
        stopSpeech();
        stopAudio();
        if (!requestFocus("speech")) return error("audio_focus_denied");
        final int generation = speechGeneration;
        try {
            speech = new TextToSpeech(activity.getApplicationContext(), status -> main.post(() -> {
                if (closed || generation != speechGeneration || speech == null || !active.getAsBoolean()) return;
                try {
                    if (status != TextToSpeech.SUCCESS || !selectOfflineVoice(speech)) {
                        stopSpeech();
                        emit("speech", "error", "offline_voice_unavailable");
                        return;
                    }
                    speech.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                    speech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String id) { }
                        @Override public void onDone(String id) { speechFinished(generation, null); }
                        @Override public void onError(String id) { speechFinished(generation, "speech_failed"); }
                    });
                    int result = speech.speak(text, TextToSpeech.QUEUE_FLUSH, null, "phonehw");
                    if (result != TextToSpeech.SUCCESS) {
                        stopSpeech();
                        emit("speech", "error", "speech_failed");
                    } else emit("speech", "started", null);
                } catch (RuntimeException e) {
                    stopSpeech();
                    emit("speech", "error", "speech_failed");
                }
            }));
        } catch (RuntimeException e) {
            stopSpeech();
            return error("offline_voice_unavailable");
        }
        return accepted();
    }

    private void speechFinished(int generation, String failure) {
        main.post(() -> {
            if (closed || generation != speechGeneration || speech == null) return;
            stopSpeech();
            emit("speech", failure == null ? "ended" : "error", failure);
        });
    }

    private static boolean selectOfflineVoice(TextToSpeech engine) {
        Set<Voice> voices = engine.getVoices();
        if (voices == null) return false;
        Locale preferred = Locale.getDefault();
        Voice fallback = null;
        for (Voice voice : voices) {
            if (voice.isNetworkConnectionRequired()) continue;
            if (fallback == null) fallback = voice;
            if (voice.getLocale().getLanguage().equals(preferred.getLanguage())) {
                if (engine.setVoice(voice) == TextToSpeech.SUCCESS) return true;
            }
        }
        return fallback != null && engine.setVoice(fallback) == TextToSpeech.SUCCESS;
    }

    private void stopSpeech() {
        speechGeneration++;
        TextToSpeech old = speech;
        speech = null;
        if (old != null) { old.stop(); old.shutdown(); }
        if ("speech".equals(focusOwner)) releaseFocus();
    }

    private boolean requestFocus(String owner) {
        AudioManager manager = activity.getSystemService(AudioManager.class);
        if (manager == null) return false;
        final int generation = ++focusGeneration;
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage("speech".equals(owner) ? AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY : AudioAttributes.USAGE_MEDIA)
                .setContentType("speech".equals(owner) ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(change -> {
                    if (change >= 0 || generation != focusGeneration) return;
                    if ("audio".equals(owner)) stopAudio(); else stopSpeech();
                    emit(owner, "interrupted", null);
                }, main).build();
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false;
        focus = request;
        focusOwner = owner;
        return true;
    }

    private void releaseFocus() {
        focusGeneration++;
        AudioFocusRequest old = focus;
        focus = null;
        focusOwner = null;
        AudioManager manager = activity.getSystemService(AudioManager.class);
        if (old != null && manager != null) manager.abandonAudioFocusRequest(old);
    }

    private JSONObject share(JSONObject args) throws Exception {
        String text = args.optString("text", "");
        if (!PageSystemArgs.text(text, 4000)) return error("invalid_parameters");
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        activity.startActivity(Intent.createChooser(send, "分享文本"));
        return accepted();
    }

    private JSONObject calendar(JSONObject args) throws Exception {
        String title = args.optString("title", "");
        long begin = args.optLong("begin", -1), end = args.optLong("end", -1);
        if (!PageSystemArgs.calendar(title, begin, end)) return error("invalid_parameters");
        Intent intent = new Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end);
        activity.startActivity(intent);
        return accepted();
    }

    private JSONObject clock() {
        activity.startActivity(new Intent(AlarmClock.ACTION_SHOW_ALARMS));
        return accepted();
    }

    private void emit(String kind, String state, String failure) {
        if (closed || !active.getAsBoolean()) return;
        try {
            JSONObject event = new JSONObject().put("kind", kind).put("state", state);
            if (failure != null) event.put("error", failure);
            events.accept(event.toString());
        } catch (Exception ignored) { }
    }

    private static JSONObject accepted() { return json("accepted", true); }
    private static JSONObject error(String error) { return json("error", error); }
    private static JSONObject json(String name, Object value) {
        try { return new JSONObject().put(name, value); }
        catch (Exception impossible) { return new JSONObject(); }
    }

    /** Stop sound whenever the host page loses the foreground. */
    void pause() { stopAudio(); stopSpeech(); }

    @Override public void close() { closed = true; pause(); }
}
