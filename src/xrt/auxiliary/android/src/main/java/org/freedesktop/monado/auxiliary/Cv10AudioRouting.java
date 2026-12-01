// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Toast;
import java.util.Locale;
import rikka.shizuku.Shizuku;

/** Snapshots and changes Android's media route at XR session boundaries. */
public final class Cv10AudioRouting {
    private static final String TAG = "Cv10AudioRoute";
    private static final String PREFS = "cv10_audio_route";
    private static final String HEADSET = "headset";
    private static final String JOURNAL = "restore_route";
    private static Cv10AudioRouting instance;
    private final Context app;
    private final AudioManager audio;
    private final SharedPreferences options;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler work;
    private final Shizuku.UserServiceArgs args;
    private ServiceConnection binding;
    private boolean startRequested;
    private volatile boolean active;
    private final Runnable end = this::finishSession;
    private final Runnable timeout = this::failed;

    public static synchronized Cv10AudioRouting get(Context context) {
        if (instance == null) instance = new Cv10AudioRouting(context);
        return instance;
    }

    private Cv10AudioRouting(Context context) {
        app = context.getApplicationContext();
        audio = app.getSystemService(AudioManager.class);
        options = prefs(app);
        args = new Shizuku.UserServiceArgs(new ComponentName(app, Cv10AudioRouteService.class))
                .processNameSuffix("cv10_audio_route").daemon(false).version(2);
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        work = new Handler(thread.getLooper());
        Shizuku.addBinderReceivedListener(this::recoverAfterExit);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean prefersHeadset(Context context) { return prefs(context).getBoolean(HEADSET, false); }

    public static void setHeadset(Context context, boolean headset) {
        prefs(context).edit().putBoolean(HEADSET, headset).apply();
    }

    public boolean restorePending() { return !active && options.contains(JOURNAL); }

    public static boolean authorized() {
        return Cv10RefreshLease.shizukuAuthorized();
    }

    public void setSession(int uid) {
        work.post(() -> {
            work.removeCallbacks(end);
            if (uid < 0) {
                if (active) work.postDelayed(end, 500);
                return;
            }
            if (active) return;
            active = true;
            startRequested = true;
            reconcile();
        });
    }

    private void finishSession() {
        active = startRequested = false;
        if (options.contains(JOURNAL) && !authorized()) {
            show(R.string.cv10_audio_restore_needed);
        }
        reconcile();
    }

    /** A restored Shizuku connection only services a pending XR exit. */
    public void recoverAfterExit() {
        work.post(() -> {
            if (!active && options.contains(JOURNAL)) reconcile();
        });
    }

    static boolean isGlassOutput(AudioDeviceInfo device) {
        if (device.getType() != AudioDeviceInfo.TYPE_USB_HEADSET &&
                device.getType() != AudioDeviceInfo.TYPE_USB_DEVICE &&
                device.getType() != AudioDeviceInfo.TYPE_USB_ACCESSORY) return false;
        String name = String.valueOf(device.getProductName()).toLowerCase(Locale.ROOT);
        return name.contains("huawei glass") || name.contains("huawei vr glass") || name.contains("cv10");
    }

    private int glassOutputId() {
        if (audio != null) {
            for (AudioDeviceInfo output : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (isGlassOutput(output)) return output.getId();
            }
        }
        return -1;
    }

    private void reconcile() {
        if (binding != null) return;
        boolean restore = !active && options.contains(JOURNAL);
        if (!restore && !startRequested) return;
        if (!authorized()) {
            if (startRequested && options.contains(HEADSET) && glassOutputId() >= 0)
                show(R.string.cv10_audio_route_unavailable);
            startRequested = false;
            return;
        }
        if (startRequested && glassOutputId() < 0 && !options.contains(JOURNAL)) {
            startRequested = false;
            return;
        }
        bind();
    }

    private void apply(ICv10AudioRoute service) throws RemoteException {
        String journal = options.getString(JOURNAL, null);
        if (journal != null) {
            if (!service.restore(journal) || !options.edit().remove(JOURNAL).commit()) {
                show(R.string.cv10_audio_restore_needed);
                return;
            }
            Log.i(TAG, "Restored pre-XR media output preferences");
        }
        if (!active || !startRequested) return;
        int headsetId = glassOutputId();
        if (headsetId < 0) return;
        boolean headset = prefersHeadset(app);
        String plan = service.plan(headsetId, headset);
        if (plan == null) {
            show(R.string.cv10_audio_route_unavailable);
            return;
        }
        if (plan.isEmpty()) return;
        if (!options.edit().putString(JOURNAL, plan).commit()) {
            show(R.string.cv10_audio_route_unavailable);
            return;
        }
        if (service.apply(plan)) {
            Log.i(TAG, "XR media output set to " + (headset ? "VR Glass" : "Android's other media devices"));
            return;
        }
        if (service.restore(plan)) options.edit().remove(JOURNAL).commit();
        show(R.string.cv10_audio_route_unavailable);
    }

    private void bind() {
        ServiceConnection next = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                work.post(() -> {
                    if (binding != this) return;
                    try {
                        apply(ICv10AudioRoute.Stub.asInterface(binder));
                    } catch (RemoteException | RuntimeException e) {
                        Log.w(TAG, "XR media output change interrupted", e);
                        failed();
                    } finally {
                        startRequested = false;
                        detach();
                    }
                });
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                work.post(() -> { if (binding == this) failed(); });
            }
        };
        binding = next;
        work.postDelayed(timeout, 6500);
        main.post(() -> {
            try {
                try { Shizuku.unbindUserService(args, null, false); }
                catch (RuntimeException e) { Log.d(TAG, "No previous audio callback to remove", e); }
                Shizuku.bindUserService(args, next);
            } catch (RuntimeException e) {
                Log.w(TAG, "Shizuku audio access unavailable", e);
                work.post(() -> { if (binding == next) failed(); });
            }
        });
    }

    private void failed() {
        boolean restore = options.contains(JOURNAL);
        if (restore || startRequested) show(restore ? R.string.cv10_audio_restore_needed : R.string.cv10_audio_route_unavailable);
        startRequested = false;
        detach();
    }

    private void detach() {
        work.removeCallbacks(timeout);
        ServiceConnection old = binding;
        binding = null;
        if (old == null) return;
        main.post(() -> {
            try {
                // The SDK unregisters the callback separately from removing the server process.
                Shizuku.unbindUserService(args, old, false);
                Shizuku.unbindUserService(args, old, true);
            } catch (RuntimeException e) {
                Log.d(TAG, "Shizuku audio helper already gone", e);
            }
        });
    }

    private void show(int text) {
        main.post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }
}
