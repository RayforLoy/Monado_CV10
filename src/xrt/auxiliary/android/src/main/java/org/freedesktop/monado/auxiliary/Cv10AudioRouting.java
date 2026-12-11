// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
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
    private static final int NO_DEVICE = -1;
    private static Cv10AudioRouting instance;
    private final Context app;
    private final AudioManager audio;
    private final SharedPreferences options;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler work;
    private final Shizuku.UserServiceArgs args;
    private ServiceConnection binding;
    private boolean routeToUsb;
    private int routedDeviceId = NO_DEVICE;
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
                .processNameSuffix("cv10_audio_route").daemon(false).version(3);
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        work = new Handler(thread.getLooper());
        if (audio != null) {
            audio.registerAudioDeviceCallback(new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) {
                    if (active) reconcile();
                }

                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) {
                    if (active) reconcile();
                }
            }, work);
        }
        Shizuku.addBinderReceivedListener(() -> work.post(this::reconcile));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean prefersHeadset(Context context) { return prefs(context).getBoolean(HEADSET, true); }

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
            routeToUsb = prefersHeadset(app);
            reconcile();
        });
    }

    private void finishSession() {
        active = false;
        reconcile();
    }

    /** The home activity can retry an interrupted restore after XR exits. */
    public void recoverAfterExit() {
        work.post(() -> {
            if (!active && options.contains(JOURNAL)) reconcile();
        });
    }

    static boolean isGlassOutput(AudioDeviceInfo device) {
        return device.isSink() && usbOutputPriority(device.getType(), device.getProductName()) > 0;
    }

    static int usbOutputPriority(int type, CharSequence productName) {
        String name = String.valueOf(productName).toLowerCase(Locale.ROOT);
        if (!name.contains("huawei glass") && !name.contains("huawei vr glass") && !name.contains("cv10")) return 0;
        return switch (type) {
            case AudioDeviceInfo.TYPE_USB_HEADSET -> 3;
            case AudioDeviceInfo.TYPE_USB_DEVICE -> 2;
            case AudioDeviceInfo.TYPE_USB_ACCESSORY -> 1;
            default -> 0;
        };
    }

    private int desiredOutputId() {
        if (!active || !routeToUsb || audio == null) return NO_DEVICE;
        int bestId = NO_DEVICE;
        int bestPriority = 0;
        for (AudioDeviceInfo output : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int priority = usbOutputPriority(output.getType(), output.getProductName());
            if (!output.isSink() || priority == 0) continue;
            if (priority > bestPriority || (priority == bestPriority && output.getId() == routedDeviceId)) {
                bestId = output.getId();
                bestPriority = priority;
            }
        }
        return bestId;
    }

    private boolean alreadyRouted(int desiredId) {
        return desiredId == routedDeviceId && (desiredId != NO_DEVICE || !options.contains(JOURNAL));
    }

    private void reconcile() {
        if (binding != null) return;
        int desiredId = desiredOutputId();
        if (alreadyRouted(desiredId)) return;
        if (!authorized()) {
            if (desiredId == NO_DEVICE && options.contains(JOURNAL)) show(R.string.cv10_audio_restore_needed);
            else if (desiredId != NO_DEVICE) show(R.string.cv10_audio_route_unavailable);
            return;
        }
        bind();
    }

    private void apply(ICv10AudioRoute service) throws RemoteException {
        int desiredId = desiredOutputId();
        if (alreadyRouted(desiredId)) return;
        String journal = options.getString(JOURNAL, null);
        if (journal != null) {
            if (!service.restore(journal) || !options.edit().remove(JOURNAL).commit()) {
                show(R.string.cv10_audio_restore_needed);
                return;
            }
            Log.i(TAG, "Restored pre-XR media output preferences");
        }
        routedDeviceId = NO_DEVICE;
        if (desiredId == NO_DEVICE) return;
        String plan = service.planUsbHeadset(desiredId);
        if (plan == null) {
            show(R.string.cv10_audio_route_unavailable);
            return;
        }
        if (plan.isEmpty()) {
            routedDeviceId = desiredId;
            return;
        }
        if (!options.edit().putString(JOURNAL, plan).commit()) {
            show(R.string.cv10_audio_route_unavailable);
            return;
        }
        if (service.apply(plan)) {
            routedDeviceId = desiredId;
            Log.i(TAG, "XR media output prefers CV10 USB device id=" + desiredId);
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
        if (options.contains(JOURNAL)) show(R.string.cv10_audio_restore_needed);
        else if (active && routeToUsb) show(R.string.cv10_audio_route_unavailable);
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
