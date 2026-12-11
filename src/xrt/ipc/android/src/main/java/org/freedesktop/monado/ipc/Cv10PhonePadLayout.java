// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import java.util.Arrays;
import org.freedesktop.monado.auxiliary.Cv10ControllerActions;

/** Layout shared by the runtime overlay, the client window and the editor. */
public final class Cv10PhonePadLayout {
    static final int JOYSTICK = 0, TRIGGER = 1, MENU = 2, CENTER = 3, STICK = 4, HIDE = 5;
    static final int VOLUME = 6, HOME = 7, A = 8, B = 9, X = 10, Y = 11;
    static final int GRIP_R = 12, LATCH_R = 13, GRIP_L = 14, LATCH_L = 15;
    static final int SCREENSHOT = 16, CONTROL_COUNT = 17;
    private static final int RIGHT_BUTTONS = (1 << A) | (1 << B) | (1 << GRIP_R) | (1 << LATCH_R);
    private static final int LEFT_BUTTONS = (1 << X) | (1 << Y) | (1 << GRIP_L) | (1 << LATCH_L);
    private static final int COMMON = (1 << JOYSTICK) | (1 << TRIGGER) | (1 << STICK) |
            (1 << VOLUME) | (1 << SCREENSHOT);
    static final int[] OPTIONAL = {TRIGGER, MENU, STICK, HOME, A, B, X, Y, GRIP_R, LATCH_R, GRIP_L, LATCH_L, SCREENSHOT};
    static final int[] KEY_CHOICES = {-1, TRIGGER, MENU, STICK, HOME, A, B, X, Y, GRIP_R, LATCH_R, GRIP_L, LATCH_L};
    private static final int DEFAULT_TRIGGER = 180, DEFAULT_BUTTONS = 56, DEFAULT_ORDER = 0xe4;
    private static final int SCALE = 10000, LEGACY_LENGTH = 3, WIRE_LENGTH = LEGACY_LENGTH + 4 * CONTROL_COUNT + 4;
    private static final int PREVIOUS_WIRE_LENGTH = WIRE_LENGTH - 4;
    private static final int HAND = WIRE_LENGTH - 4, ENABLED = HAND + 1, UP = HAND + 2;
    private static final String PREFS = "cv10_phone_pad_layout";
    private static final String PLACEMENTS = "placements_v1";
    private final int[] values;

    private Cv10PhonePadLayout(int[] values) {
        this.values = values;
    }

