// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.util.Log;
import java.lang.reflect.Method;

/**
 * Kit HOME button gesture, aligned with the CF20/phone paths: while the
 * button is held its bit is withheld; a long press (>600 ms) fires the
 * native view recenter and emits nothing, a short press pulses on release.
 * The recenter entry point is the runtime's private static native
 * Cv10ControllerLauncherInput.nativeRequestViewRecenter, invoked
 * reflectively so no compile-time dependency on that class is needed.
 */
final class HomeGesture {
    private static final long LONG_PRESS_NS = 600_000_000L;
    private static final long PULSE_NS = 200_000_000L;
    private static final long[] sinceNs = new long[2];
    private static final boolean[] fired = new boolean[2];
    private static final long[] pulseUntilNs = new long[2];
    private static boolean recenterResolved;
    private static Method nativeRecenter;

    private HomeGesture() {}

    /** Returns true when the HOME bit should be emitted this sample. */
    static boolean update(boolean right, boolean pressed, long nowNs) {
        int hand = right ? 1 : 0;
        if (pressed) {
            if (sinceNs[hand] == 0) {
                sinceNs[hand] = nowNs;
            } else if (!fired[hand] && nowNs - sinceNs[hand] > LONG_PRESS_NS) {
                fired[hand] = true;
                recenter(nowNs);
            }
            return false;
        }
        if (sinceNs[hand] != 0 && !fired[hand]) {
            pulseUntilNs[hand] = nowNs + PULSE_NS;
        }
        sinceNs[hand] = 0;
        fired[hand] = false;
        return nowNs < pulseUntilNs[hand];
    }

    private static void recenter(long nowNs) {
        try {
            if (!recenterResolved) {
                recenterResolved = true;
                Class<?> cls = Class.forName(
                        "org.freedesktop.monado.openxr_runtime.Cv10ControllerLauncherInput");
                nativeRecenter = cls.getDeclaredMethod("nativeRequestViewRecenter", long.class);
                nativeRecenter.setAccessible(true);
            }
            if (nativeRecenter != null) {
                nativeRecenter.invoke(null, nowNs);
                Cv10KitTrackingService.recenterPointers();
                Log.i("Cv10KitTracking", "long-press HOME recentered view");
            } else {
                Log.w("Cv10KitTracking", "view recenter entry point unavailable");
            }
        } catch (Throwable failure) {
            Log.w("Cv10KitTracking", "long-press HOME recenter failed: " + failure);
        }
    }
}
