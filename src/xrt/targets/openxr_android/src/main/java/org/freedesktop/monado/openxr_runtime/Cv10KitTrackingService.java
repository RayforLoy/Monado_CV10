// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.Manifest;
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
import android.hardware.camera2.CameraAccessException;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;

import dev.parallax.cv10.LocatorVideo;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicReference;

/** User-started camera access for the runtime's optional locator tracking. */
public final class Cv10KitTrackingService extends Service implements Cv10KitCamera.Frames {
    private static final String CHANNEL = "cv10_locator_tracking";
    private static final String STOP = "cv10.locator.STOP";
    static final String EXTRA_OPTICAL = "cv10.locator.EXTRA_OPTICAL";
    static final String EXTRA_CINEMA = "cv10.locator.EXTRA_CINEMA";
    static final String EXTRA_HANDS = "cv10.locator.EXTRA_HANDS";
    private static final int NOTIFICATION = 610;
    private static final long STALE_NS = 250_000_000L;
    private static final long INPUT_TIMEOUT_NS = 5_000_000_000L;
    private static final float STICK_DEADZONE = 0.15f;

    private static volatile Thread trackingWorker;
    private static volatile String status = "OpenXR locator tracking is stopped.";
    private static volatile TimedPose latest;
    private static volatile ParallaxRuntimePose parallax;
    private static volatile HandPointer liveLeftPointer, liveRightPointer;

    /** HOME long-press also recenters both pointer headings (epoch bump). */
    static void recenterPointers() {
        HandPointer left = liveLeftPointer, right = liveRightPointer;
        if (left != null) left.recenter();
        if (right != null) right.recenter();
    }
    private static volatile HandInput leftInput, rightInput;
    private static volatile TimedPose leftPose, rightPose;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicReference<Cv10KitReport.StereoFrame> stereo = new AtomicReference<>();
    private Cv10KitCamera camera;
    private Thread worker;
    private volatile String cameraFailure;

    private static final class TimedPose {
        final long timeNs;
        final Cv10KitReport.HmdPose pose;

        TimedPose(long timeNs, Cv10KitReport.HmdPose pose) {
            this.timeNs = timeNs;
            this.pose = pose;
        }
    }

    private static final class HandInput {
        final long arrivalNs;
        final Cv10KitReport.Hand data;
        final HandPointer.Sample pointer;

        HandInput(long arrivalNs, Cv10KitReport.Hand data, HandPointer.Sample pointer) {
            this.pointer = pointer;
            this.arrivalNs = arrivalNs;
            this.data = data;
        }
    }

