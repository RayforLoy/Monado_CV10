// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import org.freedesktop.monado.auxiliary.Cv10ControllerActions;

final class Cv10Cf20Mapping {
    private static final int TRIGGER_KEY = 1, VOLUME_DOWN_KEY = 5;
    private static final int[] KEYS = {Cv10ControllerReport.CONFIRM, Cv10ControllerReport.TRIGGER,
            Cv10ControllerReport.BACK, Cv10ControllerReport.VOLUME_UP, Cv10ControllerReport.HOME,
            Cv10ControllerReport.VOLUME_DOWN};
    private static final int[] KEY_NAMES = {R.string.cv10_map_touch, R.string.cv10_map_trigger,
            R.string.cv10_map_back, R.string.cv10_map_volume_up, R.string.cv10_map_home, R.string.cv10_map_volume_down};
    private static final int[] ACTIONS = {0, Cv10ControllerActions.STICK, Cv10ControllerActions.TRIGGER,
            Cv10ControllerActions.A, Cv10ControllerActions.B, Cv10ControllerActions.X, Cv10ControllerActions.Y,
            Cv10ControllerActions.GRIP, Cv10ControllerActions.GRIP_TOGGLE, Cv10ControllerActions.HOME,
            Cv10ControllerActions.MENU};
    private static final int[] ACTION_NAMES = {R.string.cv10_map_disabled, R.string.cv10_map_stick_click,
            R.string.cv10_map_trigger, R.string.cv10_map_a, R.string.cv10_map_b, R.string.cv10_map_x,
            R.string.cv10_map_y, R.string.cv10_map_grip, R.string.cv10_map_grip_toggle,
            R.string.cv10_map_home, R.string.cv10_map_menu};
    private static final int[] DEFAULTS = {1, 2, 4, 3, 8, 9};
    private static final int[] CURVES = {R.string.cv10_map_linear, R.string.cv10_map_soft, R.string.cv10_map_fast};
    private static final long SCREENSHOT_TAP_MAX_MS = 500;
    private final SharedPreferences prefs;
    private long gripDown;
    private boolean gripLatched;
    private volatile int held;
    private volatile boolean homeDown;
    private volatile long homePulseUntil;
    private volatile int screenshotConsumedKeys;
    private boolean triggerWasDown, screenshotVolumeConsumed;
    private long screenshotTriggerDown;

