// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.util.Size;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;

/**
 * The locator's Camera2 stream, with app-level raw UVC as a fallback.
 * On this device the external Camera2 HAL lists no usable device, so the
 * raw UVC path (force-claimed USB interfaces via libuvc) is the live one.
 */
final class Cv10KitCamera implements AutoCloseable {
    interface Frames {
        void onImage(Image image);
        void onStereo(Cv10KitReport.StereoFrame frame);
        void onFailure(String message);
    }

    static boolean findRaw(Context context) {
        UsbManager usb = context.getSystemService(UsbManager.class);
        if (usb == null) return false;
        for (UsbDevice candidate : usb.getDeviceList().values()) {
            if (candidate.getVendorId() == Cv10KitReport.VENDOR_ID
                    && candidate.getProductId() == Cv10KitReport.PRODUCT_ID) {
                return usb.hasPermission(candidate);
            }
        }
        return false;
    }

    private static final Size SIZE = new Size(Cv10KitReport.FRAME_WIDTH, Cv10KitReport.FRAME_HEIGHT);
    private static final int FRAME_BYTES = Cv10KitReport.FRAME_WIDTH * Cv10KitReport.FRAME_HEIGHT;
    private final Handler handler;
    private final Frames frames;
    private ImageReader images;
    private CameraDevice camera;
    private CameraCaptureSession capture;
    private UsbDeviceConnection rawConnection;
    private UsbInterface rawControl;
    private UsbInterface rawStreaming;
    private volatile Thread rawWorker;
    private volatile boolean rawClosed;
    private volatile boolean rawStarted;

    Cv10KitCamera(Handler handler, Frames frames) {
        this.handler = handler;
        this.frames = frames;
    }

