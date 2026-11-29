// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.util.Log;

import org.freedesktop.monado.android_common.Cv10UsbAccess;

/** CV10 physical backlight, using the glasses' HID feature reports. */
final class Cv10GlassesBrightness {
    static final int MAX = 4;
    static final int READ = -1;
    static final int UNAVAILABLE = -2;
    static final int FAILED = -3;
    private static final String TAG = "Cv10GlassesBrightness";
    private static final String LEVEL = "level";
    private static final int TIMEOUT_MS = 350;
    // The settings Activity and the out-of-process RuntimeService share this Android process.
    private static UsbDevice activeDevice;
    private static UsbDeviceConnection activePort;

    private Cv10GlassesBrightness() {}

    static UsbInterface findInterface(UsbDevice glass) {
        for (int i = 0; i < glass.getInterfaceCount(); ++i) {
            UsbInterface hid = glass.getInterface(i);
            if (hid.getId() == 3 && hid.getAlternateSetting() == 0 && hid.getInterfaceClass() == 3 &&
                    hid.getInterfaceSubclass() == 0 && hid.getInterfaceProtocol() == 0) return hid;
        }
        return null;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("cv10_glasses_brightness", Context.MODE_PRIVATE);
    }

    static synchronized void attach(Context context, UsbDevice glass, UsbDeviceConnection port, int interfaceId) {
        activeDevice = glass;
        activePort = port;
        int saved = preferences(context).getInt(LEVEL, READ);
        if (saved >= 0 && saved <= MAX) {
            try {
                transfer(port, interfaceId, saved);
            } catch (RuntimeException failure) {
                Log.w(TAG, "Could not restore CV10 brightness", failure);
            }
        }
    }

    static synchronized void detach(UsbDeviceConnection port) {
        if (activePort == port) {
            activeDevice = null;
            activePort = null;
        }
    }

    static synchronized int access(Context context, int level) {
        if (level < READ || level > MAX) return FAILED;
        UsbManager manager = context.getSystemService(UsbManager.class);
        UsbDevice glass = Cv10UsbAccess.find(manager);
        if (glass == null || !manager.hasPermission(glass)) return UNAVAILABLE;
        UsbInterface hid = findInterface(glass);
        if (hid == null) return UNAVAILABLE;
        try {
            int result;
            if (glass.equals(activeDevice)) {
                result = transfer(activePort, hid.getId(), level);
            } else {
                UsbDeviceConnection port = manager.openDevice(glass);
                if (port == null) {
                    Log.w(TAG, "Could not open CV10 USB device for brightness");
                    return FAILED;
                }
                try {
                    // Match the IMU reader when Android has already attached its kernel HID driver.
                    if (!port.claimInterface(hid, false) && !port.claimInterface(hid, true)) {
                        Log.w(TAG, "Could not claim CV10 HID interface for brightness");
                        return FAILED;
                    }
                    try {
                        result = transfer(port, hid.getId(), level);
                    } finally {
                        port.releaseInterface(hid);
                    }
                } finally {
                    port.close();
                }
            }
            if (level >= 0 && result == level) preferences(context).edit().putInt(LEVEL, result).apply();
            return result;
        } catch (RuntimeException failure) {
            Log.w(TAG, "Could not access CV10 brightness", failure);
            return FAILED;
        }
    }

    private static int transfer(UsbDeviceConnection port, int interfaceId, int level) {
        if (level >= 0) {
            byte[] report = {3, (byte) level};
            if (port.controlTransfer(0x21, 9, 0x0303, interfaceId, report, report.length, TIMEOUT_MS) != report.length) {
                Log.w(TAG, "CV10 brightness write failed for level " + level);
                return FAILED;
            }
            // EP0 acknowledges the write before the headset task updates its brightness cache.
            SystemClock.sleep(60);
        }
        byte[] value = new byte[1];
        int bytes = port.controlTransfer(0xa1, 1, 0x030a, interfaceId, value, value.length, TIMEOUT_MS);
        if (bytes != value.length || value[0] < 0 || value[0] > MAX || (level >= 0 && value[0] != level)) {
            Log.w(TAG, "CV10 brightness readback failed: requested=" + level + " bytes=" + bytes + " value=" + value[0]);
            return FAILED;
        }
        Log.i(TAG, (level < 0 ? "Read" : "Set and verified") + " CV10 brightness " + value[0]);
        return value[0];
    }
}