    static boolean available(Context context) {
        try {
            context.getPackageManager().getServiceInfo(new ComponentName(context, Cv10KitTrackingService.class), 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    // The OpenXR service and this service both use the application process.
    static boolean trackingRequested() {
        Thread job = trackingWorker;
        return job != null && !job.isInterrupted();
    }

    static boolean busy() { return trackingWorker != null; }

    static boolean cinemaRequested() {
        ParallaxRuntimePose visual = parallax;
        return trackingRequested() && visual != null && visual.cinema();
    }

    static boolean kitConnected(Context context) {
        UsbManager usb = context.getSystemService(UsbManager.class);
        if (usb == null) return false;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() == Cv10KitReport.VENDOR_ID
                    && device.getProductId() == Cv10KitReport.PRODUCT_ID) return true;
        }
        return false;
    }

    private static long lastUsbPermRequestNs;

    /**
     * Ask the system for access to the 6DoF kit. Android revokes USB device
     * permissions when the APK is reinstalled; without it the kit is
     * indistinguishable from absent. Rate-limited against dialog spam.
     */
    private static void requestUsbPermission(Context context, UsbManager usb, UsbDevice device) {
        long now = System.nanoTime();
        if (lastUsbPermRequestNs != 0L && now - lastUsbPermRequestNs < 10_000_000_000L) return;
        lastUsbPermRequestNs = now;
        try {
            Intent callback = new Intent(context.getPackageName() + ".KIT_USB_PERMISSION")
                    .setPackage(context.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(context, 0, callback,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            usb.requestPermission(device, pending);
            Log.i("CV10_6DOF_PROBE", "usb permission requested vid=" + device.getVendorId()
                    + " pid=" + device.getProductId());
        } catch (Throwable t) {
            Log.i("CV10_6DOF_PROBE", "usb permission request failed: " + t);
        }
    }

    /**
     * Seamless-connect entry used by the home activity, the application start
     * hook and the USB receiver: when the kit is attached, start spatial
     * optical tracking. A missing USB permission triggers the system dialog
     * instead of silently staying without controllers. No-op when a worker
     * is already running.
     */
    static void autoStart(Context context) {
        if (context == null || trackingRequested()) return;
        // Both hands pinned away from the kit controllers: seamless 6DoF
        // head tracking only runs when the user opted in to tracking
        // without controllers. The opt-in path also skips the optical
        // hand template, which needs physical hand controllers.
        boolean kitExcluded = Cv10ControllerRoles.kitControllersExcluded(context);
        if (kitExcluded && !Cv10ControllerRoles.sixDofWithoutControllers(context)) {
            Log.i("CV10_6DOF_PROBE", "autoStart skipped: kit controllers excluded by settings");
            return;
        }
        boolean useOemHandSdk = !kitExcluded && Cv10KitHands.configured(context);
        if (!kitExcluded && !useOemHandSdk) {
            Log.e("CV10_6DOF_PROBE", "OEM HandSDK is unavailable; check the bundled SNPE model and HIAI adapter");
        }
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID) continue;
            if (!usb.hasPermission(device)) {
                requestUsbPermission(context, usb, device);
                return;
            }
            try {
                Log.i("CV10_6DOF_PROBE", "autoStart requesting spatial optical worker");
                context.startForegroundService(new Intent(context, Cv10KitTrackingService.class)
                        .putExtra(UsbManager.EXTRA_DEVICE, device)
                        .putExtra(EXTRA_OPTICAL, !kitExcluded)
                        .putExtra(EXTRA_CINEMA, false)
                        .putExtra(EXTRA_HANDS, useOemHandSdk));
            } catch (RuntimeException failure) {
                Log.i("Cv10KitAutoStart", "autoStart failed: " + failure.getMessage());
            }
            return;
        }
    }

    /**
     * Capability probe called reflectively by the native side at OpenXR
     * session start: camera permission granted and the kit attached with USB
     * permission (requested when missing). Starts the spatial optical worker
     * so a session opened without the UI button still receives 6DoF data.
     */
    static boolean sixDofCapable(Context context) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            Log.i("CV10_6DOF_PROBE", "camera=false: CAMERA permission not granted");
            return false;
        }
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return false;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID) continue;
            if (!usb.hasPermission(device)) {
                requestUsbPermission(context, usb, device);
                return false;
            }
            if (!trackingRequested() && Cv10ControllerRoles.kitControllersExcluded(context)
                    && !Cv10ControllerRoles.sixDofWithoutControllers(context)) {
                Log.i("CV10_6DOF_PROBE", "kit controllers excluded and 6DoF-without-controllers is off");
                return false;
            }
            if (!trackingRequested()) autoStart(context);
            return true;
        }
        return false;
    }

    static String status() {
        if (!trackingRequested()) return status;
        long now = System.nanoTime();
        return status + (parallax == null ? "" : "\n" + ParallaxVisualProbe.handStatus(now)) + "\n定位器 HID：左手 " + (fresh(leftInput, now) ? "收到数据" : "等待数据")
                + "　右手 " + (fresh(rightInput, now) ? "收到数据" : "等待数据");
    }

    static float fallbackEyeHeight() {
        ParallaxRuntimePose visual = parallax;
        return visual == null ? ParallaxRuntimePose.DEFAULT_EYE_HEIGHT_M : visual.eyeHeight();
    }

    private static boolean fresh(TimedPose sample, long now) {
        return sample != null && sample.timeNs <= now && now - sample.timeNs <= STALE_NS;
    }

    private static boolean fresh(HandInput sample, long now) {
        return sample != null && now - sample.arrivalNs <= STALE_NS;
    }

    static long readPose(float[] out) {
        if (!trackingRequested()) return 0;
        ParallaxRuntimePose visual = parallax;
        long visualNs = visual != null ? visual.read(out, System.nanoTime()) : 0;
        // Stock SLAM head pose (probe thread): while it is flowing it is the
        // exclusive head source for this session. Alternating between the
        // SLAM and software-visual frames made the whole view jump.
        long slamNs = ParallaxVisualProbe.slamPoseNs;
        var slam = ParallaxVisualProbe.slamPose;
        if (slam != null && slamNs > 0
                && System.nanoTime() - slamNs <= 1_000_000_000L) {
            out[0] = slam.x;
            // Stock SLAM poses are relative displacements; lift by eye height
            // like the software visual path does.
            out[1] = slam.y + ParallaxRuntimePose.DEFAULT_EYE_HEIGHT_M;
            out[2] = slam.z;
            out[3] = slam.qx;
            out[4] = slam.qy;
            out[5] = slam.qz;
            out[6] = slam.qw;
            float[] ang = ParallaxVisualProbe.slamAngVel;
            float[] lin = ParallaxVisualProbe.slamLinVel;
            if (out.length >= 13) {
                out[7] = ang[0]; out[8] = ang[1]; out[9] = ang[2];
                out[10] = lin[0]; out[11] = lin[1]; out[12] = lin[2];
            } else {
                for (int i = 7; i < out.length; i++) out[i] = 0;
            }
            return slamNs;
        }
        if (visualNs != 0) return visualNs;
        TimedPose sample = latest;
        if (!fresh(sample, System.nanoTime())) return 0;
        Cv10KitReport.HmdPose pose = sample.pose;
        out[0] = pose.x;
        out[1] = pose.y;
        out[2] = pose.z;
        out[3] = pose.qx;
        out[4] = pose.qy;
        out[5] = pose.qz;
        out[6] = pose.qw;
        return sample.timeNs;
    }

    static long readHand(boolean right, float[] out, long[] poseTimestamp) {
        HandInput input = right ? rightInput : leftInput;
        long now = System.nanoTime();
        if (!trackingRequested() || !fresh(input, now)) return 0;
        TimedPose sample = right ? rightPose : leftPose;
        boolean tracked = fresh(sample, now);
        out[4] = tracked ? 1 : 0;
        poseTimestamp[0] = tracked ? sample.timeNs : 0;
        out[5] = (input.data.buttons & Cv10KitReport.Hand.CONFIRM) != 0 || input.data.trigger > 0 ? 1 : 0;
        out[6] = (input.data.buttons & Cv10KitReport.Hand.BACK) != 0 ? 1 : 0;
        if (out.length >= 17) {
            out[10] = Math.max(0, Math.min(1, input.data.trigger / 100));
            out[11] = Math.max(0, Math.min(1, input.data.grip / 100));
            float x = 2 * input.data.stickX - 1;
            float y = 2 * input.data.stickY - 1;
            float radius = (float) Math.hypot(x, y);
            float weight = radius <= STICK_DEADZONE ? 0 : (Math.min(1, radius) - STICK_DEADZONE)
                    / ((1 - STICK_DEADZONE) * radius);
            out[12] = weight * x;
            out[13] = weight * y;
            out[14] = (input.data.buttons & Cv10KitReport.Hand.STICK_CLICK) != 0 ? 1 : 0;
            out[15] = HomeGesture.update(right, (input.data.buttons & Cv10KitReport.Hand.HOME) != 0, now) ? 1 : 0;
            out[16] = (input.data.buttons & Cv10KitReport.Hand.CONFIRM) != 0 ? 1 : 0;
        }
        if (poseTimestamp.length > 1) {
            poseTimestamp[1] = input.pointer != null && out.length >= 20 ? ParallaxVisualProbe.ring(right, now, out) : 0;
        }
        if (input.pointer != null) {
            var q = input.pointer.orientation();
            out[0] = (float) q.x();
            out[1] = (float) q.y();
            out[2] = (float) q.z();
            out[3] = (float) q.w();
            out[4] = 2; // IMU aiming with optional optical position in slots 17..19.
            out[7] = input.pointer.epoch();
            out[8] = HandHeight.meters(); // Slot 8 is free only in pointer reports (type 2).
            poseTimestamp[0] = input.arrivalNs;
        } else if (tracked) {
            Cv10KitReport.HmdPose pose = sample.pose;
            out[0] = pose.qx;
            out[1] = pose.qy;
            out[2] = pose.qz;
            out[3] = pose.qw;
            out[7] = pose.x;
            out[8] = pose.y;
            out[9] = pose.z;
        }
        return input.arrivalNs;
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
        HandHeight.load(this);
        try {
            showNotification();
            if (trackingWorker != null) throw new IOException("Wait for the previous locator session to close.");
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            UsbManager usb = getSystemService(UsbManager.class);
            if (device == null || usb == null || device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID || !usb.hasPermission(device)) {
                throw new IOException("Android USB permission is required for the locator.");
            }
            status = "Starting OpenXR locator tracking…";
            boolean hands = intent.getBooleanExtra(EXTRA_HANDS, false);
            // Use the same nominal eye height as the CV10 3DoF presentation path.
            float eyeHeight = getSharedPreferences("cv10_simulation", MODE_PRIVATE)
                    .getFloat("height", ParallaxRuntimePose.DEFAULT_EYE_HEIGHT_M);
            boolean optical = intent.getBooleanExtra(EXTRA_OPTICAL, false);
            boolean cinema = intent.getBooleanExtra(EXTRA_CINEMA, false);
            parallax = (!hands || optical) ? new ParallaxRuntimePose(eyeHeight, optical, cinema) : null;
            worker = new Thread(() -> runTracking(usb, device, hands, optical), "CV10 locator tracking");
            trackingWorker = worker;
            worker.start();
        } catch (IOException | RuntimeException failure) {
            status = "OpenXR locator tracking failed: " + failure.getMessage();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void showNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "CV10 6DoF locator",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, Cv10KitTrackingService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("CV10 6DoF locator")
                .setContentText("OpenXR head tracking is using the external camera.")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }

    private void runTracking(UsbManager usb, UsbDevice device, boolean useHands, boolean optical) {
        Thread job = Thread.currentThread();
        try {
            if (!useHands || optical) {
                var visual = parallax;
                status = useHands ? "原厂手柄模型 · 正在启动 SNPE 与 USB 双目…"
                        : visual.cinema() ? "观影模式 · 正在连接双手柄定位器…"
                        : "Parallax is preparing a stereo reference. Look straight at a bright, textured scene.";
                var left = useHands ? null : new HandPointer(false);
                var right = useHands ? null : new HandPointer(true);
                liveLeftPointer = left;
                liveRightPointer = right;
                ParallaxVisualProbe.runRuntime(usb, device,
                        (seconds, frames, clock) -> LocatorVideo.stream(usb, device, frames, clock),
                        report -> status = report, visual, (report, arrival) -> {
                            leftInput = handInput(report, false, arrival, leftInput, left);
                            rightInput = handInput(report, true, arrival, rightInput, right);
                        }, optical ? ledTemplate() : null, this, useHands);
                return;
            }
            runHuaweiTracking(job, usb, device, useHands);
        } catch (InterruptedException stopped) {
            job.interrupt();
        } catch (IOException | RuntimeException | LinkageError failure) {
            if (!job.isInterrupted()) status = "OpenXR locator tracking failed: " + failure.getMessage();
        } finally {
            parallax = null;
            liveLeftPointer = null;
            liveRightPointer = null;
            latest = null;
            clearHands();
            main.post(() -> {
                if (trackingWorker == job) {
                    trackingWorker = null;
                }
                if (worker == job) {
                    worker = null;
                    closeCamera();
                    stopSelf();
                }
            });
        }
    }

    private byte[] ledTemplate() throws IOException {
        try (var stream = getAssets().open("cv10-kit-sdk/hand-config.bin");
             var result = new java.io.ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            for (int n; (n = stream.read(chunk)) != -1;) result.write(chunk, 0, n);
            return result.toByteArray();
        }
    }

    private void runHuaweiTracking(Thread job, UsbManager usb, UsbDevice device, boolean useHands)
            throws IOException, InterruptedException {
        try (Cv10KitHid hid = Cv10KitHid.open(usb, device)) {
            Cv10KitCalibration.Calibration locator = Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LOCATOR);
            if (locator == null) throw new IOException("The locator did not supply SLAM calibration.");
            Cv10KitCalibration.CameraCalibration[] cameras = Cv10KitCalibration.locatorCameras(locator.data);
            Cv10KitCalibration.ImuCalibration imu = Cv10KitCalibration.locatorImu(locator.data);
            byte[] parameters = Cv10KitSlamParameters.encode(cameras, imu);
            byte[] handsParameters = null;
            if (useHands) {
                Cv10KitCalibration.HandCalibration left = readHandCalibration(hid, Cv10KitCalibration.Component.LEFT);
                Cv10KitCalibration.HandCalibration right = readHandCalibration(hid, Cv10KitCalibration.Component.RIGHT);
                handsParameters = Cv10KitHandParameters.encode(Cv10KitHands.template(this), parameters,
                        cameras[0], imu, left, right);
            }
            try (Cv10KitSlam slam = new Cv10KitSlam(this, parameters)) {
                try (Cv10KitHands hands = useHands ? new Cv10KitHands(this, handsParameters) : null) {
                    status = hands == null ? "Starting external Y8 camera for OpenXR head tracking…"
                            : "Hand tracker loaded. Starting external Y8 camera…";
                    main.post(() -> startCamera(job));
                    track(hid, slam, hands);
                }
            }
        }
    }

    private static Cv10KitCalibration.HandCalibration readHandCalibration(Cv10KitHid hid,
            Cv10KitCalibration.Component side) throws IOException, InterruptedException {
        Cv10KitCalibration.Calibration data = Cv10KitCalibration.read(hid, side);
        if (data == null) throw new IOException("Calibration unavailable for the " + side.filename + " controller.");
        return Cv10KitCalibration.hand(data.data);
    }

    private void track(Cv10KitHid hid, Cv10KitSlam slam, Cv10KitHands hands) throws IOException {
        long lastHidArrival = System.nanoTime(), lastStereoArrival = lastHidArrival;
        long lastImu = 0, lastStereo = 0, offset = 0, lastPoseTime = 0;
        long handFrameTime = 0;
        byte[] poseBuffer = new byte[Cv10KitReport.HeadPose.BYTES];
        ByteBuffer handOutput = hands == null ? null
                : ByteBuffer.allocate(2 * Cv10KitReport.HAND_POSE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        Cv10KitReport.StereoFrame frame = null;
        Cv10KitReport.StereoFrame handPending = null;
        while (!Thread.currentThread().isInterrupted()) {
            if (cameraFailure != null) throw new IOException(cameraFailure);
            byte[] report = hid.read(50);
            long arrival = System.nanoTime();
            if (hands != null && report != null) {
                leftInput = updateHand(hands, report, false, arrival, leftInput);
                rightInput = updateHand(hands, report, true, arrival, rightInput);
            }
            Cv10KitReport.Head head = report == null ? null : Cv10KitReport.head(report);
            if (head != null && head.deviceNs > lastImu) {
                long observed = arrival - head.deviceNs;
                offset = lastImu == 0 ? observed : Math.min(observed, offset + (head.deviceNs - lastImu) / 1000);
                slam.push(head);
                lastImu = head.deviceNs;
                lastHidArrival = arrival;
            } else if (head != null && lastImu - head.deviceNs > STALE_NS) {
                throw new IOException("Locator IMU clock restarted. Start locator tracking again.");
            }
            if (arrival - lastHidArrival > INPUT_TIMEOUT_NS || arrival - lastStereoArrival > INPUT_TIMEOUT_NS) {
                throw new IOException("Timed out waiting for synchronized locator HID and external Y8 frames.");
            }
            if (frame == null) frame = stereo.getAndSet(null);
            if (frame == null || frame.frame.deviceNs > lastImu) continue;
            if (frame.frame.deviceNs > lastStereo) {
                slam.push(frame);
                lastStereo = frame.frame.deviceNs;
                lastStereoArrival = arrival;
                if (hands != null) {
                    if (handFrameTime != 0 && readHandFrame(hands, handOutput, handFrameTime, offset)) {
                        handFrameTime = 0;
                    }
                    // The head worker computes asynchronously. Use the previous image at its own timestamp.
                    if (handPending != null && hands.push(handPending)) handFrameTime = handPending.frame.deviceNs;
                    handPending = frame;
                }
                Cv10KitReport.HeadPose headPose = slam.readPose(poseBuffer);
                if (headPose != null) {
                    long mapped = (long) (headPose.deviceSeconds * 1e9) + offset;
                    if (mapped > lastPoseTime && mapped <= arrival && arrival - mapped <= STALE_NS) {
                        latest = new TimedPose(mapped, headPose.toHmd());
                        lastPoseTime = mapped;
                    }
                }
                status = fresh(latest, arrival)
                        ? "OpenXR locator tracking has a head pose." : "Receiving HID and Y8 · waiting for a head pose.";
                if (hands != null) status += "\nOptical hands · left " + (fresh(leftPose, arrival) ? "tracked" : "waiting")
                        + " · right " + (fresh(rightPose, arrival) ? "tracked" : "waiting");
            }
            frame = null;
        }
    }

    private static HandInput updateHand(Cv10KitHands hands, byte[] report, boolean right, long arrival,
            HandInput previous) throws IOException {
        HandInput sample = handInput(report, right, arrival, previous, null);
        if (sample != previous) hands.push(sample.data, right);
        return sample;
    }

    private static HandInput handInput(byte[] report, boolean right, long arrival, HandInput previous, HandPointer pointer) {
        Cv10KitReport.Hand current = Cv10KitReport.hand(report, right);
        if (current == null || previous != null && current.deviceNs == previous.data.deviceNs) return previous;
        // The u32 clock can roll over or reset if a controller reconnects.
        if (previous == null || current.deviceNs > previous.data.deviceNs || arrival - previous.arrivalNs > STALE_NS) {
            return new HandInput(arrival, current, pointer == null ? null : pointer.update(current));
        }
        return previous;
    }

    static boolean readHandFrame(Cv10KitHands hands, ByteBuffer output, long deviceNs, long offset) {
        if (hands.poses(deviceNs, output.array()) != 0) return false;
        for (int entry = 0; entry < 2; entry++) {
            int at = entry * Cv10KitReport.HAND_POSE_BYTES;
            boolean right = output.get(at) == '1';
            if (!right && output.get(at) != '0') continue;
            Cv10KitReport.HmdPose pose = Cv10KitReport.handPose(output, at, right);
            TimedPose sample = pose == null ? null : new TimedPose(deviceNs + offset, pose);
            if (right) rightPose = sample;
            else leftPose = sample;
        }
        return true;
    }

    private static void clearHands() {
        leftInput = null;
        rightInput = null;
        leftPose = null;
        rightPose = null;
    }

    private void startCamera(Thread job) {
        if (worker != job || job.isInterrupted()) return;
        camera = new Cv10KitCamera(main, this);
        try {
            camera.open(this);
        } catch (CameraAccessException | RuntimeException failure) {
            onFailure(failure.getMessage());
        }
    }

    @Override
    public void onImage(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        Cv10KitReport.StereoFrame frame =
                Cv10KitReport.stereo(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride());
        if (frame != null) stereo.set(frame);
    }

    @Override
    public void onFailure(String message) { cameraFailure = message == null ? "External Y8 camera failed." : message; }

    private void closeCamera() {
        if (camera != null) camera.close();
        camera = null;
        stereo.set(null);
    }

    @Override
    public void onDestroy() {
        latest = null;
        clearHands();
        if (worker != null) {
            worker.interrupt();
            status = "OpenXR locator tracking is stopped.";
        }
        closeCamera();
        super.onDestroy();
    }
}
