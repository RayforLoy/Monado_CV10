// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Pure controller-combination decision, shared by the native prober (through
 * {@link Cv10ControllerConfig#controllerLayout}) and the no-device self-test.
 * No Android dependency here so it can be compiled and tested on the host.
 */
final class Cv10ControllerLayout {
    /**
     * User-selectable FALLBACK modes. Values are stable: they are persisted as an int.
     * The default layout is always a left+right 6DoF kit pair whenever the kit is
     * capable; these modes only decide what to use when a kit hand cannot be found.
     */
    static final int MODE_AUTO = 0;         // Fallback: phone (+ CF20) automatically.
    static final int MODE_KIT_BOTH = 1;     // Fallback: keep trying the kit pair (do not downgrade).
    static final int MODE_KIT_ONE_PHONE = 2; // Fallback: one kit hand (right) + phone (left).
    static final int MODE_PHONE_CF20 = 3;   // Fallback: phone (left) + CF20 (right), 3DoF.

    /** Concrete device layouts returned to the native prober. Keep in sync with android_prober.c. */
    static final int LAYOUT_KIT_PAIR = 0;      // two 6DoF kit controllers
    static final int LAYOUT_KIT_ONE_PHONE = 1; // right kit + left phone
    static final int LAYOUT_PHONE_CF20 = 2;    // left phone + right CF20 (+ phone buttons)

    private Cv10ControllerLayout() {}

    /**
     * Startup layout decision.
     *
     * <p>The default is ALWAYS a left+right 6DoF kit pair whenever the kit is capable —
     * the saved mode is a FALLBACK policy, not a first choice. Only when the kit is
     * unusable do we honour the mode to pick the fallback combination. This keeps the
     * user on full 6DoF by default and only degrades when a kit hand cannot be found.
     *
     * @param mode       saved fallback policy (one of MODE_*)
     * @param kitCapable whether the 6DoF locator kit is usable this session
     * @return one of the LAYOUT_* constants
     */
    static int resolve(int mode, boolean kitCapable) {
        if (kitCapable) {
            // Default: ALWAYS full 6DoF. The saved mode is a fallback policy, never
            // a reason to skip a perfectly good kit at session start.
            return LAYOUT_KIT_PAIR;
        }
        // Kit kit not usable at startup: apply the saved fallback policy. With no
        // kit hardware, even the 6DoF-only policies cannot bring a kit hand up.
        return LAYOUT_PHONE_CF20;
    }

    /**
     * Runtime fallback layout when a kit hand goes offline mid-session.
     * The session does not switch back automatically; a new session re-runs
     * {@link #resolve(int, boolean)} and prefers the kit again.
     *
     * @param mode saved fallback policy
     * @return the layout to degrade to while the kit hand is offline
     */
    static int runtimeFallback(int mode) {
        switch (mode) {
            case MODE_KIT_ONE_PHONE:
                return LAYOUT_KIT_ONE_PHONE; // keep one kit hand + phone
            case MODE_KIT_BOTH:
            case MODE_PHONE_CF20:
            case MODE_AUTO:
            default:
                return LAYOUT_PHONE_CF20; // phone (left) + CF20 (right)
        }
    }

    static boolean validMode(int mode) {
        return mode >= MODE_AUTO && mode <= MODE_PHONE_CF20;
    }

    static String label(int mode) {
        switch (mode) {
            case MODE_KIT_BOTH: return "回退：坚持双 6DoF · Keep kit pair";
            case MODE_KIT_ONE_PHONE: return "回退：单手 kit + 手机 · Kit + phone";
            case MODE_PHONE_CF20: return "回退：手机 + 3DoF 手柄 · Phone + CF20";
            case MODE_AUTO:
            default: return "回退：自动（默认手机 + CF20）· Auto";
        }
    }
}
