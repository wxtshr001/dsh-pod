package io.github.localsensorbridge;

import android.content.Context;

/** PhoneHW Java ABI 1. Implement with a public no-argument constructor. */
public interface DexPlugin {
    String call(Context context, String input) throws Exception;
}
