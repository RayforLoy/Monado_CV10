// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.hardware.usb.UsbDevice;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Direct V4L2 reader for the locator's stereo camera.
 *
 * Used when the Android Camera HAL keeps the kit's UVC interface away from Camera2 but the
 * kernel uvcvideo driver still exposes a capture node. This path is also exempt from the
 * Android 11 rule that denies camera access to foreground services started in the background.
 *
 * On stock Android an untrusted app cannot open a V4L2 node: the accompanying Magisk module
 * (fixes/6dof-diagnostics/magisk-module) relaxes the sepolicy and node permissions. Without it
 * open() fails with EACCES and the service reports that plainly.
 */
final class Cv10KitV4l2 implements AutoCloseable {
    private static final String TAG = "Cv10KitV4l2";

    interface Frames {
        /** Called on the reader thread. Valid only until it returns. */
        void onFrame(ByteBuffer frame);

        void onFailure(String message);
    }

    static {
        System.loadLibrary("cv10-kit-slam");
    }

    private Cv10KitV4l2() {}

    /** Finds the kit capture node by VIDIOC_QUERYCAP card name, not by a hard-coded number. */
    static String find(UsbDevice kit) {
        return nativeFind();
    }

    /** Starts streaming and throws when the node cannot be opened, negotiated or started. */
    static Cv10KitV4l2 open(UsbDevice kit, Frames frames) throws IOException {
        String node = find(kit);
        if (node == null) throw new IOException("The locator's UVC capture node is missing. Reconnect the kit.");
        nativeStart(node, frames);
        Log.i(TAG, "streaming " + node);
        return new Cv10KitV4l2();
    }

    @Override
    public void close() {
        nativeStop();
    }

    private static native String nativeFind();

    private static native int nativeStart(String node, Object sink) throws IOException;

    private static native void nativeStop();
}
