// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.Context;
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
    private final Runnable refresh = this::refreshLayout;
    private boolean session, closed, pending, live;
    private int generation, held, attempts;
    private Cv10PhonePadView panel;
    private final Object moveLock = new Object();
    private float[] pendingMove;

    Cv10ClientPhonePad(Activity owner, Context resources, ICv10PhonePad remote) {
        this.owner = owner; this.resources = resources; this.remote = remote;
    }
    private View decor() { return owner.getWindow().getDecorView(); }
    void session(boolean active) {
        ui.post(() -> {
            if (closed || session == active) return;
            session = active;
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
    private void refreshLayout() {
        int epoch = generation;
        send(() -> {
            Cv10PhonePadLayout settings = Cv10PhonePadLayout.fromWire(remote.getLayout());
            ui.post(() -> {
                if (!closed && generation == epoch && panel != null) panel.setControlLayout(settings);
            });
        });
        ui.postDelayed(refresh, 500);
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
            return;
        }
        if (pending || live) return;
        pending = true;
        final int epoch = ++generation;
        // The control face stays portrait even when a third-party app locks landscape.
        final int rotation = decor().getDisplay().getRotation() == Surface.ROTATION_180
                ? Surface.ROTATION_180 : Surface.ROTATION_0;
        final boolean customSurface = owner instanceof Cv10PhonePadSurface;
        final boolean preferOverlay = owner instanceof NativeActivity &&
                decor().getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY;
        worker.execute(() -> {
            int result;
            int[] layout = null;
            boolean suspended = false, paired = false;
            int savedMode = 0;
            try {
                result = remote.activateForWindow(rotation, preferOverlay);
                if (result == ICv10PhonePad.DECOR && !customSurface) {
                    layout = remote.getLayout();
                    suspended = remote.isSuspended();
                    paired = remote.pairedPc(); savedMode = remote.gamepadMode();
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
                if (!eligible()) { if (mode != ICv10PhonePad.INACTIVE) send(remote::hide); return; }
                if (mode == ICv10PhonePad.INACTIVE) {
                    ui.postDelayed(retry, ++attempts < 8 ? 200L : 1500L);
                    return;
                }
                if (mode == ICv10PhonePad.OVERLAY) {
                    live = true;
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
                    @Override public void screenshot() { send(remote::screenshot); }
                    @Override public boolean paired() { return pcAvailable; }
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
