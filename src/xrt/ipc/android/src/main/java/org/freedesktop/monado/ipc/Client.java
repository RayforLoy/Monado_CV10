// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Implementation of the Monado AIDL server
 * @author Rylie Pavlik <rylie.pavlik@collabora.com>
 * @ingroup ipc_android
 */

package org.freedesktop.monado.ipc;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import androidx.annotation.Keep;
import androidx.annotation.Nullable;
import java.io.IOException;
import java.util.concurrent.Executors;
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost;
import org.freedesktop.monado.auxiliary.MonadoView;
import org.freedesktop.monado.auxiliary.NativeCounterpart;
import org.freedesktop.monado.auxiliary.SystemUiController;

/**
 * Provides the client-side code to initiate connection to Monado IPC service.
 *
 * <p>This class will get loaded into the OpenXR client application by our native code.
 */
@Keep
public class Client implements ServiceConnection {
    private static final String TAG = "monado-ipc-client";

    /** Used to block until binder is ready. */
    private final Object binderSync = new Object();

    /** Keep track of the ipc_client_android instance over on the native side. */
    private final NativeCounterpart nativeCounterpart;

    /**
     * Pointer to local IPC proxy: calling methods on it automatically transports arguments across
     * binder IPC.
     *
     * <p>May be null!
     */
    @Keep public IMonado monado = null;

    @Keep
    public int getControllerModelFd() {
        IMonado service = monado;
        if (service == null) return -1;
        try {
            android.os.ParcelFileDescriptor model = service.getCv10ControllerModel();
            return model == null ? -1 : model.detachFd();
        } catch (android.os.RemoteException e) {
            Log.w(TAG, "CF20 controller model unavailable", e);
            return -1;
        }
    }

    /**
     * Indicates that we tried to connect but failed.
     *
     * <p>Used to distinguish a "not yet fully connected" null monado member from a "tried and
     * failed" null monado member.
     */
    @Keep public boolean failed = false;

    @Keep public boolean runtimeWakeEnabled = false;

    /**
     * "Our" side of the socket pair - the other side is sent to the server automatically on
     * connection.
     */
    private ParcelFileDescriptor fd = null;

    /** Context provided by app. */
    private Context context = null;

    /** Context of the runtime package */
    private Context runtimePackageContext = null;

    /** Control system ui visibility */
    private SystemUiController systemUiController = null;

    /**
     * Constructor
     *
     * @param nativePointer the corresponding native object's pointer.
     */
    @Keep
    public Client(long nativePointer) {
        this.nativeCounterpart = new NativeCounterpart(nativePointer);
        this.nativeCounterpart.markAsUsedByNativeCode();
    }

