package io.github.localsensorbridge;

import static android.Manifest.permission.*;
import java.util.Arrays;
import java.util.Set;

/** Run with java -ea and android.jar on the classpath. No device or Bluetooth stack. */
public final class BluetoothAccessTest {
    public static void main(String[] args) {
        var nearby = Set.of(BLUETOOTH_SCAN, BLUETOOTH_CONNECT);
        assert Arrays.equals(BluetoothAccess.missing(28, nearby::contains),
                new String[]{ACCESS_COARSE_LOCATION});
        assert Arrays.equals(BluetoothAccess.missing(30, nearby::contains),
                new String[]{ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION});
        assert BluetoothAccess.missing(31, nearby::contains).length == 0;
        assert Arrays.equals(BluetoothAccess.missing(35, p -> false),
                new String[]{BLUETOOTH_SCAN, BLUETOOTH_CONNECT});
        assert Arrays.equals(BluetoothAccess.missing(28, ACCESS_COARSE_LOCATION::equals),
                new String[]{BLUETOOTH_SCAN, BLUETOOTH_CONNECT});
        assert BluetoothAccess.missing(28, p -> !ACCESS_FINE_LOCATION.equals(p)).length == 0;
        assert BluetoothAccess.missing(29, p -> !ACCESS_FINE_LOCATION.equals(p)).length == 2;
        System.out.println("Bluetooth permission selection passed");
    }
}
