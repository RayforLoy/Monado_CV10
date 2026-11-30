// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/** Runtime-private configuration; clients obtain their pad over their existing Monado connection. */
public final class Cv10ControllerRoles {
    public static final int AUTO = 0, PHONE_ONLY = 1, SWAPPED = 2;
    public static final int HAND_AUTO = 0, HAND_RIGHT = 1, HAND_LEFT = 2;
    private static volatile long cf20ReportNs;
    private Cv10ControllerRoles() {}
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("cv10_controller_roles", Context.MODE_PRIVATE);
    }
    public static int storedMode(Context context) { return prefs(context).getInt("mode", AUTO); }
    public static int mode(Context context) {
        int mode = storedMode(context);
        // Disabling the phone also makes a paired CF20 available after a phone-only session.
        return mode == PHONE_ONLY && !enabled(context) ? AUTO : mode;
    }
    public static boolean enabled(Context context) { return prefs(context).getBoolean("phone", true); }
    public static int storedHand(Context context) { return prefs(context).getInt("phone_hand", HAND_AUTO); }
    public static boolean storedPhoneIsRight(Context context) {
        int hand = storedHand(context);
        if (hand == HAND_RIGHT) return true;
        if (hand == HAND_LEFT) return false;
        return storedMode(context) != AUTO;
    }
    public static void noteCf20Report(long timestamp) { cf20ReportNs = timestamp; }
    public static boolean phoneIsRight(Context context) {
        int hand = storedHand(context);
        if (hand == HAND_RIGHT) return true;
        if (hand == HAND_LEFT) return false;
        long age = System.nanoTime() - cf20ReportNs;
        return mode(context) != AUTO || cf20ReportNs == 0 || age < 0 || age > 250_000_000L;
    }
    public static void save(Context context, boolean enabled, int mode) {
        if (mode < AUTO || mode > SWAPPED) throw new IllegalArgumentException("Invalid controller role");
        prefs(context).edit().putBoolean("phone", enabled).putInt("mode", mode).apply();
    }
    public static void saveHand(Context context, boolean enabled, boolean right) {
        int hand = right ? HAND_RIGHT : HAND_LEFT;
        // Keep the legacy role field in sync so the native CF20 role assignment
        // puts the physical controller in the opposite hand.
        int mode = right ? SWAPPED : AUTO;
        prefs(context).edit().putBoolean("phone", enabled).putInt("phone_hand", hand).putInt("mode", mode).apply();
    }
}