    static String find(Context context) throws CameraAccessException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) return null;
        String found = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics flags = manager.getCameraCharacteristics(id);
            Integer facing = flags.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_EXTERNAL) continue;
            StreamConfigurationMap streams = flags.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = streams == null ? null : streams.getOutputSizes(Cv10KitReport.FRAME_FORMAT);
            if (sizes == null || !Arrays.asList(sizes).contains(SIZE)) continue;
            if (found != null) return null;
            found = id;
        }
        return found;
    }

    void open(Context context) throws CameraAccessException {
        String id = null;
        try {
            id = find(context);
        } catch (CameraAccessException | RuntimeException ignored) {
        }
        if (id != null) {
            try {
                openCamera2(context, id);
                return;
            } catch (CameraAccessException | RuntimeException failure) {
                close();
            }
        }
        openRawUsb(context);
    }

    private void openCamera2(Context context, String id) throws CameraAccessException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        final ImageReader reader = ImageReader.newInstance(SIZE.getWidth(), SIZE.getHeight(),
                Cv10KitReport.FRAME_FORMAT, 2);
        images = reader;
        reader.setOnImageAvailableListener(source -> {
            if (images != source) return;
            try (Image image = source.acquireLatestImage()) {
                if (image != null && image.getPlanes().length == 1) frames.onImage(image);
            } catch (RuntimeException failure) {
                fail("Camera read failed: " + failure.getMessage());
            }
        }, handler);
        try {
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice opened) {
                    if (images != reader) {
                        opened.close();
                        return;
                    }
                    camera = opened;
                    startCapture(opened, reader);
                }

                @Override
                public void onDisconnected(CameraDevice opened) { onError(opened, -1); }

                @Override
                public void onError(CameraDevice opened, int code) {
                    opened.close();
                    if (images == reader) fail("External camera disconnected or failed (" + code + ").");
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private void openRawUsb(Context context) {
        UsbManager usb = context.getSystemService(UsbManager.class);
        if (usb == null) throw new IllegalStateException("Android USB host access is unavailable.");
        UsbDevice kit = null;
        for (UsbDevice candidate : usb.getDeviceList().values()) {
            if (candidate.getVendorId() == Cv10KitReport.VENDOR_ID
                    && candidate.getProductId() == Cv10KitReport.PRODUCT_ID) {
                kit = candidate;
                break;
            }
        }
        if (kit == null) {
            throw new IllegalStateException("No CV10 6DoF locator USB device was found.");
        }
        if (!usb.hasPermission(kit)) {
            throw new IllegalStateException("Android USB permission is required for the locator.");
        }
        UsbDeviceConnection connection = usb.openDevice(kit);
        if (connection == null) {
            throw new IllegalStateException("Android could not open the locator.");
        }
        rawConnection = connection;
        rawClosed = false;
        try {
            int busnum = 1, devaddr = 1;
            String name = kit.getDeviceName();
            if (name != null) {
                String[] parts = name.split("/");
                if (parts.length >= 2) {
                    try {
                        busnum = Integer.parseInt(parts[parts.length - 2]);
                        devaddr = Integer.parseInt(parts[parts.length - 1]);
                    } catch (NumberFormatException invalidName) {
                        // The native library also has a default USBFS root; use its device defaults.
                    }
                }
            }
            // Force-claiming in Java detaches the kernel uvcvideo driver and selects the
            // streaming alternate setting libuvc would otherwise negotiate.
            for (int i = 0; i < kit.getInterfaceCount(); i++) {
                UsbInterface iface = kit.getInterface(i);
                if (iface.getInterfaceClass() == 14) { // USB_CLASS_VIDEO
                    int id = iface.getId();
                    if (id == 0) rawControl = iface;
                    else rawStreaming = iface;
                }
            }
            if (rawControl == null || rawStreaming == null) {
                throw new IllegalStateException("Locator video interfaces not found.");
            }
            if (!connection.claimInterface(rawControl, true)) {
                throw new IllegalStateException("Android could not claim UVC control.");
            }
            if (!connection.claimInterface(rawStreaming, true)) {
                throw new IllegalStateException("Android could not claim UVC streaming.");
            }
            if (!Cv10KitUvc.start(connection.getFileDescriptor(), busnum, devaddr)) {
                throw new IllegalStateException("Android-compatible libuvc could not open the locator.");
            }
            rawStarted = true;
            rawWorker = new Thread(this::readRawUvc, "CV10 raw UVC");
            rawWorker.start();
        } catch (RuntimeException failure) {
            closeRawUsb();
            throw failure;
        }
    }

    private void readRawUvc() {
        byte[] raw = new byte[FRAME_BYTES];
        // libuvc dies silently on USB errors: its transfer thread stops and
        // poll() simply returns false forever. Watchdog: no frame for 2s
        // while open means the stream is dead -> fail into the restart path.
        long lastFrameNs = System.nanoTime();
        try {
            while (!rawClosed && !Thread.currentThread().isInterrupted()) {
                if (!Cv10KitUvc.poll(raw)) {
                    if (System.nanoTime() - lastFrameNs > 2_000_000_000L) {
                        if (!rawClosed) {
                            frames.onFailure("Raw UVC stream timed out (no frames for 2s).");
                        }
                        return;
                    }
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                lastFrameNs = System.nanoTime();
                Cv10KitReport.StereoFrame frame = Cv10KitReport.stereo(
                        ByteBuffer.wrap(raw), Cv10KitReport.FRAME_WIDTH, 1);
                if (frame != null) frames.onStereo(frame);
            }
        } catch (RuntimeException failure) {
            if (!rawClosed) frames.onFailure("Raw UVC camera failed: " + failure.getMessage());
        }
    }

    private void startCapture(CameraDevice opened, ImageReader reader) {
        try {
            CaptureRequest.Builder request = opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(reader.getSurface());
            opened.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (images != reader) {
                                session.close();
                                return;
                            }
                            capture = session;
                            try {
                                session.setRepeatingRequest(request.build(), null, handler);
                            } catch (CameraAccessException | RuntimeException failure) {
                                fail("Camera capture failed: " + failure.getMessage());
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            session.close();
                            if (images == reader) fail("Camera rejected the external Y8 capture session.");
                        }
                    }, handler);
        } catch (CameraAccessException | RuntimeException failure) {
            fail("Camera session failed: " + failure.getMessage());
        }
    }

    private void fail(String message) {
        close();
        frames.onFailure(message);
    }

    @Override
    public void close() {
        closeRawUsb();
        if (capture != null) capture.close();
        if (camera != null) camera.close();
        if (images != null) images.close();
        capture = null;
        camera = null;
        images = null;
    }

    private void closeRawUsb() {
        rawClosed = true;
        Thread thread = rawWorker;
        rawWorker = null;
        if (thread != null) {
            thread.interrupt();
            if (Thread.currentThread() != thread) {
                try {
                    thread.join(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (rawStarted) {
            rawStarted = false;
            Cv10KitUvc.stop();
        }
        UsbDeviceConnection connection = rawConnection;
        rawConnection = null;
        if (connection != null) {
            if (rawStreaming != null) connection.releaseInterface(rawStreaming);
            if (rawControl != null) connection.releaseInterface(rawControl);
            connection.close();
        }
        rawControl = null;
        rawStreaming = null;
    }
}
