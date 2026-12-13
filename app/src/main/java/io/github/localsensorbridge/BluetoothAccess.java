package io.github.localsensorbridge;

import static android.Manifest.permission.*;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;
import android.app.Activity;
import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** One foreground permission request per page. A grant never starts a session. */
final class BluetoothAccess {
    static final int REQUEST = 74;
    private Consumer<String> pending;

    // The integrated host targets 28. Modern hosts declare SCAN with neverForLocation.
    static String[] missing(int target, Predicate<String> granted) {
        var permissions = new ArrayList<String>();
        if (!granted.test(BLUETOOTH_SCAN)) permissions.add(BLUETOOTH_SCAN);
        if (!granted.test(BLUETOOTH_CONNECT)) permissions.add(BLUETOOTH_CONNECT);
        if (target < 29 && !granted.test(ACCESS_COARSE_LOCATION)) {
            permissions.add(ACCESS_COARSE_LOCATION);
        } else if (target >= 29 && target < 31 && !granted.test(ACCESS_FINE_LOCATION)) {
            // Android 12+ requires asking for coarse alongside precise location.
            permissions.add(ACCESS_COARSE_LOCATION);
            permissions.add(ACCESS_FINE_LOCATION);
        }
        return permissions.toArray(new String[0]);
    }

    static boolean legacyDeclared(Activity activity) {
        return activity.getApplicationInfo().targetSdkVersion >= 31 ||
                (activity.checkSelfPermission(BLUETOOTH) == PERMISSION_GRANTED &&
                 activity.checkSelfPermission(BLUETOOTH_ADMIN) == PERMISSION_GRANTED);
    }

    private static String[] missing(Activity activity) {
        return missing(activity.getApplicationInfo().targetSdkVersion,
                name -> activity.checkSelfPermission(name) == PERMISSION_GRANTED);
    }

    static boolean granted(Activity activity) {
        return legacyDeclared(activity) && missing(activity).length == 0;
    }

    void request(Activity activity, Consumer<String> reply) {
        if (pending != null) {
            reply.accept("{\"granted\":false,\"error\":\"permission_busy\"}");
            return;
        }
        if (!legacyDeclared(activity)) {
            reply.accept("{\"granted\":false,\"error\":\"bluetooth_not_declared\"}");
            return;
        }
        String[] needed = missing(activity);
        if (needed.length == 0) {
            reply.accept("{\"granted\":true}");
            return;
        }
        pending = reply;
        try {
            activity.requestPermissions(needed, REQUEST);
        } catch (RuntimeException e) {
            pending = null;
            reply.accept("{\"granted\":false,\"error\":\"permission_unavailable\"}");
        }
    }

    void result(Activity activity, int code, int[] grants) {
        if (code != REQUEST || pending == null) return;
        Consumer<String> reply = pending;
        pending = null;
        reply.accept(granted(activity) ? "{\"granted\":true}" :
                grants == null || grants.length == 0 ? "{\"granted\":false,\"error\":\"permission_cancelled\"}" :
                "{\"granted\":false,\"error\":\"bluetooth_denied\"}");
    }
}