    static Cv10PhonePadLayout read(Context context, boolean right) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String saved = prefs.getString(key(right), right ? prefs.getString(PLACEMENTS, "") : "");
        if (!saved.isEmpty()) {
            String[] parts = saved.split(",");
            if (parts.length == WIRE_LENGTH || parts.length == PREVIOUS_WIRE_LENGTH || (right && parts.length == 27)) {
                int[] values = new int[parts.length];
                try {
                    for (int i = 0; i < values.length; i++) values[i] = Integer.parseInt(parts[i]);
                    Cv10PhonePadLayout layout = fromWire(values);
                    // The slot decides the hand; a stale hand flag in the stored
                    // profile must not flip the layout to the opposite hand.
                    layout.values[HAND] = right ? 1 : 0;
                    return layout;
                } catch (NumberFormatException e) {
                    // Fall back to the previous layout if the stored profile is malformed.
                }
            }
        }
        if (!right) return defaults(false);
        return fromWire(new int[] {prefs.getInt("trigger_dp", DEFAULT_TRIGGER),
                prefs.getInt("buttons_dp", DEFAULT_BUTTONS), prefs.getInt("order", DEFAULT_ORDER)});
    }

    private static Cv10PhonePadLayout defaults(boolean right) {
        Cv10PhonePadLayout layout = new Cv10PhonePadLayout(new int[WIRE_LENGTH]);
        layout.values[HAND] = right ? 1 : 0;
        layout.reset();
        return layout;
    }

    static Cv10PhonePadLayout fromWire(int[] wire) {
        boolean modern = wire != null && wire.length == WIRE_LENGTH;
        boolean previous = wire != null && wire.length == PREVIOUS_WIRE_LENGTH;
        int savedHand = modern || previous ? wire.length - 4 : -1;
        Cv10PhonePadLayout result = defaults(savedHand < 0 || wire[savedHand] != 0);
        if (wire == null || (wire.length != LEGACY_LENGTH && wire.length != 27 && !modern && !previous)) return result;
        if (previous) {
            System.arraycopy(wire, 0, result.values, 0, savedHand);
            System.arraycopy(wire, savedHand, result.values, HAND, 4);
            result.enable(SCREENSHOT, true);
        } else {
            System.arraycopy(wire, 0, result.values, 0, wire.length);
        }
        result.values[0] = clamp(wire[0], 60, 240);
        result.values[1] = clamp(wire[1], 48, 88);
        int seen = 0;
        for (int i = 0; i < 4; i++) seen |= 1 << result.bottomControl(i);
        result.values[2] = seen == (0xf << MENU) ? wire[2] & 0xff : DEFAULT_ORDER;
        result.values[ENABLED] |= (1 << JOYSTICK) | (1 << VOLUME);
        result.values[ENABLED] &= ~((1 << CENTER) | (1 << HIDE));
        // Symmetric hands: A/B + Home on the right, X/Y + Menu on the left.
        // Migrate old left layouts in place, keeping the button's placement.
        if (!result.right() && result.enabled(HOME) && !result.enabled(MENU)) {
            int[] homePlacement = result.placement(HOME);
            int[] menuPlacement = result.placement(MENU);
            result.enable(HOME, false);
            result.enable(MENU, true);
            result.restorePlacement(HOME, menuPlacement);
            result.restorePlacement(MENU, homePlacement);
        }
        return result;
    }

    static int action(int control) {
        switch (control) {
            case TRIGGER: return Cv10ControllerActions.TRIGGER;
            case MENU: return Cv10ControllerActions.MENU;
            case STICK: return Cv10ControllerActions.STICK;
            case HOME: return Cv10ControllerActions.HOME;
            case A: return Cv10ControllerActions.explicit(Cv10ControllerActions.A, true);
            case B: return Cv10ControllerActions.explicit(Cv10ControllerActions.B, true);
            case X: return Cv10ControllerActions.explicit(Cv10ControllerActions.X, false);
            case Y: return Cv10ControllerActions.explicit(Cv10ControllerActions.Y, false);
            case GRIP_R: return Cv10ControllerActions.explicit(Cv10ControllerActions.GRIP, true);
            case LATCH_R: return Cv10ControllerActions.explicit(Cv10ControllerActions.GRIP_TOGGLE, true);
            case GRIP_L: return Cv10ControllerActions.explicit(Cv10ControllerActions.GRIP, false);
            case LATCH_L: return Cv10ControllerActions.explicit(Cv10ControllerActions.GRIP_TOGGLE, false);
            default: return 0;
        }
    }

    static int label(int control) {
        switch (control) {
            case TRIGGER: return R.string.cv10_pad_trigger;
            case MENU: return R.string.cv10_pad_menu;
            case STICK: return R.string.cv10_pad_stick_click;
            case HIDE: return R.string.cv10_pad_hide;
            case HOME: return R.string.cv10_pad_home;
            case A: return R.string.cv10_pad_a;
            case B: return R.string.cv10_pad_b;
            case X: return R.string.cv10_pad_x;
            case Y: return R.string.cv10_pad_y;
            case GRIP_R: return R.string.cv10_pad_grip_r;
            case LATCH_R: return R.string.cv10_pad_latch_r;
            case GRIP_L: return R.string.cv10_pad_grip_l;
            case LATCH_L: return R.string.cv10_pad_latch_l;
            case SCREENSHOT: return R.string.cv10_pad_screenshot;
            default: return R.string.cv10_pad_system_volume;
        }
    }

    boolean right() { return values[HAND] != 0; }
    boolean enabled(int control) { return (values[ENABLED] & (1 << control)) != 0; }
    void enable(int control, boolean enabled) {
        if (enabled) values[ENABLED] |= 1 << control;
        else values[ENABLED] &= ~(1 << control);
    }
    int keyControl(int axis) { return values[UP + axis]; }
    void setKeyControl(int axis, int control) { values[UP + axis] = control; }
    public static int volumeBinding(Context context, boolean right, int axis) {
        return action(read(context, right).keyControl(axis));
    }
    public static boolean hasOppositeButtons(Context context, boolean right) {
        Cv10PhonePadLayout layout = read(context, right);
        int enabled = layout.values[ENABLED];
        for (int i = 0; i < 2; i++) {
            int control = layout.keyControl(i);
            if (control >= 0) enabled |= 1 << control;
        }
        return (enabled & (right ? LEFT_BUTTONS : RIGHT_BUTTONS)) != 0;
    }

    int[] toWire() { return values.clone(); }
    int triggerHeight() { return values[0]; }
    int buttonHeight() { return values[1]; }
    int bottomControl(int slot) { return MENU + ((values[2] >> (2 * slot)) & 3); }

    void reset() {
        boolean right = right();
        Arrays.fill(values, 0);
        values[HAND] = right ? 1 : 0;
        values[ENABLED] = COMMON | (right ? RIGHT_BUTTONS | (1 << HOME) : LEFT_BUTTONS | (1 << MENU));
        values[UP] = TRIGGER;
        values[UP + 1] = TRIGGER;
        values[0] = DEFAULT_TRIGGER;
        values[1] = DEFAULT_BUTTONS;
        values[2] = DEFAULT_ORDER;
    }

    private static String key(boolean right) { return right ? "placements_right_v2" : "placements_left_v2"; }

    void save(Context context) {
        StringBuilder saved = new StringBuilder();
        for (int value : values) {
            if (saved.length() > 0) saved.append(',');
            saved.append(value);
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key(right()), saved.toString()).apply();
    }

    int[] placement(int control) {
        int start = LEGACY_LENGTH + 4 * control;
        return Arrays.copyOfRange(values, start, start + 4);
    }

    void restorePlacement(int control, int[] placement) {
        System.arraycopy(placement, 0, values, LEGACY_LENGTH + 4 * control, 4);
    }

    void place(int control, Rect area, Rect bounds) {
        int start = LEGACY_LENGTH + 4 * control;
        values[start] = scale(bounds.left - area.left, area.width(), SCALE);
        values[start + 1] = scale(bounds.top - area.top, area.height(), SCALE);
        values[start + 2] = scale(bounds.right - area.left, area.width(), SCALE);
        values[start + 3] = scale(bounds.bottom - area.top, area.height(), SCALE);
    }

    void applyPlacement(int control, Rect area, int minimum, Rect bounds) {
        int start = LEGACY_LENGTH + 4 * control;
        int left = values[start], top = values[start + 1], right = values[start + 2], bottom = values[start + 3];
        if (left < 0 || top < 0 || right > SCALE || bottom > SCALE || left >= right || top >= bottom) return;
        int width = clamp(scale(right - left, SCALE, area.width()), minimum, area.width());
        int height = clamp(scale(bottom - top, SCALE, area.height()), minimum, area.height());
        int x = Math.min(scale(left, SCALE, area.width()), area.width() - width) + area.left;
        int y = Math.min(scale(top, SCALE, area.height()), area.height() - height) + area.top;
        bounds.set(x, y, x + width, y + height);
    }

    static int clamp(int value, int minimum, int maximum) {
        return Math.min(maximum, Math.max(minimum, value));
    }

    private static int scale(int value, int from, int to) {
        return Math.round((float) value * to / from);
    }
}
