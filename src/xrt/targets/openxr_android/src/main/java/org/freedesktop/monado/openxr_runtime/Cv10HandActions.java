// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.util.Log;
import android.view.KeyEvent;

/**
 * System actions for the bare-hand CF20 gesture shortcuts.
 *
 * <p>The virtual CF20 exposes the physical Huawei inputs (volume up/down, home, back), but no
 * OpenXR runtime component reacts to volume or home clicks. These helpers give the gesture
 * shortcuts a visible effect on the phone itself, and expose the configurable gesture-to-action
 * map ({@link Cv10HandGestureConfig}) to cv10_hand.c.
 */
public final class Cv10HandActions {
    private static final String TAG = "CV10HandActions";

    private Cv10HandActions() {}

    private static Context applicationContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object application = activityThread.getMethod("currentApplication").invoke(null);
            if (application instanceof Context) return (Context) application;
        } catch (Throwable error) {
            Log.w(TAG, "application context unavailable", error);
        }
        return null;
    }

    /** Raises (direction > 0) or lowers the media volume by one step. */
    public static void adjustVolume(int direction) {
        Context context = applicationContext();
        if (context == null) return;
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return;
        try {
            int step = direction > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, step, AudioManager.FLAG_SHOW_UI);
        } catch (Throwable error) {
            Log.w(TAG, "volume adjust failed", error);
        }
    }

    /** Sends a media play/pause key event to the active media session. */
    public static void mediaPlayPause() {
        Context context = applicationContext();
        if (context == null) return;
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return;
        try {
            audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        } catch (Throwable error) {
            Log.w(TAG, "media key failed", error);
        }
    }

    /**
     * Effective gesture-to-action map polled by cv10_hand.c every 500 ms: seven comma-separated
     * action codes for gesture ids 1..7 (0 = gesture disabled). Empty when unavailable.
     */
    public static String gestureConfig() {
        Context context = applicationContext();
        if (context == null) return "";
        try {
            return Cv10HandGestureConfig.encode(context);
        } catch (Throwable error) {
            Log.w(TAG, "gesture config unavailable", error);
            return "";
        }
    }

    /** Leaves the current VR app and opens the Android home screen. */
    public static boolean goHome() {
        Context context = applicationContext();
        if (context == null) return false;
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_HOME);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "home intent failed", error);
            return false;
        }
    }
}
