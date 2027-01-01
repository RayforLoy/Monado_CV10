// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.hvrg.handpointer.MercuryBridge;
import org.hvrg.handpointer.NativeBridge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Bare-hand tracking for the OpenXR runtime (WP2).
 *
 * Reads the locator calibration over HID interface 2, releases it, then opens
 * the CV10 stereo camera through the root-free UVC reader (same ordering gate
 * as the hand-pointer app) and feeds bright stereo frames into the existing
 * hand-pointer JNI pipeline (MediaPipe + KB4 stereo triangulation).
 *
 * The pipeline reports wrist and index tip in the left camera optical frame.
 * This service transforms them into the HMD-local OpenXR frame using the
 * factory camera-to-body extrinsic (tbc) and publishes the wrist pose plus
 * pinch state. The native driver (cv10_hand.c) uses the wrist only as the ray
 * anchor and the grip/model pose; the aim direction itself is gaze-driven from
 * the 1000 Hz head tracker at the predicted display time (gaze + pinch).
 */
public final class Cv10HandTrackingService extends Service {
    private static final String TAG = "CV10HandService";
    private static final String CHANNEL = "cv10_hand_tracking";
    private static final String STOP = "cv10.hand.STOP";
    private static final int NOTIFICATION = 611;
    // 15 Hz tracking has occasional multi-frame misses; 250 ms blinked the
    // pointer/model on and off, 450 ms keeps the last pose until the hand is
    // really gone.
    private static final long STALE_NS = 450_000_000L;
    private static final String MODEL_ASSET = "cv10-hand/hand_landmarker.task";
    private static final String MODEL_FILE = "hand_landmarker.task";
    private static final long MODEL_BYTES = 7_819_105L;
    // Gate 2 Step 2: native Mercury backend, selected through a global setting
    // (adb shell settings put global hvrg_hand_backend mercury). MediaPipe is
    // the default and remains the fallback path.
    private static final String BACKEND_SETTING = "hvrg_hand_backend";
    // Optional side-view adaptive pinch gate (replay default off). Set with
    // adb shell settings put global hvrg_pinch_side 1 to enable for A/B.
    private static final String PINCH_SIDE_SETTING = "hvrg_pinch_side";
    private static final String BACKEND_MERCURY = "mercury";
    private static final String MERCURY_ASSET_PREFIX = "mercury/";
    private static final String MERCURY_DETECTION_FILE = "grayscale_detection_160x160.onnx";
    private static final long MERCURY_DETECTION_BYTES = 7_299_956L;
    private static final String MERCURY_KEYPOINT_FILE = "grayscale_keypoint_jan18.onnx";
    private static final long MERCURY_KEYPOINT_BYTES = 3_966_382L;
    private static final String CALIB_FILE = "calibration_hid.bin";
    private static final long MAX_PLAUSIBLE_DEVICE_NS = 100_000_000_000_000_000L;

    private static volatile Thread trackingWorker;
    private static volatile String status = "Bare-hand tracking is stopped.";
    private static volatile Sample latest;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Thread worker;

    private static final class Sample {
        final long timeNs;
        final float ox, oy, oz;
        final float qx, qy, qz, qw;
        final boolean pinched;
        final float gapMm;
        final int gestureStable;
        final int gestureRaw;

        Sample(long timeNs, float[] origin, float[] quat, boolean pinched, float gapMm,
                int gestureStable, int gestureRaw) {
            this.timeNs = timeNs;
            this.ox = origin[0];
            this.oy = origin[1];
            this.oz = origin[2];
            this.qx = quat[0];
            this.qy = quat[1];
            this.qz = quat[2];
            this.qw = quat[3];
            this.pinched = pinched;
            this.gapMm = gapMm;
            this.gestureStable = gestureStable;
            this.gestureRaw = gestureRaw;
        }
    }

    /** Fixed left-camera-optical -> HMD-local transform from the factory tbc. */
    private static final class CameraToHmd {
        final double[] quat;  // x, y, z, w
        final double tx, ty, tz;

        CameraToHmd(double[] quat, double tx, double ty, double tz) {
            this.quat = quat;
            this.tx = tx;
            this.ty = ty;
            this.tz = tz;
        }