    // The client owns the presentation when the service cannot draw its own window.
    private MonadoView appView;
    private Runnable releaseCv10RateVote;
    private Cv10ClientPhonePad phonePad;
    private volatile Activity phonePadActivity;
    private final IBinder phoneLife = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == Cv10PhonePadHost.EXIT_CURRENT_APP_TRANSACTION) {
                Activity activity = phonePadActivity;
                if (activity != null) {
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) activity.finishAndRemoveTask();
                    });
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };
    private boolean closed;
    private Intent runtimeWakeIntent;

    @Keep
    public boolean requestRuntimeWake() {
        final Intent intent;
        synchronized (this) {
            if (closed || runtimeWakeIntent == null) {
                return false;
            }
            intent = runtimeWakeIntent;
        }
        final ServiceConnection wake = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {}

            @Override
            public void onServiceDisconnected(ComponentName name) {}
        };
        try {
            // Ask ActivityManager to bind without an IPC call into the potentially frozen service.
            boolean bound = context.bindService(intent, wake, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
            context.unbindService(wake);
            if (bound) {
                Log.d(TAG, "Requested a runtime wake after an IPC stall");
            }
            return bound;
        } catch (IllegalArgumentException | SecurityException e) {
            Log.w(TAG, "Runtime wake binding failed", e);
            return false;
        }
    }

    @Keep
    public synchronized void phoneSession(boolean active) {
        if (!closed && phonePad != null) phonePad.session(active);
    }

    private void shutdown() {
        synchronized (this) {
            closed = true;
            phonePadActivity = null;
            if (appView != null) {
                MonadoView.removeFromWindow(appView);
                appView = null;
            }
            if (releaseCv10RateVote != null) {
                new Handler(Looper.getMainLooper()).post(releaseCv10RateVote);
                releaseCv10RateVote = null;
            }
            if (phonePad != null) {
                phonePad.close();
                phonePad = null;
            }
        }
        monado = null;
        if (context != null) {
            context.unbindService(this);
        }

        if (fd != null) {
            try {
                fd.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
            fd = null;
        }
    }

    /** Let the native code notify us that it is no longer using this class. */
    @Keep
    public void markAsDiscardedByNative() {
        nativeCounterpart.markAsDiscardedByNative(TAG);
        shutdown();
    }

    /**
     * Bind to the Monado IPC service, and block until it is fully connected.
     *
     * <p>The IPC client code on Android should load this class (from the right package),
     * instantiate this class (retaining a reference to it!), and call this method.
     *
     * <p>This method must not be called from the main (UI) thread.
     *
     * @param context_ Context to use to make the connection. (We get the application context from
     *     it.)
     * @param packageName The package name containing the Monado runtime. The caller is guaranteed
     *     to know this because it had to load this class from that package. There's a define in
     *     xrt_config_android.h to use for this.
     * @return the fd number - do not close! (dup if you want to be able to close it) Returns -1 if
     *     something went wrong.
     *     <p>Various builds, variants, etc. will have different package names, but we must specify
     *     the package name explicitly to avoid violating security restrictions.
     */
    @Keep
    public int blockingConnect(Context context_, String packageName) {
        Log.i(TAG, "blockingConnect");
        phonePadActivity = context_ instanceof Activity ? (Activity) context_ : null;

        if (isPocketXrAppPanel(context_, packageName)) {
            Log.i(TAG, "Pocket XR app panels cannot use CV10 direct display. Use its OpenXR app screen.");
            return -1;
        }

        synchronized (binderSync) {
            if (!bind(context_, packageName)) {
                Log.e(TAG, "Bind failed immediately");
                // Bind failed immediately
                return -1;
            }
            try {
                binderSync.wait();
            } catch (InterruptedException e) {
                Log.e(TAG, "Interrupted: " + e);
                return -1;
            }
        }

        if (monado == null) {
            Log.e(TAG, "Invalid binder object");
            return -1;
        }

        // This block of code asynchronously create a MonadoView attached to activity and
        // waits for Surface creation. Native code (comp_window_android_init_swapchain() method)
        // will poll for ANativeWindow created from this Surface.
        // TODO: just initiate MonadoView attachment and add callback to native code to
        // notify about Surface status and pass it to OpenXR application as a Session lifecycle
        // (ready ... synchronized ... visible ... focused)
        new Thread(
                        () -> {
                            Activity activity = null;
                            if (context_ instanceof Activity) {
                                activity = (Activity) context_;
                            }

                            try {
                                if (activity != null && !monado.canDrawOverOtherApps()) {
                                    Surface surface = attachViewAndGetSurface(activity);
                                    if (surface == null) {
                                        Log.e(TAG, "Failed to create surface");
                                        handleFailure();
                                        return;
                                    }

                                    monado.passAppSurface(surface);
                                } else if (activity != null && MonadoView.canPresentOnCv10(activity)) {
                                    Activity owner = activity;
                                    owner.runOnUiThread(() -> {
                                        synchronized (Client.this) {
                                            if (!closed && !owner.isDestroyed()) {
                                                releaseCv10RateVote = MonadoView.requestCv10PrimaryRate(owner);
                                            }
                                        }
                                    });
                                }
                            } catch (RemoteException e) {
                                e.printStackTrace();
                            } catch (Throwable t) {
                                Log.w(TAG, "MonadoView attach failed, continuing: " + t);
                            }

                            if (activity != null) {
                                try {
                                    systemUiController =
                                            new SystemUiController(activity.getWindow().getDecorView());
                                    systemUiController.hide();
                                } catch (Throwable t) {
                                    // Runtime classes compiled against a newer
                                    // Kotlin stdlib than the host app ships can
                                    // throw NoSuchMethodError here; hiding the
                                    // system UI is cosmetic, never fatal.
                                    Log.w(TAG, "SystemUiController unavailable, skipping: " + t);
                                }
                            }
                        })
                .start();

        // Create socket pair
        ParcelFileDescriptor theirs;
        ParcelFileDescriptor ours;
        try {
            ParcelFileDescriptor[] fds = ParcelFileDescriptor.createSocketPair();
            ours = fds[0];
            theirs = fds[1];
            boolean padGateActivity = context_ instanceof Activity;
            boolean padGateRuntime = isCv10RuntimePackage(packageName);
            boolean padGateContext = runtimePackageContext != null
                    // Accept the app-context fallback used when the runtime
                    // package is not visible to this client (Android 11+
                    // package visibility): the pad connection binds by
                    // explicit component, so it works without a <queries>
                    // declaration as well.
                    && (packageName.equals(runtimePackageContext.getPackageName())
                        || runtimePackageContext == context);
            boolean padGateForeign = !packageName.equals(context_.getPackageName())
                    || context_ instanceof Cv10PhonePadSurface;
            boolean padGatePresent = padGateActivity && MonadoView.canPresentOnCv10(context_);
            Log.i(TAG, "Phone pad gate: activity=" + padGateActivity + " runtime=" + padGateRuntime
                    + " context=" + padGateContext + " foreign=" + padGateForeign
                    + " canPresent=" + padGatePresent + " package=" + packageName);
            if (padGateActivity && padGateRuntime && padGateContext && padGateForeign
                    && padGatePresent) {
                ICv10PhonePad remote = monado.connectWithPhonePad(theirs, phoneLife);
                if (remote != null) {
                    synchronized (this) {
                        if (closed) {
                            remote.close();
                        } else {
                            try {
                                phonePad = new Cv10ClientPhonePad((Activity) context_, runtimePackageContext, remote);
                            } catch (Throwable t) {
                                // Host-app classpath may lack newer Kotlin
                                // stdlib methods the runtime classes were
                                // compiled against; run without phone pad.
                                Log.w(TAG, "Phone pad unavailable, continuing without it: " + t);
                                phonePad = null;
                            }
                        }
                    }
                }
            } else {
                monado.connect(theirs);
            }
        } catch (IOException e) {
            e.printStackTrace();
            Log.e(TAG, "could not create socket pair: " + e);
            handleFailure();
            return -1;
        } catch (RemoteException e) {
            e.printStackTrace();
            Log.e(TAG, "could not connect to service: " + e);
            handleFailure();
            return -1;
        }

        fd = ours;
        Log.i(TAG, "Socket fd " + fd.getFd());
        return fd.getFd();
    }

    private static boolean isPocketXrAppPanel(Context context, String runtimePackage) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !(context instanceof Activity)) {
            return false;
        }
        if (!isCv10RuntimePackage(runtimePackage)) {
            return false;
        }
        // Pocket XR restores ordinary panels with CATEGORY_LAUNCHER. Its XR app screen is separate.
        Display display = context.getDisplay();
        return display != null
                && display.getDisplayId() != Display.DEFAULT_DISPLAY
                && display.getName().startsWith("Pocket XR: ");
    }

    private static boolean isCv10RuntimePackage(String packageName) {
        return "org.cv10.monado.out_of_process".equals(packageName)
                || "org.cv10.monado.out_of_process.launcher_preview".equals(packageName);
    }

    /**
     * Bind to the Monado IPC service - this asynchronously starts connecting (and launching the
     * service if it's not already running)
     *
     * @param context_ Context to use to make the connection. (We get the application context from
     *     it.)
     * @param packageName The package name containing the Monado runtime. The caller is guaranteed
     *     to know this because it had to load this class from that package. There's a define in
     *     xrt_config_android.h to use for this.
     *     <p>Various builds, variants, etc. will have different package names, but we must specify
     *     the package name explicitly to avoid violating security restrictions.
     */
    public boolean bind(Context context_, String packageName) {
        Log.i(TAG, "bind");
        context = context_.getApplicationContext();
        if (context == null) {
            // in case app context returned null
            context = context_;
        }
        try {
            runtimePackageContext =
                    context.createPackageContext(
                            packageName,
                            Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE);
        } catch (PackageManager.NameNotFoundException e) {
            // Clients without <queries> entries for the runtime package
            // (Android package visibility) land here even though the
            // runtime is installed. Fall back to the app context and
            // let the explicit-package bindService below try anyway;
            // features needing runtime resources check the package name.
            Log.w(TAG, "bind: runtime package not visible, using app context: " + packageName);
            runtimePackageContext = context;
        }

        Intent intent = new Intent(BuildConfig.SERVICE_ACTION).setPackage(packageName);
        if (runtimePackageContext == context && !packageName.equals(context.getPackageName())) {
            // Package-invisible fallback: bind by explicit component,
            // which Android delivers to exported services regardless of
            // <queries> visibility (implicit resolution is filtered).
            intent.setComponent(
                    new ComponentName(packageName, "org.freedesktop.monado.ipc.MonadoService"));
        }
        runtimeWakeEnabled = Build.VERSION.SDK_INT >= 36
                && "samsung".equalsIgnoreCase(Build.MANUFACTURER)
                && isCv10RuntimePackage(packageName)
                && !packageName.equals(context.getPackageName());
        if (runtimeWakeEnabled) {
            runtimeWakeIntent = intent;
        }

        if (!bindService(context, intent)) {
            Log.e(TAG, "bindService: Service " + intent + " could not be found to bind!");
            return false;
        }

        // does not bind right away! This takes some time.
        return true;
    }

    private boolean bindService(Context context, Intent intent) {
        boolean result;
        int flags = Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT | Context.BIND_ABOVE_CLIENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            result =
                    context.bindService(
                            intent,
                            flags | Context.BIND_INCLUDE_CAPABILITIES,
                            Executors.newSingleThreadExecutor(),
                            this);
        } else {
            result = context.bindService(intent, this, flags);
        }

        return result;
    }

    /** Some on-failure cleanup. */
    private void handleFailure() {
        failed = true;
        shutdown();
    }

    @Nullable private Surface attachViewAndGetSurface(Activity activity) {
        MonadoView monadoView;
        synchronized (this) {
            if (closed) return null;
            monadoView = MonadoView.attachToActivity(activity);
            appView = monadoView;
        }
        SurfaceHolder holder = monadoView.waitGetSurfaceHolder(2000);
        Surface surface = null;
        if (holder != null) {
            surface = holder.getSurface();
        }

        return surface;
    }

    /**
     * Handle the asynchronous connection of the binder IPC.
     *
     * @param name should match the preceding intent, but not used.
     * @param service the associated service, which we cast in this function.
     */
    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        Log.i(TAG, "onServiceConnected");

        synchronized (binderSync) {
            monado = IMonado.Stub.asInterface(service);
            binderSync.notify();
        }
    }

    /**
     * Handle asynchronous disconnect.
     *
     * @param name should match the preceding intent, but not used.
     */
    @Override
    public void onServiceDisconnected(ComponentName name) {
        Log.i(TAG, "onServiceDisconnected");
        shutdown();
        // ! @todo tell C/C++ that the world is crumbling, then close the fd here.
    }

    /*
     * @todo do we need to watch for a disconnect here?
     *   https://stackoverflow.com/questions/18078914/notify-an-android-service-when-a-bound-client-disconnects
     *
     * Our existing native disconnect handling might be sufficient.
     */
}
