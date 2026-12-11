// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.freedesktop.monado.android_common.Cv10UsbAccess;
import org.freedesktop.monado.auxiliary.MonadoView;

/** Wakes the headset panels through their runtime PCUI port without blocking IMU acquisition. */
final class Cv10PanelWake {
    private static final String TAG = "MonadoCV10";
    private static final long RECOVERY_DISCONNECT_TIMEOUT_MS = 2500;
    private static final long RECOVERY_RETURN_TIMEOUT_MS = 6000;
    private static final AtomicBoolean recovering = new AtomicBoolean();
    private int requestedId = -1;
    private volatile long generation;
    private final Object pcuiLock = new Object();

    synchronized void request(UsbManager usb, UsbDevice glass, boolean openedSensors) {
        if (glass.getVendorId() != 0x12d1 || glass.getProductId() != 0x107e
                || !usb.hasPermission(glass)) return;
        // Android can reuse the same bus address after the headset re-enumerates.
        // A newly opened HID stream needs panel initialization even with the same device ID.
        if (!openedSensors && requestedId == glass.getDeviceId()) return;
        requestedId = glass.getDeviceId();
        final long attachment = ++generation;
        new Thread(() -> {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    synchronized (pcuiLock) {
                        UsbDevice attached = usb.getDeviceList().get(glass.getDeviceName());
                        if (attachment != generation || attached == null
                                || attached.getDeviceId() != glass.getDeviceId()
                                || !usb.hasPermission(attached)) return;
                        wake(usb, attached);
                    }
                    return;
                } catch (IOException error) {
                    Log.w(TAG, "CV10 PCUI attempt " + (attempt + 1) + ": " + error.getMessage());
                    if (attempt == 0) SystemClock.sleep(600);
                } catch (RuntimeException error) {
                    Log.w(TAG, "CV10 PCUI unavailable", error);
                    return;
                }
            }
        }, "CV10-PCUI").start();
    }

    private static void wake(UsbManager usb, UsbDevice glass) throws IOException {
        withPanel(usb, glass, (port, in, out) -> {
            selectMobileSource(port, in, out);
            String reply = query(port, in, out, "AT^SWITCHSCREEN=1");
            if (!hasLine(reply, "OK")) throw new IOException("panel command rejected");
            Log.i(TAG, "CV10 PCUI AT^SWITCHSCREEN=1 OK");
            return null;
        });
    }

    static Cv10PanelRecovery.Result recoverDisplay(Context context) {
        if (!recovering.compareAndSet(false, true)) return Cv10PanelRecovery.Result.BUSY;
        try {
            UsbManager usb = context.getSystemService(UsbManager.class);
            UsbDevice glass = Cv10UsbAccess.find(usb);
            DisplayManager displays = context.getSystemService(DisplayManager.class);
            Display original = displays == null ? null : findPhysicalCv10(displays);
            if (glass == null || !usb.hasPermission(glass) || original == null) {
                return Cv10PanelRecovery.Result.UNAVAILABLE;
            }
            int originalId = original.getDisplayId();
            Log.i(TAG, "CV10 lab recovery starting on display " + originalId);
            Cv10PanelRecovery.Result result = withPanel(usb, glass, (port, in, out) -> Cv10PanelRecovery.cycle(
                    on -> recoveryScreenCommand(port, in, out, on),
                    () -> waitForDisplayChange(RECOVERY_DISCONNECT_TIMEOUT_MS,
                            () -> displays.getDisplay(originalId) == null),
                    () -> waitForDisplayChange(RECOVERY_RETURN_TIMEOUT_MS,
                            () -> findPhysicalCv10(displays) != null)));
            Log.i(TAG, "CV10 lab recovery result=" + result);
            return result;
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "CV10 lab recovery unavailable", error);
            return Cv10PanelRecovery.Result.UNAVAILABLE;
        } finally {
            recovering.set(false);
        }
    }

    private static Display findPhysicalCv10(DisplayManager displays) {
        for (Display display : displays.getDisplays()) {
            if (display.getDisplayId() != Display.DEFAULT_DISPLAY && display.isValid()
                    && MonadoView.hasCv10DisplayIdentity(display)) return display;
        }
        return null;
    }

    private static boolean waitForDisplayChange(long timeoutMs, BooleanSupplier observed) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            if (observed.getAsBoolean()) return true;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        return observed.getAsBoolean();
    }

    private static boolean recoveryScreenCommand(UsbDeviceConnection port, UsbEndpoint in, UsbEndpoint out,
                                                 boolean on) {
        String parameter = on ? "1" : "0";
        try {
            String reply = query(port, in, out, "AT^SWITCHSCREEN=" + parameter, "^SWITCHSCREEN=" + parameter);
            boolean confirmed = hasLine(reply, "OK");
            Log.i(TAG, "CV10 lab SWITCHSCREEN=" + parameter + " confirmed=" + confirmed);
            return confirmed;
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "CV10 lab SWITCHSCREEN=" + parameter + " unconfirmed", error);
            return false;
        }
    }

    private interface PanelCommand<T> {
        T run(UsbDeviceConnection port, UsbEndpoint in, UsbEndpoint out) throws IOException;
    }

    private static <T> T withPanel(UsbManager usb, UsbDevice glass, PanelCommand<T> command) throws IOException {
        for (int i = 0; i < glass.getInterfaceCount(); i++) {
            UsbInterface iface = glass.getInterface(i);
            if (iface.getId() != 0 || iface.getAlternateSetting() != 0 || iface.getInterfaceClass() != 0xff
                    || iface.getInterfaceSubclass() != 0x13 || iface.getInterfaceProtocol() != 0x12) continue;
            UsbEndpoint in = null, out = null;
            for (int j = 0; j < iface.getEndpointCount(); j++) {
                UsbEndpoint ep = iface.getEndpoint(j);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getAddress() == 0x81) in = ep;
                if (ep.getAddress() == 0x01) out = ep;
            }
            if (in == null || out == null) break;
            UsbDeviceConnection port = usb.openDevice(glass);
            if (port == null) throw new IOException("open failed");
            try {
                if (!port.claimInterface(iface, false)) throw new IOException("interface busy");
                try {
                    String model = query(port, in, out, "AT^DEVMODEL?");
                    boolean cv10 = hasLine(model, "^DEVMODEL:CV10");
                    if (!cv10) {
                        String version = query(port, in, out, "AT^SWVER");
                        for (String line : version.split("[\r\n]+")) {
                            if (line.trim().matches("MAINVER:CV10AC[0-9.]+")) cv10 = true;
                        }
                    }
                    if (!cv10) throw new IOException("PCUI identity did not confirm CV10");
                    return command.run(port, in, out);
                } finally {
                    port.releaseInterface(iface);
                }
            } finally {
                port.close();
            }
        }
        throw new IOException("PCUI runtime interface or endpoints missing");
    }

    private static void selectMobileSource(UsbDeviceConnection port, UsbEndpoint in, UsbEndpoint out) {
        try {
            String info = query(port, in, out, "AT^CABLEINFO?");
            for (String line : info.split("[\\r\\n]+")) {
                String entry = line.trim();
                if (!entry.matches("\\^CABLEINFO=1[0-9A-Fa-f]{8}[0-9]{3}[+-][0-9]{3}")) continue;
                Log.i(TAG, "CV10 original cable, version field " + entry.substring(12, 20));
                String source = query(port, in, out, "AT^GETSOURCE?");
                if (hasLine(source, "^SOURCE TYPE(0:phone, 1:PC):1")) {
                    if (hasLine(query(port, in, out, "AT^SETSOURCE=0"), "OK")) {
                        String confirmed = query(port, in, out, "AT^GETSOURCE?");
                        Log.i(TAG, "CV10 original cable phone source confirmed=" +
                                hasLine(confirmed, "^SOURCE TYPE(0:phone, 1:PC):0"));
                    }
                }
                return;
            }
        } catch (IOException e) {
            Log.d(TAG, "Cable/source query unavailable: " + e.getMessage());
        }
    }

    private static boolean hasLine(String reply, String expected) {
        for (String line : reply.split("[\r\n]+")) {
            if (expected.equals(line.trim())) return true;
        }
        return false;
    }

    private static String query(UsbDeviceConnection port, UsbEndpoint in, UsbEndpoint out, String command)
            throws IOException {
        return query(port, in, out, command, null);
    }

    private static String query(UsbDeviceConnection port, UsbEndpoint in, UsbEndpoint out, String command,
                                String expectedEcho) throws IOException {
        byte[] request = (command + "\r\n").getBytes(StandardCharsets.US_ASCII);
        if (port.bulkTransfer(out, request, request.length, 1000) != request.length) {
            throw new IOException(command + " send incomplete");
        }
        long end = SystemClock.elapsedRealtime() + 2000;
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        byte[] packet = new byte[in.getMaxPacketSize()];
        while (SystemClock.elapsedRealtime() < end && collected.size() < 4096) {
            int n = port.bulkTransfer(in, packet, packet.length, 200);
            if (n <= 0) continue;
            collected.write(packet, 0, n);
            String reply = collected.toString("US-ASCII");
            if (expectedEcho != null) {
                int echo = reply.lastIndexOf(expectedEcho + "\r");
                if (echo < 0) continue;
                reply = reply.substring(echo + expectedEcho.length());
            }
            if (hasLine(reply, "OK") || hasLine(reply, "ERROR")) return reply;
        }
        throw new IOException(command + " reply timeout");
    }
}