        static CameraToHmd fromCameras(Cv10KitCalibration.CameraCalibration[] cameras) throws IOException {
            if (cameras.length < 2) throw new IOException("Two locator cameras are required.");
            double[] first = cameras[0].tbc;
            double[] second = cameras[1].tbc;
            if (first.length < 7 || second.length < 7) throw new IOException("Missing camera tbc extrinsic.");
            // Calibration convention (validated against the 22.6 degree per-eye yaw):
            // p_body = R_tbc * p_cam + t_tbc, with body -> HMD = rotation -90 deg about Z:
            // v_hmd = (v_body.y, -v_body.x, v_body.z).
            double s = Math.sqrt(0.5);
            double[] bodyToHmd = {0.0, 0.0, -s, s};
            double[] q = quatMultiply(bodyToHmd,
                    normalize(new double[] {first[0], first[1], first[2], first[3]}));
            double[] p0 = {first[5], -first[4], first[6]};
            double[] p1 = {second[5], -second[4], second[6]};
            // Center the pair on the HMD origin (the eyes sit between the two cameras).
            double mx = 0.5 * (p0[0] + p1[0]);
            double my = 0.5 * (p0[1] + p1[1]);
            double mz = 0.5 * (p0[2] + p1[2]);
            return new CameraToHmd(q, p0[0] - mx, p0[1] - my, p0[2] - mz);
        }

        double[] transformPoint(double x, double y, double z) {
            double[] r = rotate(x, y, z);
            return new double[] {r[0] + tx, r[1] + ty, r[2] + tz};
        }

        double[] rotate(double x, double y, double z) {
            double qx = quat[0], qy = quat[1], qz = quat[2], qw = quat[3];
            double cx = 2.0 * (qy * z - qz * y);
            double cy = 2.0 * (qz * x - qx * z);
            double cz = 2.0 * (qx * y - qy * x);
            return new double[] {
                x + qw * cx + (qy * cz - qz * cy),
                y + qw * cy + (qz * cx - qx * cz),
                z + qw * cz + (qx * cy - qy * cx)
            };
        }
    }

