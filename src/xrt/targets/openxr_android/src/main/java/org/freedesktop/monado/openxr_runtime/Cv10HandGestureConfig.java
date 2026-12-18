// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Per-gesture shortcut mapping for the bare-hand CF20 device.
 *
 * <p>Seven static gestures (hand_pointer HandGesture ids 1..7) can each be switched on or off
 * and bound to one action. The mapping is stored in SharedPreferences so the kit activity can
 * edit it while the runtime is not running; cv10_hand.c polls {@link #encode(Context)} every
 * 500 ms through {@link Cv10HandActions#gestureConfig()} and applies changes live.
 */
public final class Cv10HandGestureConfig {
    public static final int GESTURE_NONE = 0;
    public static final int GESTURE_FIST = 1;
    public static final int GESTURE_PALM = 2;
    public static final int GESTURE_POINT = 3;
    public static final int GESTURE_THUMB_DOWN = 4;
    public static final int GESTURE_THUMB_UP = 5;
    public static final int GESTURE_VICTORY = 6;
    public static final int GESTURE_ILOVE = 7;

    /** Action codes shared with cv10_hand.c (enum cv10_hand_action); 0 disables the gesture. */
    public static final int ACTION_NONE = 0;
    public static final int ACTION_BACK = 1;
    public static final int ACTION_HOME = 2;
    public static final int ACTION_MENU = 3;
    public static final int ACTION_VOLUME_UP = 4;
    public static final int ACTION_VOLUME_DOWN = 5;
    public static final int ACTION_SELECT = 6;
    public static final int ACTION_MEDIA_PLAY_PAUSE = 7;

    private static final String PREFS = "cv10_hand_gestures";
    private static final int[] GESTURES = {
        GESTURE_FIST, GESTURE_PALM, GESTURE_POINT, GESTURE_THUMB_DOWN,
        GESTURE_THUMB_UP, GESTURE_VICTORY, GESTURE_ILOVE
    };
    private static final String[] GESTURE_LABELS = {
        "握拳 Closed_Fist",
        "张开手掌 Open_Palm",
        "食指指上 Pointing_Up",
        "拇指朝下 Thumb_Down",
        "拇指朝上 Thumb_Up",
        "V 字 Victory",
        "我爱你 ILoveYou"
    };
    /** Spinner labels; index + 1 is the action code. */
    public static final String[] ACTION_LABELS = {
        "返回 Back",
        "桌面 Home",
        "菜单 Menu",
        "音量 + Volume+",
        "音量 - Volume-",
        "确认/点击 Select",
        "播放/暂停 Play/Pause"
    };
    /** Indexed by gesture id 1..7; index 0 is unused. Must match cv10_hand.c defaults. */
    private static final int[] DEFAULT_ACTIONS = {
        ACTION_NONE,
        ACTION_SELECT,      // Closed_Fist
        ACTION_MENU,        // Open_Palm
        ACTION_BACK,        // Pointing_Up
        ACTION_VOLUME_DOWN, // Thumb_Down
        ACTION_VOLUME_UP,   // Thumb_Up
        ACTION_BACK,        // Victory
        ACTION_HOME         // ILoveYou
    };

    private Cv10HandGestureConfig() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String keyOn(int gesture) { return "g" + gesture + "_on"; }
    private static String keyAction(int gesture) { return "g" + gesture + "_action"; }

    private static boolean validAction(int action) {
        return action >= ACTION_BACK && action <= ACTION_MEDIA_PLAY_PAUSE;
    }

    public static boolean enabled(Context context, int gesture) {
        return prefs(context).getBoolean(keyOn(gesture), true);
    }

    public static int action(Context context, int gesture) {
        int action = prefs(context).getInt(keyAction(gesture), DEFAULT_ACTIONS[gesture]);
        return validAction(action) ? action : DEFAULT_ACTIONS[gesture];
    }

    public static void save(Context context, int gesture, boolean enabled, int action) {
        if (!validAction(action)) action = DEFAULT_ACTIONS[gesture];
        prefs(context).edit()
                .putBoolean(keyOn(gesture), enabled)
                .putInt(keyAction(gesture), action)
                .apply();
    }

    public static void reset(Context context) {
        prefs(context).edit().clear().apply();
    }

    public static String gestureLabel(int gesture) {
        return gesture >= GESTURE_FIST && gesture <= GESTURE_ILOVE
                ? GESTURE_LABELS[gesture - 1] : "?";
    }

    public static int[] gestures() {
        return GESTURES.clone();
    }

    /** Effective action per gesture id (0 = disabled), as sent to cv10_hand.c. */
    public static int[] effectiveActions(Context context) {
        int[] map = new int[8];
        for (int gesture : GESTURES) {
            map[gesture] = enabled(context, gesture) ? action(context, gesture) : ACTION_NONE;
        }
        return map;
    }

    /** Comma-separated action codes for gesture ids 1..7, e.g. {@code "6,3,1,5,4,1,2"}. */
    public static String encode(Context context) {
        int[] map = effectiveActions(context);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < GESTURES.length; i++) {
            if (i > 0) text.append(',');
            text.append(map[GESTURES[i]]);
        }
        return text.toString();
    }
}
