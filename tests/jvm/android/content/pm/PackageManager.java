package android.content.pm;

public final class PackageManager {
    public static final int PERMISSION_GRANTED = 0;
    public static final String FEATURE_CAMERA_ANY = "camera";
    public static final String FEATURE_MICROPHONE = "microphone";
    public static final String FEATURE_BLUETOOTH = "bluetooth";
    public static final String FEATURE_CONSUMER_IR = "ir";
    public boolean hasSystemFeature(String feature) { return false; }
}
