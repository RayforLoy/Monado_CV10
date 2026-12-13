// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/** Android-compatible libuvc streaming for the original packed Y8 CV10 locator. */
final class Cv10KitUvc {
    static { System.loadLibrary("cv10-kit-uvc"); }

    private Cv10KitUvc() {}

    static synchronized native boolean start(int fd, int busnum, int devaddr);
    static synchronized native boolean poll(byte[] output);
    static synchronized native void stop();
}
