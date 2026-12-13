// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Controller-combination preference and the JNI bridge used by the native prober.
 * The decision itself lives in {@link Cv10ControllerLayout} (pure, no Android deps)
 * so the host self-test exercises exactly the code the prober runs.
 */
final class Cv10ControllerConfig {
    private static final String PREFS = "cv10_controller";
    private static final String MODE_KEY = "controller_mode";

    private Cv10ControllerConfig() {}

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static int mode(Context context) {
        return mode(preferences(context));
    }

    static int mode(SharedPreferences prefs) {
        int value = prefs.getInt(MODE_KEY, Cv10ControllerLayout.MODE_AUTO);
        return Cv10ControllerLayout.validMode(value) ? value : Cv10ControllerLayout.MODE_AUTO;
    }

    static synchronized void save(Context context, int mode) {
        int value = Cv10ControllerLayout.validMode(mode) ? mode : Cv10ControllerLayout.MODE_AUTO;
        preferences(context).edit().putInt(MODE_KEY, value).apply();
    }

    /**
     * JNI entry point, called reflectively by the native prober at session start.
     * The native side passes the kit capability it already probed for the head, so
     * the side-effecting sixDofCapable() probe is never run twice.
     */
    static int controllerLayout(Context context, boolean kitCapable) {
        return Cv10ControllerLayout.resolve(mode(context), kitCapable);
    }
}