    Cv10Cf20Mapping(Context context) { prefs = preferences(context); }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("cv10_cf20_mapping", Context.MODE_PRIVATE);
    }

    private static int choice(SharedPreferences prefs, int key) {
        int value = prefs.getInt("key_" + key, DEFAULTS[key]);
        return value >= 0 && value < ACTIONS.length ? value : DEFAULTS[key];
    }

    boolean update(Cv10ControllerReport report, Runnable cancelMappedHome) {
        long now = SystemClock.uptimeMillis();
        boolean volumeDown = report.isPressed(Cv10ControllerReport.VOLUME_DOWN);
        boolean triggerDown = report.isPressed(Cv10ControllerReport.TRIGGER);
        if (triggerDown && !triggerWasDown && volumeDown) {
            screenshotTriggerDown = now;
            screenshotVolumeConsumed = true;
            int volumeAction = ACTIONS[choice(prefs, VOLUME_DOWN_KEY)];
            if (volumeAction == Cv10ControllerActions.GRIP_TOGGLE) gripDown = 0;
            if (volumeAction == Cv10ControllerActions.HOME) cancelMappedHome.run();
        }
        triggerWasDown = triggerDown;
        if (!volumeDown) screenshotVolumeConsumed = false;
        boolean capture = false;
        if (!triggerDown && screenshotTriggerDown != 0) {
            capture = screenshotVolumeConsumed && now - screenshotTriggerDown <= SCREENSHOT_TAP_MAX_MS;
            screenshotTriggerDown = 0;
        }
        screenshotConsumedKeys = (screenshotTriggerDown != 0 ? Cv10ControllerReport.TRIGGER : 0)
                | (screenshotVolumeConsumed ? Cv10ControllerReport.VOLUME_DOWN : 0);
        int pressed = 0;
        for (int i = 0; i < KEYS.length; ++i) {
            int key = KEYS[i];
            if ((screenshotConsumedKeys & key) == 0 && report.isPressed(key)) {
                pressed |= ACTIONS[choice(prefs, i)];
            }
        }
        boolean toggleDown = (pressed & Cv10ControllerActions.GRIP_TOGGLE) != 0;
        if (toggleDown && gripDown == 0) {
            gripDown = now;
        } else if (!toggleDown && gripDown != 0) {
            if (now - gripDown < Cv10ControllerLauncherInput.HOME_HOLD_MILLIS) gripLatched = !gripLatched;
            gripDown = 0;
        }
        homeDown = (pressed & Cv10ControllerActions.HOME) != 0;
        held = pressed & ~(Cv10ControllerActions.GRIP_TOGGLE | Cv10ControllerActions.HOME);
        if (gripLatched || toggleDown) held |= Cv10ControllerActions.GRIP;
        return capture;
    }

    boolean homeDown() { return homeDown; }
    int screenshotConsumedKeys() { return screenshotConsumedKeys; }

    void homePulse() { homePulseUntil = System.nanoTime() + 80_000_000L; }

    int buttons(boolean suppressTrigger) {
        int current = held;
        if (suppressTrigger && ACTIONS[choice(prefs, TRIGGER_KEY)] == Cv10ControllerActions.TRIGGER)
            current &= ~Cv10ControllerActions.TRIGGER;
        return System.nanoTime() < homePulseUntil ? current | Cv10ControllerActions.HOME : current;
    }

    int curve() { return Math.max(0, Math.min(CURVES.length - 1, prefs.getInt("curve", 0))); }

    void reset() {
        held = 0;
        homeDown = false;
        homePulseUntil = 0;
        gripDown = 0;
        gripLatched = false;
        triggerWasDown = false;
        screenshotVolumeConsumed = false;
        screenshotTriggerDown = 0;
        screenshotConsumedKeys = 0;
    }

    static void edit(Activity activity) {
        SharedPreferences prefs = preferences(activity);
        android.widget.LinearLayout panel = new android.widget.LinearLayout(activity);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(panel);
        android.widget.Button[] rows = new android.widget.Button[KEYS.length + 1];
        String[] descriptions = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) descriptions[i] = keyLabel(activity,prefs,i);
        for (int i = 0; i < rows.length; ++i) rows[i] = new android.widget.Button(activity);
        Cv10Cf20Diagram diagram = new Cv10Cf20Diagram(activity, descriptions, index -> rows[index].performClick());
        panel.addView(diagram);
        Runnable refresh = () -> {
            for (int i = 0; i < KEYS.length; i++) {
                String label = keyLabel(activity,prefs,i);
                rows[i].setText(label);
                diagram.describe(i,label);
            }
            int curve = new Cv10Cf20Mapping(activity).curve();
            rows[KEYS.length].setText(activity.getString(R.string.cv10_map_curve) + " · " + activity.getString(CURVES[curve]));
        };
        for (int i = 0; i < rows.length; i++) {
            final int key = i;
            final boolean curve = i == KEYS.length;
            rows[i].setAllCaps(false);
            rows[i].setOnClickListener(v -> {
                int[] ids = curve ? CURVES : ACTION_NAMES;
                String[] options = new String[ids.length];
                for (int j = 0; j < ids.length; j++) options[j] = activity.getString(ids[j]);
                new AlertDialog.Builder(activity)
                        .setTitle(curve ? R.string.cv10_map_curve : KEY_NAMES[key])
                        .setSingleChoiceItems(options, curve ? new Cv10Cf20Mapping(activity).curve() : choice(prefs,key),
                                (selection, index) -> {
                                    prefs.edit().putInt(curve ? "curve" : "key_" + key, index).apply();
                                    selection.dismiss();
                                    refresh.run();
                                }).setNegativeButton(android.R.string.cancel,null).show();
            });
            panel.addView(rows[i]);
        }
        refresh.run();
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(R.string.cv10_map_title).setView(scroll)
                .setNeutralButton(R.string.cv10_map_reset,null).setPositiveButton(android.R.string.ok,null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                new AlertDialog.Builder(activity).setMessage(R.string.cv10_map_reset)
                        .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok,(d,id) -> {
                            prefs.edit().clear().apply();
                            refresh.run();
                        }).show());
    }

    private static String keyLabel(Activity activity, SharedPreferences prefs, int key) {
        return activity.getString(KEY_NAMES[key]) + " → " + activity.getString(ACTION_NAMES[choice(prefs,key)]);
    }
}
