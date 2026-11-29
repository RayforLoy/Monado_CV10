// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Objects;
import java.util.function.IntConsumer;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;
import rikka.shizuku.Shizuku;

/** One serialized coordinator per runtime process; never instantiated in OpenXR client apps. */
public final class Cv10RefreshLease implements DisplayManager.DisplayListener {
    public static final int ACCESS_VOLUME_KEYS = ICv10Refresh.ACCESS_VOLUME_KEYS;
    public static final int ACCESS_OVERLAY = ICv10Refresh.ACCESS_OVERLAY;
    public static final String PREFS = "cv10_refresh";
    public static final String ENABLED = "shizuku_enabled";
    public static final String PENDING = "restore_pending";
    public static final String MANUAL = "manual_mode";
    public static final String REQUESTED = "requested", APPLYING = "applying", HELD = "held", RESTORING = "restoring";
    private static final String MANUAL_ORIGINAL = "manual_original";
    private static final String ORIGINAL = "original_value";
    private static final String RATE = "min_refresh_rate";
    public static final String RATE_CHOICE = "rate_choice", VERIFIED = "verified_mode", TRIAL = "trial_phase";
    private long trialEnd;
    private String trialConfiguration;
    private String target() { return prefs.getString(RATE_CHOICE, "120.0"); }
    public static boolean knownPhone() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER) && "SM-F9660".equals(Build.MODEL);
    }
    private static final String TAG = "Cv10RefreshLease";
    private static Cv10RefreshLease instance;
    private final Context context;
    private final DisplayManager displays;
    private final SharedPreferences prefs;
    private final Handler work;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Binder lifetime = new Binder();
    private final Shizuku.UserServiceArgs args;
    private ServiceConnection binding;
    private ICv10Refresh remote;
    private boolean bound, connected, suppressed, owned, warnedPermission;
    private IBinder server;
    private long nextAttach;
    private int failures;
    private String lastStatus = "";
    private final Runnable retry = this::refresh;
    private final Runnable timeout = () -> { if (binding != null && remote == null) failed("UserService callback timeout"); };
    private IntConsumer accessResult;
    private final Runnable accessTimeout = () -> {
        completeSystemAccess(0);
        refresh();
    };

    private void status(String message) {
        if (!message.equals(lastStatus)) Log.i(TAG, message);
        lastStatus = message;
    }


    public static boolean supportedPhone(Context context) {
        String runtimePackage = context.getPackageName();
        return ("org.cv10.monado.out_of_process".equals(runtimePackage)
                || "org.cv10.monado.out_of_process.launcher_preview".equals(runtimePackage))
                && context.getSystemService(UserManager.class).isSystemUser();
    }

    public static String configuration(Context context, String hz) {
        Display phone = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (phone == null) return "";
        Display.Mode mode = phone.getMode();
        return Build.FINGERPRINT + "/" + mode.getPhysicalWidth() + "x" + mode.getPhysicalHeight() + "@" + hz;
    }

    public static void recoverFromHome(Context context) {
        if (supportedPhone(context)) get(context).schedule();
    }

    public void trial(String rate) {
        work.post(() -> {
            if (!offered(rate) || pending() || prefs.contains(MANUAL) || trialEnd != 0) return;
            trialEnd = SystemClock.elapsedRealtime() + 8000;
            trialConfiguration = configuration(context, rate);
            prefs.edit().putBoolean(ENABLED, false).putString(RATE_CHOICE, rate)
                    .remove(VERIFIED).putString(TRIAL, "testing").commit();
            refresh();
        });
    }

    private boolean verifiedTarget() {
        return offered(target()) && (knownPhone() && "120.0".equals(target())
                || configuration(context, target()).equals(prefs.getString(VERIFIED, "")));
    }

    private boolean offered(String target) {
        Display phone = displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (phone == null) return false;
        Display.Mode current = phone.getMode();
        for (Display.Mode m : phone.getSupportedModes()) {
            if (m.getPhysicalWidth() == current.getPhysicalWidth() && m.getPhysicalHeight() == current.getPhysicalHeight()
                    && m.getRefreshRate() > 60.5f && Math.abs(m.getRefreshRate() - Float.parseFloat(target)) < 0.6f) return true;
        }
        return false;
    }

    private void refreshTrial() throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (trialEnd > now && !pending()) {
            if (remote == null) { attach(); work.postDelayed(retry, Math.max(1, trialEnd - now)); return; }
            String before = read();
            if (!prefs.edit().putString(ORIGINAL, before).putBoolean(PENDING,true).commit()) return;
            if (!target().equals(before)) owned = remote.acquireRate(before, lifetime, target());
        }
        if (trialEnd > now) { work.postDelayed(retry,trialEnd - now); return; }
        Display phone = displays.getDisplay(Display.DEFAULT_DISPLAY);
        boolean passed = trialEnd != 0 && pending() && phone != null && target().equals(read())
                && Math.abs(phone.getMode().getRefreshRate() - Float.parseFloat(target())) < 1f
                && configuration(context,target()).equals(trialConfiguration);
        String before = prefs.getString(ORIGINAL,null);
        if (pending() && !Objects.equals(before,read()) && target().equals(read())) {
            if (remote == null) { attach(); return; }
            if (!restore()) { failed("Trial restore pending"); return; }
        } else if (pending()) clearJournal();
        passed &= Objects.equals(before,read());
        prefs.edit().putString(TRIAL,passed ? "passed" : "failed")
                .putString(VERIFIED,passed ? trialConfiguration : "").commit();
        trialEnd = 0;
        detach(true);
    }

    public static synchronized Cv10RefreshLease get(Context context) {
        if (instance == null) instance = new Cv10RefreshLease(context);
        return instance;
    }

    /** Retain the entry point used by compiled MonadoService clients. */
    public static Cv10RefreshLease get(Service service) {
        return get((Context) service);
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener options =
            (p, key) -> { if (ENABLED.equals(key)) schedule(); };

    private Cv10RefreshLease(Context caller) {
        context = caller.getApplicationContext();
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        displays = context.getSystemService(DisplayManager.class);
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        work = new Handler(thread.getLooper());
        args = new Shizuku.UserServiceArgs(new ComponentName(context, Cv10RefreshUserService.class))
                .daemon(false).processNameSuffix("cv10_refresh").tag("cv10_refresh").version(5);
        if (!supportedPhone(context)) return;
        prefs.registerOnSharedPreferenceChangeListener(options);
        displays.registerDisplayListener(this, work);
        context.getContentResolver().registerContentObserver(Settings.System.getUriFor(RATE), false,
                new ContentObserver(work) {
                    @Override public void onChange(boolean self) { observe(); }
                });
        Shizuku.addBinderReceivedListenerSticky(() -> work.post(this::serverChanged));
        Shizuku.addBinderDeadListener(() -> work.post(this::serverChanged));
        Shizuku.addRequestPermissionResultListener((code, result) -> schedule());
    }

    private void serverChanged() {
        IBinder now = Shizuku.getBinder();
        if (now != null && !now.pingBinder()) now = null;
        if (!Objects.equals(now, server)) {
            if (owned && remote != null && remote.asBinder().pingBinder()) restore();
            detach(false);
            server = now;
            failures = 0;
            nextAttach = 0;
            status(now == null ? "Shizuku server disconnected" : "New Shizuku server binder received");
        }
        refresh();
    }

    public static void recoverFromLauncher(Service service) { get(service).schedule(); }

    public boolean canEnablePersistent() {
        return supportedPhone(context) && verifiedTarget() && !"testing".equals(prefs.getString(TRIAL, ""));
    }

    public void enableSystemAccess(IntConsumer callback) {
        work.post(() -> {
            if (!supportedPhone(context) || accessResult != null) {
                main.post(() -> callback.accept(0));
                return;
            }
            accessResult = callback;
            nextAttach = 0;
            work.postDelayed(accessTimeout, 8000);
            refresh();
        });
    }

    private void completeSystemAccess(int enabled) {
        IntConsumer callback = accessResult;
        accessResult = null;
        work.removeCallbacks(accessTimeout);
        if (callback != null) main.post(() -> callback.accept(enabled));
    }

    /** The worker serializes menu actions with system-setting notifications and service callbacks. */
    public void setManual(boolean enable) {
        work.post(() -> {
            String phase = prefs.getString(MANUAL, "");
            if (enable && phase.isEmpty()) {
                if (!verifiedTarget() || "testing".equals(prefs.getString(TRIAL,""))) return;
                prefs.edit().putBoolean(ENABLED, false).putString(MANUAL, REQUESTED).commit();
            } else if (!enable && !phase.isEmpty()) {
                if (REQUESTED.equals(phase)) clearManual();
                else prefs.edit().putString(MANUAL, RESTORING).commit();
            }
            refresh();
        });
    }

    private void clearManual() {
        prefs.edit().remove(MANUAL).remove(MANUAL_ORIGINAL).commit();
    }

    private void refreshManual(String phase) throws Exception {
        String actual = read();
        // Finish any existing session lease before taking a separate snapshot for the manual hold.
        if (pending()) {
            if (target().equals(actual)) {
                if (remote == null) { attach(); return; }
                if (!restore()) { failed("Session restore pending before manual mode"); return; }
            } else clearJournal();
            actual = read();
        }
        if (!RESTORING.equals(phase) && !verifiedTarget()) {
            if (REQUESTED.equals(phase)) { clearManual(); detach(true); return; }
            if (!prefs.edit().putString(MANUAL, RESTORING).commit()) { failed("Restore request pending"); return; }
            phase = RESTORING;
        }
        if (REQUESTED.equals(phase)) {
            if (remote == null) { attach(); return; }
            if (!prefs.edit().putString(MANUAL_ORIGINAL, actual).putString(MANUAL, APPLYING).commit()) {
                failed("Could not save the original manual refresh floor"); return;
            }
            phase = APPLYING;
        }
        String before = prefs.getString(MANUAL_ORIGINAL, null);
        if (APPLYING.equals(phase)) {
            if (!target().equals(actual)) {
                if (!Objects.equals(actual, before)) { clearManual(); detach(true); return; }
                if (remote == null) { attach(); return; }
                if (!remote.persistRate(before,target()) || !target().equals(read())) {
                    failed("Manual refresh write deferred"); return;
                }
            }
            if (!prefs.edit().putString(MANUAL, HELD).commit()) { failed("Manual refresh journal unavailable"); return; }
            status("Manual refresh floor active");
        } else if (RESTORING.equals(phase)) {
            if (target().equals(actual) && !Objects.equals(actual, before)) {
                if (remote == null) { attach(); return; }
                if (!remote.restoreRate(before,target())) { failed("Manual refresh restore deferred"); return; }
            }
            clearManual();
            status("Manual refresh ended; previous floor restored or external change retained");
        } else if (HELD.equals(phase) && !target().equals(actual)) {
            clearManual();
            status("External refresh change retained");
        }
        detach(true);
    }

    private void schedule() { work.post(this::refresh); }

    public void onBound() { work.post(() -> { bound = true; Log.i(TAG, "Android XR service bound"); }); }

    /** Native server successfully accepted the client's IPC fd. */
    public void onAccepted() { work.post(() -> {
        if (bound) { connected = true; status("OpenXR IPC accepted"); refresh(); }
        else Log.w(TAG, "Ignoring late IPC acceptance after Android XR service unbound");
    }); }

    public void onUnbound() { work.post(() -> {
        Log.i(TAG, "Android XR service unbound");
        bound = connected = false;
        suppressed = false;
        warnedPermission = false;
        refresh();
    }); }

    public void close() { onUnbound(); }

    private boolean eligibleDisplays() {
        return verifiedTarget() && MonadoView.findCv10(context) != null;
    }

    private boolean pending() { return prefs.getBoolean(PENDING, false); }
    private String read() { return Settings.System.getString(context.getContentResolver(), RATE); }
    private void clearJournal() {
        owned = false;
        if (!prefs.edit().remove(PENDING).remove(ORIGINAL).commit())
            Log.w(TAG, "Refresh journal clear failed");
    }

    private void observe() {
        try {
            if (prefs.contains(MANUAL)) { refresh(); return; }
            if (owned && !target().equals(read())) {
                suppressed = true;
                try { if (remote != null) remote.relinquish(); }
                finally { clearJournal(); }
                status("Manual refresh change retained until XR/display disconnect");
                refresh();
            }
        } catch (Exception e) { Log.w(TAG, "Could not inspect refresh change", e); }
    }

    private void retryAfter(long delay) {
        work.removeCallbacks(retry);
        work.postDelayed(retry, delay);
    }

    private void failed(String why) {
        Log.w(TAG, why);
        detach(true);
        failures = Math.min(failures + 1, 5);
        long delay = Math.min(12000, 500L << failures);
        nextAttach = SystemClock.uptimeMillis() + delay;
        retryAfter(delay);
    }

    private void attach() {
        if (binding != null) return;
        long remaining = nextAttach - SystemClock.uptimeMillis();
        if (remaining > 0) { retryAfter(remaining); return; }
        if (!Shizuku.pingBinder()) {
            status("Waiting for Shizuku server"); retryAfter(3000); return;
        }
        if (Shizuku.getVersion() < 13 || Shizuku.getUid() != 2000) {
            status("Waiting for Shizuku 13+ running as wireless-debugging shell"); retryAfter(5000); return;
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status("Waiting for Shizuku user authorization");
            if (connected && prefs.getBoolean(ENABLED, false) && !warnedPermission) {
                warnedPermission = true;
                main.post(() -> Toast.makeText(context, "保持高刷新率需要授权：打开 Shizuku → 已授权应用 → Monado CV10。", Toast.LENGTH_LONG).show());
            }
            retryAfter(5000); return;
        }
        final IBinder expectedServer = Shizuku.getBinder();
        ServiceConnection c = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                work.post(() -> {
                    if (binding != this || !Objects.equals(expectedServer, Shizuku.getBinder())) return;
                    if (binder == null || !binder.pingBinder()) { failed("Dead UserService on connect"); return; }
                    work.removeCallbacks(timeout);
                    remote = ICv10Refresh.Stub.asInterface(binder);
                    status("Shizuku UserService connected");
                    refresh();
                });
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                work.post(() -> { if (binding == this) failed("Shizuku UserService disconnected"); });
            }
        };
        binding = c;
        status("Binding Shizuku UserService, attempt " + (failures + 1));
        work.removeCallbacks(timeout);
        work.postDelayed(timeout, 6500);
        // SDK 13.1.5 delivers and mutates its unsynchronized connection set on the main looper.
        main.post(() -> {
            try {
                if (Objects.equals(expectedServer, Shizuku.getBinder())) {
                    // A daemon death can prevent an earlier unbind(false) from clearing the SDK cache.
                    try { Shizuku.unbindUserService(args, null, false); }
                    catch (RuntimeException e) { Log.d(TAG, "Previous UserService callback unavailable", e); }
                    Shizuku.bindUserService(args, c);
                }
            } catch (RuntimeException e) {
                work.post(() -> { if (binding == c) failed("Shizuku bind failed: " + e); });
            }
        });
    }

    private void detach(boolean remove) {
        work.removeCallbacks(timeout);
        ServiceConnection old = binding;
        IBinder oldServer = server;
        remote = null;
        binding = null;
        owned = false;
        if (old == null) return;
        main.post(() -> {
            if (!Shizuku.pingBinder()) return;
            try {
                // false unregisters the SDK callback object; true alone only removes the server record.
                Shizuku.unbindUserService(args, old, false);
                if (remove && Objects.equals(oldServer, Shizuku.getBinder()))
                    Shizuku.unbindUserService(args, old, true);
            } catch (RuntimeException e) { Log.w(TAG, "UserService cleanup deferred", e); }
        });
    }

    private void refresh() {
        if (!supportedPhone(context)) return;
        work.removeCallbacks(retry);
        try {
            IBinder now = Shizuku.getBinder();
            if (now != null && !now.pingBinder()) now = null;
            if (!Objects.equals(now, server)) { serverChanged(); return; }
            if (accessResult != null) {
                if (remote == null) { attach(); return; }
                try {
                    completeSystemAccess(remote.enableSystemAccess());
                } catch (Exception e) {
                    Log.w(TAG, "System access request failed", e);
                    completeSystemAccess(0);
                }
            }
            if ("testing".equals(prefs.getString(TRIAL,""))) { refreshTrial(); return; }
            String manual = prefs.getString(MANUAL, "");
            if (!manual.isEmpty()) { refreshManual(manual); return; }
            boolean optedIn = prefs.getBoolean(ENABLED, false);
            boolean displaysReady = connected && optedIn && eligibleDisplays();
            if (!displaysReady) suppressed = false;
            if (owned && remote != null && !remote.asBinder().pingBinder()) {
                failed("UserService binder lost"); return;
            }
            if (owned && displaysReady) { observe(); return; }

            // The shell service may already have restored the floor on death. No privileged RPC
            // is needed to reconcile this case, including a previously absent (null) original.
            if (pending() && !owned) {
                String actual = read(), original = prefs.getString(ORIGINAL, null);
                if (!target().equals(actual)) {
                    if (displaysReady && !Objects.equals(actual, original)) suppressed = true;
                    clearJournal();
                    status(Objects.equals(actual, original) ? "Journal reconciled: original already restored"
                            : "Journal reconciled: external setting retained");
                }
            }
            if (!pending() && (!displaysReady || suppressed)) {
                detach(true);
                if (connected && optedIn && !displaysReady) {
                    status("Waiting for eligible CV10 displays"); retryAfter(2000);
                }
                return;
            }
            if (remote == null) { attach(); return; }
            if (pending() && !restore()) { failed("Refresh restore pending"); return; }
            if (!displaysReady || suppressed) { detach(true); return; }
            String before = read();
            if (target().equals(before)) { suppressed = true; detach(true); return; }
            if (!prefs.edit().putBoolean(PENDING, true).putString(ORIGINAL, before).commit()) {
                failed("Could not commit refresh journal"); return;
            }
            owned = remote.acquireRate(before, lifetime,target());
            if (owned) {
                failures = 0;
                nextAttach = 0;
                status("Shizuku acquired requested refresh floor");
            } else {
                if (!Objects.equals(before, read())) suppressed = true;
                failed("UserService did not acquire refresh floor");
            }
        } catch (Exception e) { failed("Refresh RPC unavailable; XR continues: " + e); }
    }

    private boolean restore() {
        if (!pending()) return true;
        try {
            if (remote == null || !remote.restoreRate(prefs.getString(ORIGINAL, null),target())) return false;
            clearJournal();
            Log.i(TAG, "Shizuku restored prior floor or retained external change");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Restore deferred; journal retained", e);
            return false;
        }
    }

    @Override public void onDisplayAdded(int id) { refresh(); }
    @Override public void onDisplayRemoved(int id) { refresh(); }
    @Override public void onDisplayChanged(int id) { refresh(); }
}
