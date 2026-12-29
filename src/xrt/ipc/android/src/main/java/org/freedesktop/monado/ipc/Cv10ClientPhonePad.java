// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Ties the phone controller to the owning XR activity's session and window focus. */
final class Cv10ClientPhonePad implements ViewTreeObserver.OnWindowFocusChangeListener {
    private static final String TAG = "Cv10PhonePad";
    private final Activity owner;
    private final Context resources;
    private final ICv10PhonePad remote;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable retry = this::update;
    private final Runnable refresh = this::refreshControls;
    private final boolean handlesRotation;
    private boolean session, closed, pending, live;
    private int generation, held, attempts;
    private int lastOrientationMode = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private Integer ownedOrientation;
    private int originalOrientation;
    private Cv10PhonePadView panel;
    private final Object moveLock = new Object();
    private float[] pendingMove;
    private volatile int currentPhoneHand = org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_RIGHT;

    Cv10ClientPhonePad(Activity owner, Context resources, ICv10PhonePad remote) {
        this.owner = owner; this.resources = resources; this.remote = remote;
        handlesRotation = handlesRotation(owner);
    }

    private static boolean handlesRotation(Activity owner) {
        try {
            ActivityInfo info = owner.getPackageManager().getActivityInfo(owner.getComponentName(), 0);
            int required = ActivityInfo.CONFIG_ORIENTATION | ActivityInfo.CONFIG_SCREEN_SIZE;
            return (info.configChanges & required) == required;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
    private View decor() { return owner.getWindow().getDecorView(); }
    void session(boolean active) {
        ui.post(() -> {
            if (closed || session == active) return;
            session = active;
            Log.i(TAG, "session active=" + active + " eligible=" + eligible());
            attempts = 0;
            if (active) decor().getViewTreeObserver().addOnWindowFocusChangeListener(this);
            else if (decor().getViewTreeObserver().isAlive()) decor().getViewTreeObserver().removeOnWindowFocusChangeListener(this);
            update();
        });
    }
    @Override public void onWindowFocusChanged(boolean focused) { if (!closed) update(); }
    private boolean eligible() {
        return session && !owner.isFinishing() && !owner.isDestroyed()
                && decor().isAttachedToWindow() && decor().hasWindowFocus()
                && decor().getWindowVisibility() == View.VISIBLE;
    }
    private interface Call { void run() throws RemoteException; }
    private void send(Call call) {
        worker.execute(() -> {
            try { call.run(); } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Phone input connection ended", e);
            }
        });
    }
    private void refreshControls() {
        int epoch = generation;
        boolean updateLayout = panel != null;
        send(() -> {
            int gameMode = remote.gamepadMode();
            boolean suspended = remote.isSuspended();
            int phoneHand = remote.currentPhoneHand();
            Cv10PhonePadLayout settings = updateLayout ? Cv10PhonePadLayout.fromWire(remote.getLayout()) : null;
            ui.post(() -> {
                if (closed || generation != epoch || !live) return;
                if (settings != null && panel != null) panel.setControlLayout(settings);
                if (phoneHand != org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_OFF) {
                    currentPhoneHand = phoneHand;
                    if (panel != null) panel.refreshPhoneHand(phoneHand);
                }
                applyOrientation(gameMode, suspended);
            });
        });
        ui.postDelayed(refresh, 500);
    }

    private void applyOrientation(int gameMode, boolean suspended) {
        if (suspended) {
            restoreOrientation();
            return;
        }
        Display display = decor().getDisplay();
        if (!handlesRotation || owner.isInMultiWindowMode() || display == null ||
                display.getDisplayId() != Display.DEFAULT_DISPLAY) return;
        int wanted = gameMode == 0 ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        if (wanted == lastOrientationMode) return;
        lastOrientationMode = wanted;
        int previous = owner.getRequestedOrientation();
        if (previous == wanted) return;
        if (ownedOrientation == null || previous != ownedOrientation) originalOrientation = previous;
        try {
            owner.setRequestedOrientation(wanted);
            ownedOrientation = wanted;
            Log.i(TAG, gameMode == 0 ? "Requested portrait phone controls" : "Requested landscape Xbox controls");
        } catch (RuntimeException e) {
            Log.w(TAG, "Phone display orientation unavailable", e);
        }
    }

    private void restoreOrientation() {
        lastOrientationMode = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        Integer last = ownedOrientation;
        ownedOrientation = null;
        if (last == null || owner.isDestroyed() || owner.isFinishing() ||
                owner.getRequestedOrientation() != last) return;
        try {
            owner.setRequestedOrientation(originalOrientation);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not restore the OpenXR activity orientation", e);
        }
    }

    private void remove() {
        ui.removeCallbacks(refresh);
        if (owner instanceof Cv10PhonePadSurface) {
            ((Cv10PhonePadSurface) owner).setPhonePadInput(null);
        }
        if (panel != null && panel.getParent() instanceof ViewGroup) ((ViewGroup) panel.getParent()).removeView(panel);
        panel = null;
        held = 0;
    }
    private void update() {
        ui.removeCallbacks(retry);
        if (closed) return;
        if (!eligible()) {
            ++generation;
            if (live || pending) send(remote::hide);
            pending = live = false;
            remove();
            if (!session) restoreOrientation();
            return;
        }
        if (pending || live) return;
        pending = true;
        final int epoch = ++generation;
        // The IMU uses the portrait frame regardless of the host activity's current orientation.
        final int rotation = decor().getDisplay().getRotation() == Surface.ROTATION_180
                ? Surface.ROTATION_180 : Surface.ROTATION_0;
        final boolean customSurface = owner instanceof Cv10PhonePadSurface;
        // Wolvic and other OpenXR hosts do not reliably deliver touch events to
        // views attached to their decor. Always let the runtime own the input
        // window on the default display so the pad receives touch and buttons.
        final boolean preferOverlay = decor().getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY;
        worker.execute(() -> {
            int result;
            int[] layout = null;
            boolean suspended = false, paired = false;
            int savedMode = 0;
            try {
                result = remote.activateForWindow(rotation, preferOverlay);
                if (result != ICv10PhonePad.INACTIVE && !customSurface) {
                    suspended = remote.isSuspended();
                    savedMode = remote.gamepadMode();
                    if (result == ICv10PhonePad.DECOR) {
                        layout = remote.getLayout();
                        paired = remote.pairedPc();
                    }
                }
            }
            catch (RemoteException | RuntimeException e) { result = ICv10PhonePad.INACTIVE; }
            final int mode = result;
            final boolean initiallySuspended = suspended, pcAvailable = paired;
            final int initialMode = savedMode;
            final Cv10PhonePadLayout settings = Cv10PhonePadLayout.fromWire(layout);
            ui.post(() -> {
                if (closed || generation != epoch) return;
                pending = false;
                Log.i(TAG, "activate result=" + mode + " eligible=" + eligible());
                if (!eligible()) { if (mode != ICv10PhonePad.INACTIVE) send(remote::hide); return; }
                if (mode == ICv10PhonePad.INACTIVE) {
                    ui.postDelayed(retry, ++attempts < 8 ? 200L : 1500L);
                    return;
                }
                if (mode == ICv10PhonePad.OVERLAY) {
                    live = true;
                    applyOrientation(initialMode, initiallySuspended);
                    ui.postDelayed(refresh, 500);
                    return;
                }
                if (customSurface) {
                    live = true;
                    ((Cv10PhonePadSurface) owner).setPhonePadInput(new Cv10PhonePadSurface.Input() {
                        @Override public void select() {
                            if (closed || generation != epoch || !eligible()) return;
                            send(() -> {
                                remote.buttons(ICv10PhonePad.TRIGGER);
                                remote.buttons(0);
                            });
                        }
                        @Override public void recenter() {
                            if (!closed && generation == epoch && eligible()) send(remote::recenter);
                        }
                    });
                    return;
                }
                if (!(decor() instanceof ViewGroup)) { send(remote::hide); return; }
                live = true;
                panel = new Cv10PhonePadView(owner, resources, settings, new Cv10PhonePadView.Input() {
                    @Override public void button(int bit, boolean down) { setButton(bit, down); }
                    @Override public void touch(boolean active, float x, float y, boolean edge) {
                        setTouch(active, x, y, edge);
                    }
                    @Override public void recenter() { send(remote::recenter); }
                    @Override public void swapHands() { send(remote::swapHands); }
                    @Override public void switchPhone(int hand) {
                        currentPhoneHand = hand;
                        if (panel != null) panel.refreshPhoneHand(hand);
                        send(() -> {
                            remote.switchPhone(hand);
                            if (hand != org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_OFF) {
                                int confirmed = remote.currentPhoneHand();
                                ui.post(() -> {
                                    if (!closed && generation == epoch && panel != null) {
                                        currentPhoneHand = confirmed;
                                        panel.refreshPhoneHand(confirmed);
                                    }
                                });
                            }
                        });
                    }
                    @Override public void screenshot() { send(remote::screenshot); }
                    @Override public boolean paired() { return pcAvailable; }
                    @Override public int currentPhoneHand() { return currentPhoneHand; }
                    @Override public void gamepad(int mode, int[] state) { send(() -> remote.gamepad(mode,state)); }
                    @Override public void volume(float fraction) { send(() -> remote.setVolume(fraction)); }
                    @Override public void suspend(boolean value) {
                        send(() -> {
                            if (remote.setSuspended(value)) ui.post(() -> {
                                if (!closed && generation == epoch && panel != null) {
                                    held = 0;
                                    panel.setSuspended(value);
                                }
                            });
                        });
                    }
                });
                panel.restoreMode(initialMode);
                panel.setSuspended(initiallySuspended);
                Cv10PhonePadBrightness.bind(panel, owner.getWindow());
                ((ViewGroup) decor()).addView(panel, new ViewGroup.LayoutParams(-1,-1));
                applyOrientation(initialMode, initiallySuspended);
                ui.postDelayed(refresh, 500);
                Log.i(TAG, "Portrait controller attached to " + owner.getComponentName().flattenToShortString());
            });
        });
    }
    void close() {
        ui.post(() -> {
            if (closed) return;
            closed = true;
            ui.removeCallbacks(retry);
            if (decor().getViewTreeObserver().isAlive()) decor().getViewTreeObserver().removeOnWindowFocusChangeListener(this);
            remove();
            restoreOrientation();
            send(remote::close);
            worker.shutdown();
        });
    }

    private void setButton(int bit, boolean down) {
        int next = down ? held | bit : held & ~bit;
        if (next == held) return;
        held = next;
        send(() -> remote.buttons(next));
    }
    private void setTouch(boolean active, float x, float y, boolean transition) {
        // Keep edges in the same FIFO as select. A slow binder never accumulates stale moves.
        if (transition) {
            synchronized (moveLock) { pendingMove = null; }
            send(() -> remote.touch(active, x, y));
            return;
        }
        final float[] point;
        synchronized (moveLock) {
            if (pendingMove != null) {
                pendingMove[0] = x;
                pendingMove[1] = y;
                return;
            }
            pendingMove = point = new float[]{x, y};
        }
        send(() -> {
            synchronized (moveLock) {
                if (pendingMove != point) return;
                pendingMove = null;
            }
            remote.touch(true, point[0], point[1]);
        });
    }
}