    static boolean available(Context context) {
        try {
            context.getPackageManager().getServiceInfo(new ComponentName(context, Cv10HandTrackingService.class), 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    static boolean trackingRequested() {
        Thread job = trackingWorker;
        return job != null && !job.isInterrupted();
    }

    static boolean busy() { return trackingWorker != null; }

    static String status() { return status; }

    /**
     * Called from cv10_hand.c every 4 ms.
     * out[0..2] aim origin (HMD-local, metres), out[3..6] aim orientation quaternion (x,y,z,w,
     * -Z forward), out[7] pinch, out[8] index-thumb gap in millimetres, out[9] stable gesture id
     * (hand_pointer HandGesture), out[10] raw gesture id.
     * Returns the capture timestamp in System.nanoTime() domain, or 0 when stale.
     */
    static long readAim(float[] out, long[] poseTime) {
        Sample sample = latest;
        long now = System.nanoTime();
        if (!trackingRequested() || sample == null || now - sample.timeNs > STALE_NS) return 0;
        if (out.length < 11) return 0;
        out[0] = sample.ox;
        out[1] = sample.oy;
        out[2] = sample.oz;
        out[3] = sample.qx;
        out[4] = sample.qy;
        out[5] = sample.qz;
        out[6] = sample.qw;
        out[7] = sample.pinched ? 1f : 0f;
        out[8] = sample.gapMm;
        out[9] = sample.gestureStable;
        out[10] = sample.gestureRaw;
        poseTime[0] = sample.timeNs;
        return sample.timeNs;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (worker != null) return START_NOT_STICKY;
        try {
            showNotification();
            if (trackingWorker != null) throw new IOException("Wait for the previous hand session to close.");
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            UsbManager usb = getSystemService(UsbManager.class);
            if (device == null || usb == null || device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID || !usb.hasPermission(device)) {
                throw new IOException("Android USB permission is required for the locator camera.");
            }
            status = "Starting bare-hand tracking…";
            worker = new Thread(() -> runTracking(usb, device), "CV10 hand tracking");
            trackingWorker = worker;
            worker.start();
        } catch (IOException | RuntimeException failure) {
            status = "Bare-hand tracking failed: " + failure.getMessage();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void showNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "CV10 bare-hand tracking",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, Cv10HandTrackingService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("CV10 bare-hand tracking")
                .setContentText("OpenXR bare-hand aim pose is using the stereo camera.")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }

    private String backendName() {
        try {
            String value = Settings.Global.getString(getContentResolver(), BACKEND_SETTING);
            if (value != null && value.trim().equalsIgnoreCase("mercury")) {
                return BACKEND_MERCURY;
            }
        } catch (RuntimeException ignored) {
        }
        return "mediapipe";
    }

    private boolean flagSetting(String key) {
        try {
            String value = Settings.Global.getString(getContentResolver(), key);
            if (value == null) return false;
            String v = value.trim();
            return v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void runTracking(UsbManager usb, UsbDevice device) {
        Thread job = Thread.currentThread();
        Cv10HandUvc camera = null;
        Thread reader = null;
        long handle = 0;
        final String backend = backendName();
        final boolean useMercury = BACKEND_MERCURY.equals(backend);
        final boolean sidePinch = useMercury && flagSetting(PINCH_SIDE_SETTING);
        Log.i(TAG, "hand backend=" + backend + " pinch_side=" + (sidePinch ? 1 : 0));
        try {
            File directory = new File(getFilesDir(), "cv10-hand");
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("Could not create the hand tracking directory.");
            }
            File calibrationFile = new File(directory, CALIB_FILE);
            CameraToHmd extrinsic;
            // HID calibration must be read and released before UVC claims interface 1.
            try (Cv10KitHid hid = Cv10KitHid.open(usb, device)) {
                Cv10KitCalibration.Calibration locator =
                        Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LOCATOR);
                if (locator == null) throw new IOException("The locator did not supply stereo calibration.");
                Cv10KitCalibration.CameraCalibration[] cameras =
                        Cv10KitCalibration.locatorCameras(locator.data);
                extrinsic = CameraToHmd.fromCameras(cameras);
                writeFile(calibrationFile, locator.data);
                Log.i(TAG, String.format(Locale.ROOT,
                        "HID calibration: bytes=%d protocol=%s camera0 tbc=(%.4f, %.4f, %.4f, %.4f | %.4f, %.4f, %.4f)",
                        locator.data.length, locator.protocol(), cameras[0].tbc[0], cameras[0].tbc[1],
                        cameras[0].tbc[2], cameras[0].tbc[3], cameras[0].tbc[4], cameras[0].tbc[5],
                        cameras[0].tbc[6]));
            }
            float baseline = useMercury
                    ? MercuryBridge.nativeValidateCalibration(calibrationFile.getAbsolutePath())
                    : NativeBridge.nativeValidateCalibration(calibrationFile.getAbsolutePath());
            if (!(baseline > 0.10f && baseline < 0.15f)) {
                throw new IOException("Stereo calibration validation failed (" + baseline + ").");
            }
            status = "Loading hand model…";
            Log.i(TAG, String.format(Locale.ROOT,
                    "calibration baseline=%.5f m, camera->HMD t=(%.4f, %.4f, %.4f) backend=%s", baseline,
                    extrinsic.tx, extrinsic.ty, extrinsic.tz, backend));
            if (useMercury) {
                File models = new File(directory, "mercury");
                if (!models.isDirectory() && !models.mkdirs()) {
                    throw new IOException("Could not create the Mercury models directory.");
                }
                File detection = ensureAsset(models, MERCURY_ASSET_PREFIX + MERCURY_DETECTION_FILE,
                        MERCURY_DETECTION_FILE, MERCURY_DETECTION_BYTES);
                File keypoint = ensureAsset(models, MERCURY_ASSET_PREFIX + MERCURY_KEYPOINT_FILE,
                        MERCURY_KEYPOINT_FILE, MERCURY_KEYPOINT_BYTES);
                Log.i(TAG, "Mercury models staged: " + detection.length() + " + " + keypoint.length() + " bytes");
                handle = MercuryBridge.nativeCreate(models.getAbsolutePath(), calibrationFile.getAbsolutePath(),
                        sidePinch);
                if (handle == 0) throw new IOException("Could not create the Mercury hand pipeline.");
            } else {
                File modelFile = ensureModel(directory);
                handle = NativeBridge.nativeCreate(modelFile.getAbsolutePath(), calibrationFile.getAbsolutePath());
                if (handle == 0) throw new IOException("Could not create the hand pipeline.");
            }
            final long pipeline = handle;
            status = "Opening UVC camera…";
            camera = Cv10HandUvc.open(usb, device);
            if (camera == null) throw new IOException("Could not open the CV10 UVC camera.");
            final Cv10HandUvc uvc = camera;

            final Object frameLock = new Object();
            final byte[][] buffers = {
                new byte[Cv10HandUvc.EXPECTED_FRAME],
                new byte[Cv10HandUvc.EXPECTED_FRAME]
            };
            final long[] pendingMeta = new long[2];
            final boolean[] hasFrame = new boolean[1];
            final long[] clock = new long[2];  // lastDeviceNs, offsetNs
            final String[] readerFailure = new String[1];

            reader = new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                try {
                    uvc.run(frame -> {
                        long arrival = System.nanoTime();
                        long deviceNs = readLongLE(frame, Cv10HandUvc.META_OFFSET);
                        if (deviceNs <= 0 || deviceNs > MAX_PLAUSIBLE_DEVICE_NS) deviceNs = arrival;
                        long observed = arrival - deviceNs;
                        long offset = clock[0] == 0 ? observed
                                : Math.min(observed, clock[1] + (deviceNs - clock[0]) / 1000);
                        clock[0] = deviceNs;
                        clock[1] = offset;
                        long mapped = deviceNs + offset;
                        synchronized (frameLock) {
                            System.arraycopy(frame, 0, buffers[0], 0, Cv10HandUvc.EXPECTED_FRAME);
                            pendingMeta[0] = mapped;
                            pendingMeta[1] = deviceNs;
                            hasFrame[0] = true;
                            frameLock.notifyAll();
                        }
                    });
                } catch (RuntimeException failure) {
                    readerFailure[0] = failure.getMessage() == null ? failure.toString() : failure.getMessage();
                    Log.w(TAG, "UVC reader stopped", failure);
                }
            }, "CV10 hand UVC");
            reader.start();
            status = "Tracking bare hand (" + backend + ")…";
            Log.i(TAG, "pipeline created (" + backend + "); waiting for stereo frames");

            float[] out = new float[NativeBridge.OUT_SIZE];
            long frames = 0, trackedFrames = 0, lastLog = 0, lastSampleLog = 0;
            boolean lastPinched = false;
            double[] lastHandQuat = {0.0, 0.0, 0.0, 1.0};
            while (!job.isInterrupted()) {
                if (readerFailure[0] != null) throw new IOException("UVC reader: " + readerFailure[0]);
                long mapped;
                synchronized (frameLock) {
                    while (!hasFrame[0] && !job.isInterrupted()) frameLock.wait(100);
                    if (job.isInterrupted()) break;
                    if (!hasFrame[0]) continue;
                    byte[] swap = buffers[0];
                    buffers[0] = buffers[1];
                    buffers[1] = swap;
                    mapped = pendingMeta[0];
                    hasFrame[0] = false;
                }
                int rc = useMercury
                        ? MercuryBridge.nativeProcess(pipeline, buffers[1], out, mapped)
                        : NativeBridge.nativeProcess(pipeline, buffers[1], out);
                frames++;
                if (rc == 1 && out[NativeBridge.OUT_TRACKED] > 0.5f) {
                    trackedFrames++;
                    final boolean pinched = out[NativeBridge.OUT_PINCHED] > 0.5f;
                    if (pinched != lastPinched) {
                        lastPinched = pinched;
                        Log.i(TAG, String.format(Locale.ROOT, "pinch %s gap=%.1fmm latency=%.0fms",
                                pinched ? "down" : "up", out[NativeBridge.OUT_GAP_MM],
                                (System.nanoTime() - mapped) / 1e6));
                    }
                    double[] origin = extrinsic.transformPoint(
                            out[NativeBridge.OUT_WRIST_X], out[NativeBridge.OUT_WRIST_Y], out[NativeBridge.OUT_WRIST_Z]);
                    double[] tip = extrinsic.transformPoint(
                            out[NativeBridge.OUT_INDEX_X], out[NativeBridge.OUT_INDEX_Y], out[NativeBridge.OUT_INDEX_Z]);
                    double dx = tip[0] - origin[0];
                    double dy = tip[1] - origin[1];
                    double dz = tip[2] - origin[2];
                    double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (length > 0.005) {
                        lastHandQuat = aimQuaternion(new double[] {dx / length, dy / length, dz / length});
                    }
                    int gestureStable = Math.round(out[NativeBridge.OUT_GESTURE_STABLE]);
                    int gestureRaw = Math.round(out[NativeBridge.OUT_GESTURE_RAW]);
                    Sample sample = new Sample(mapped,
                            new float[] {(float) origin[0], (float) origin[1], (float) origin[2]},
                            new float[] {(float) lastHandQuat[0], (float) lastHandQuat[1],
                                    (float) lastHandQuat[2], (float) lastHandQuat[3]},
                            pinched, out[NativeBridge.OUT_GAP_MM], gestureStable, gestureRaw);
                    latest = sample;
                    long now = System.nanoTime();
                    if (now - lastSampleLog >= 2_000_000_000L) {
                        lastSampleLog = now;
                        Log.i(TAG, String.format(Locale.ROOT,
                                "hand tracked: wrist=(%.3f, %.3f, %.3f) pinch=%d gap=%.1fmm palm=%.0fmm gesture=%d raw=%d latency=%.0fms",
                                origin[0], origin[1], origin[2], sample.pinched ? 1 : 0, sample.gapMm,
                                out[NativeBridge.OUT_PALM_LEN_MM], sample.gestureStable, sample.gestureRaw,
                                (now - mapped) / 1e6));
                    }
                }
                long now = System.nanoTime();
                if (now - lastLog >= 5_000_000_000L) {
                    lastLog = now;
                    boolean live = latest != null && now - latest.timeNs <= STALE_NS;
                    status = String.format(Locale.ROOT, "Bare-hand tracking (%s): %d frames, %d tracked%s",
                            backend, frames, trackedFrames, live ? ", aim pose live" : ", waiting for hand");
                    Log.i(TAG, String.format(Locale.ROOT,
                            "stats frames=%d tracked=%d uvc=%d bright=%d dark=%d mismatch=%d "
                                    + "selfCheck=%.0f L=%.0f R=%.0f live=%d",
                            frames, trackedFrames, uvc.frames, uvc.brightFrames, uvc.darkFrames,
                            uvc.mismatches, out[NativeBridge.OUT_SELF_CHECK], out[NativeBridge.OUT_LEFT_MODE],
                            out[NativeBridge.OUT_RIGHT_MODE], live ? 1 : 0));
                }
            }
        } catch (InterruptedException stopped) {
            job.interrupt();
        } catch (IOException | RuntimeException failure) {
            if (!job.isInterrupted()) status = "Bare-hand tracking failed: " + failure.getMessage();
            Log.e(TAG, "Bare-hand tracking failed: " + failure.getMessage(), failure);
        } finally {
            latest = null;
            if (camera != null) camera.stop();
            if (reader != null) {
                reader.interrupt();
                try {
                    reader.join(1000);
                } catch (InterruptedException ignored) {
                }
            }
            if (camera != null) camera.release();
            if (handle != 0) {
                if (useMercury) MercuryBridge.nativeDestroy(handle);
                else NativeBridge.nativeDestroy(handle);
            }
            main.post(() -> {
                if (trackingWorker == job) trackingWorker = null;
                if (worker == job) {
                    worker = null;
                    stopSelf();
                }
            });
        }
    }

    private File ensureModel(File directory) throws IOException {
        return ensureAsset(directory, MODEL_ASSET, MODEL_FILE, MODEL_BYTES);
    }

    private File ensureAsset(File directory, String asset, String name, long expectedBytes) throws IOException {
        File model = new File(directory, name);
        if (model.isFile() && model.length() == expectedBytes) return model;
        File staged = File.createTempFile("cv10-hand-model-", ".tmp", directory);
        try {
            try (InputStream input = getAssets().open(asset);
                    FileOutputStream output = new FileOutputStream(staged)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.getFD().sync();
            }
            if (!staged.renameTo(model)) throw new IOException("Could not store the hand model " + asset);
        } finally {
            staged.delete();
        }
        return model;
    }

    private static void writeFile(File destination, byte[] bytes) throws IOException {
        File staged = File.createTempFile("cv10-hand-calib-", ".tmp", destination.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(staged)) {
                output.write(bytes);
                output.getFD().sync();
            }
            if (!staged.renameTo(destination)) throw new IOException("Could not store the locator calibration.");
        } finally {
            staged.delete();
        }
    }

    private static long readLongLE(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL)
                | ((bytes[offset + 1] & 0xFFL) << 8)
                | ((bytes[offset + 2] & 0xFFL) << 16)
                | ((bytes[offset + 3] & 0xFFL) << 24)
                | ((bytes[offset + 4] & 0xFFL) << 32)
                | ((bytes[offset + 5] & 0xFFL) << 40)
                | ((bytes[offset + 6] & 0xFFL) << 48)
                | ((bytes[offset + 7] & 0xFFL) << 56);
    }

