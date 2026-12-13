package android.content;

import java.io.File;

/** Stand-in for AppStore's only Android dependency in the filesystem tests. */
public record Context(File getFilesDir) {
    public android.content.pm.PackageManager getPackageManager() { return new android.content.pm.PackageManager(); }
    public int checkSelfPermission(String permission) { return -1; }
}