    /** Orientation whose -Z axis points along forward, with +Y as close to up as possible. */
    private static double[] aimQuaternion(double[] forward) {
        double fx = forward[0], fy = forward[1], fz = forward[2];
        double norm = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (norm < 1e-6) return new double[] {0, 0, 0, 1};
        fx /= norm;
        fy /= norm;
        fz /= norm;
        // Device +Z axis is opposite the pointing direction.
        double zx = -fx, zy = -fy, zz = -fz;
        // +X = normalize(up x z), up = (0, 1, 0) => (zz, 0, -zx)
        double xx = zz, xz = -zx;
        double xn = Math.sqrt(xx * xx + xz * xz);
        if (xn < 1e-4) {
            xx = 1.0;
            xz = 0.0;
            xn = 1.0;
        }
        xx /= xn;
        xz /= xn;
        // +Y = z x x
        double yx = zy * xz;
        double yy = zz * xx - zx * xz;
        double yz = -zy * xx;
        double r00 = xx, r01 = yx, r02 = zx;
        double r10 = 0.0, r11 = yy, r12 = zy;
        double r20 = xz, r21 = yz, r22 = zz;
        double trace = r00 + r11 + r22;
        double qx, qy, qz, qw;
        if (trace > 0.0) {
            double s = Math.sqrt(trace + 1.0) * 2.0;
            qw = 0.25 * s;
            qx = (r21 - r12) / s;
            qy = (r02 - r20) / s;
            qz = (r10 - r01) / s;
        } else if (r00 > r11 && r00 > r22) {
            double s = Math.sqrt(1.0 + r00 - r11 - r22) * 2.0;
            qw = (r21 - r12) / s;
            qx = 0.25 * s;
            qy = (r01 + r10) / s;
            qz = (r02 + r20) / s;
        } else if (r11 > r22) {
            double s = Math.sqrt(1.0 + r11 - r00 - r22) * 2.0;
            qw = (r02 - r20) / s;
            qx = (r01 + r10) / s;
            qy = 0.25 * s;
            qz = (r12 + r21) / s;
        } else {
            double s = Math.sqrt(1.0 + r22 - r00 - r11) * 2.0;
            qw = (r10 - r01) / s;
            qx = (r02 + r20) / s;
            qy = (r12 + r21) / s;
            qz = 0.25 * s;
        }
        double qn = Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        if (qn < 1e-9) return new double[] {0, 0, 0, 1};
        return new double[] {qx / qn, qy / qn, qz / qn, qw / qn};
    }

    private static double[] normalize(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n < 1e-9) return new double[] {0, 0, 0, 1};
        return new double[] {q[0] / n, q[1] / n, q[2] / n, q[3] / n};
    }

    private static double[] quatMultiply(double[] a, double[] b) {
        double ax = a[0], ay = a[1], az = a[2], aw = a[3];
        double bx = b[0], by = b[1], bz = b[2], bw = b[3];
        return new double[] {
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw,
            aw * bw - ax * bx - ay * by - az * bz
        };
    }

    @Override
    public void onDestroy() {
        latest = null;
        if (worker != null) {
            worker.interrupt();
            status = "Bare-hand tracking is stopped.";
        }
        super.onDestroy();
    }
}
