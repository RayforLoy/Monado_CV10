package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;

import org.opencv.android.OpenCVLoader;
import org.opencv.core.Core;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;
import java.util.function.LongPredicate;

/** Runs the same visual estimator on a saved recording or on the USB stereo stream. */
public final class ParallaxVisualProbe {
    private static final int PARAMETER_BYTES = 0x840;
    private static final int IMAGE_BYTES = Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT;
    private static final int LIVE_KEYFRAME_FRAMES = 15;
    private static final int MIN_LIVE_LANDMARKS = 24;
    private static final int REPLAY_KEYFRAME_FRAMES = 54;
    private static final int LIVE_SECONDS = 15;
    private static final long STREAM_TIMEOUT_NS = 5_000_000_000L;
    private static final int PXL1 = 0x50584c31;
    // Generous sync windows: under Wolvic load the video callback routinely
    // trails IMU by hundreds of ms; the narrow windows rejected most long
    // frames, starving both odometry and the native SLAM feed (~4 fps).
    private static final long MAX_CAMERA_LAG_NS = 1_000_000_000L;
    private static final long MAX_CAMERA_LEAD_NS = 250_000_000L;

    private ParallaxVisualProbe() {}

    private static volatile OpticalHands optical;
    /** Latest stock-SLAM head pose (HMD frame), published by the probe thread. */
    static volatile Cv10KitReport.HmdPose slamPose;
    static volatile long slamPoseNs;
    /** SLAM pose velocities (angular rad/s, linear m/s) for display prediction. */
    static volatile float[] slamAngVel = {0, 0, 0};
    static volatile float[] slamLinVel = {0, 0, 0};
    static String handStatus(long now) {
        OpticalHands hands = optical;
        return hands == null ? "双手柄 3DoF · 模拟位置" : hands.status(now);
    }
    static long ring(boolean right, long now, float[] out) {
        OpticalHands hands = optical;
        return hands == null ? 0 : hands.read(right, now, out);
    }

    private record Frame(long time, byte[] left, byte[] right) {}
    @FunctionalInterface
    public interface VideoInput {
        void capture(int seconds, Consumer<byte[]> frames, LongPredicate validClock) throws IOException;
    }
    public record Result(int received, int dropped, int processed, int solved, int keyframe,
                         int landmarks, int imuSamples, double medianMs, double p95Ms, String csv,
                         int gyroSamples, int compared, double gyroErrorP95, double holdErrorP95,
                         String gyroCsv, String comparisonCsv) {}

    public static Result replay(Path recording) throws IOException, InterruptedException {
        initialize();
        try (var candidates = new Recording(recording);
             var estimator = new StereoOdometry(candidates.parameters);
             var input = new Recording(recording)) {
            for (int index = 0; index < REPLAY_KEYFRAME_FRAMES; index++) {
                checkInterrupted();
                var frame = candidates.read();
                if (frame == null) break;
                consider(estimator, frame, index);
            }
            ensureLandmarks(estimator);
            var gyro = new GyroTrace(input.parameters);
            var trace = new Trace(gyro);
            int[] imuCount = {0};
            ImuReader motion = (time, gx, gy, gz) -> {
                gyro.imu(time, gx, gy, gz);
                imuCount[0]++;
            };
            int index = 0;
            for (Frame frame; (frame = input.read(motion)) != null; index++) {
                checkInterrupted();
                trace.log(estimator, frame);
            }
            return trace.result(estimator, index, 0, imuCount[0]);
        }
    }

    public static Result live(UsbManager usb, UsbDevice device, VideoInput video,
                              Runnable ready)
            throws IOException, InterruptedException {
        return live(usb, device, video, ready, null, null, null, null, null, false);
    }

    static void runRuntime(UsbManager usb, UsbDevice device, VideoInput video, Consumer<String> progress,
                           ParallaxRuntimePose runtime, ObjLongConsumer<byte[]> inputs, byte[] template,
                           Context context, boolean useOriginalHands)
            throws IOException, InterruptedException {
        live(usb, device, video, () -> {}, runtime, progress, inputs, template, context, useOriginalHands);
    }

    private static Result live(UsbManager usb, UsbDevice device, VideoInput video, Runnable ready,
                               ParallaxRuntimePose runtime, Consumer<String> progress, ObjLongConsumer<byte[]> inputs, byte[] template,
                               Context context, boolean useOriginalHands)
            throws IOException, InterruptedException {
        boolean cinema = runtime != null && runtime.cinema();
        if (!cinema) initialize();
        try (var hid = Cv10KitHid.open(usb, device)) {
            var calibration = Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LOCATOR);
            if (calibration == null) throw new IOException("读不到定位器标定。");
            byte[] parameters = cinema ? null : Cv10KitSlamParameters.encode(Cv10KitCalibration.locatorCameras(calibration.data),
                    Cv10KitCalibration.locatorImu(calibration.data));
            byte[] handParameters = null;
            if (useOriginalHands) {
                if (context == null || template == null || parameters == null) {
                    throw new IOException("The original HandSDK needs the kit calibration and USB stereo mode.");
                }
                var leftData = Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LEFT);
                var rightData = Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.RIGHT);
                if (leftData == null || rightData == null) throw new IOException("Hand controller calibration is unavailable.");
                handParameters = Cv10KitHandParameters.encode(template, parameters,
                        Cv10KitCalibration.locatorCameras(calibration.data)[0],
                        Cv10KitCalibration.locatorImu(calibration.data),
                        Cv10KitCalibration.hand(leftData.data), Cv10KitCalibration.hand(rightData.data));
            }
            // Native SLAM probe: feed the same IMU + long-exposure frames to the
            // stock arm64 module and log whether it yields poses on this host.
            final LinkedBlockingQueue<Object> slamQueue = context != null && !cinema
                    ? new LinkedBlockingQueue<>(1024) : null;
            Thread slamThread = null;
            if (slamQueue != null) {
                byte[] slamParams = parameters;
                slamThread = new Thread(() -> runSlamProbe(context, slamParams, slamQueue, runtime), "CV10 native SLAM");
                slamThread.start();
            }
            final Cv10KitHands handsSdk = useOriginalHands ? new Cv10KitHands(context, handParameters) : null;
            var imuCount = new AtomicInteger();
            var imuTime = new AtomicLong();
            var gyro = cinema ? null : new GyroTrace(parameters, runtime == null ? null : runtime::publish);
            var imuArrival = new AtomicLong(System.nanoTime());
            var sensor = Executors.newSingleThreadExecutor();
            var motion = sensor.submit(() -> {
                long lastTime = 0;
                while (!Thread.currentThread().isInterrupted()) {
                    byte[] report = hid.read(50);
                    long arrival = System.nanoTime();
                    if (report == null) continue;
                    if (inputs != null) inputs.accept(report, arrival);
                    if (handsSdk != null) {
                        Cv10KitReport.Hand leftHand = Cv10KitReport.hand(report, false);
                        Cv10KitReport.Hand rightHand = Cv10KitReport.hand(report, true);
                        if (leftHand != null) handsSdk.push(leftHand, false);
                        if (rightHand != null) handsSdk.push(rightHand, true);
                    }
                    var imu = Cv10KitReport.head(report);
                    if (imu == null) continue;
                    if (imu.deviceNs < lastTime - MAX_CAMERA_LAG_NS) {
                        throw new IOException("定位器时钟重启，请重新开始本次定位。");
                    }
                    if (imu.deviceNs > lastTime) {
                        lastTime = imu.deviceNs;
                        imuTime.set(lastTime);
                        imuArrival.set(arrival);
                        imuCount.incrementAndGet();
                        if (runtime != null) runtime.observe(lastTime, arrival);
                        if (template != null && runtime != null) {
                            runtime.gravity(imu.ay,-imu.ax,imu.az,
                                    imu.gx*imu.gx + imu.gy*imu.gy + imu.gz*imu.gz);
                            PlaneSetup.motion(imu,arrival);
                        }
                        if (gyro != null) gyro.imu(imu.deviceNs, imu.gx, imu.gy, imu.gz);
                        if (slamQueue != null && !slamQueue.offer(imu)) { slamQueue.poll(); slamQueue.offer(imu); }
                    }
                }
                return null;
            });
            try (handsSdk;
                 var hands = template == null || useOriginalHands ? null : new OpticalHands(calibration.data, template)) {
                if (hands != null) hands.runtime = runtime;
                if (runtime != null) optical = hands;
                if (hands != null) PlaneSetup.connect(runtime,hands,calibration.data,template);
                return track(parameters, video, motion, imuCount, imuTime, imuArrival, gyro, ready, runtime, progress,
                        hands, handsSdk, slamQueue);
            } finally {
                if (template != null) PlaneSetup.disconnect(runtime);
                if (runtime != null) optical = null;
                if (slamThread != null) {
                    slamThread.interrupt();
                    try { slamThread.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                sensor.shutdownNow();
                sensor.awaitTermination(1, TimeUnit.SECONDS);
            }
        }
    }

    private static Result track(byte[] parameters, VideoInput video, Future<?> motion,
                                AtomicInteger imuCount, AtomicLong imuTime, AtomicLong imuArrival, GyroTrace gyro,
                                Runnable ready, ParallaxRuntimePose runtime, Consumer<String> progress, OpticalHands hands,
                                Cv10KitHands handsSdk,
                                LinkedBlockingQueue<Object> slamQueue)
            throws IOException, InterruptedException {
        int seconds = runtime == null ? LIVE_SECONDS : 0;
        var pending = new ArrayBlockingQueue<Frame>(2);
        var received = new AtomicInteger();
        var dropped = new AtomicInteger();
        var handSdkError = new AtomicReference<String>();
        var camera = Executors.newSingleThreadExecutor();
        boolean cinema = runtime != null && runtime.cinema();
        try (var odometry = cinema ? null : new StereoOdometry(parameters)) {
            if ((hands != null || handsSdk != null) && odometry != null) odometry.useBackgroundOnly();
            final Cv10KitReport.StereoFrame[] pendingHandFrame = {null};
            final long[] handFrameTime = {0};
            final java.nio.ByteBuffer handOutput = handsSdk == null ? null
                    : java.nio.ByteBuffer.allocate(2 * Cv10KitReport.HAND_POSE_BYTES)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            var capture = camera.submit(() -> {
                video.capture(seconds, bytes -> {
                    var buffer = ByteBuffer.wrap(bytes);
                    var stereo = hands == null && handsSdk == null ? Cv10KitReport.trackingFrame(buffer)
                            : Cv10KitReport.stereo(buffer, Cv10KitReport.FRAME_WIDTH, 1);
                    if (stereo == null) return;
                    if (handsSdk != null) {
                        try {
                            // The original HandSDK consumes both exposure types. Delay one frame
                            // so the shared native SLAM session can answer the image timestamp.
                            if (pendingHandFrame[0] != null && handsSdk.push(pendingHandFrame[0])) {
                                handFrameTime[0] = pendingHandFrame[0].frame.deviceNs;
                                pendingHandFrame[0] = null;
                            }
                            if (handFrameTime[0] != 0) {
                                long offset = imuTime.get() == 0 ? 0 : imuArrival.get() - imuTime.get();
                                if (Cv10KitTrackingService.readHandFrame(handsSdk, handOutput,
                                        handFrameTime[0], offset)) handFrameTime[0] = 0;
                            }
                            pendingHandFrame[0] = stereo;
                        } catch (IOException failure) {
                            handSdkError.compareAndSet(null, failure.getMessage());
                        }
                    }
                    if (stereo.frame.frameMarker != 0) {
                        // Stamp hand frames by host receipt time, not mapped
                        // exposure time: under load the widened sync window
                        // accepts device timestamps up to ~1s old, which the
                        // optical 250ms freshness gate then silently drops.
                        // The single-threaded optical worker processes in
                        // arrival order, so receipt times stay monotonic.
                        if (hands != null) {
                            hands.submit(stereo, System.nanoTime());
                        }
                        return;
                    }
                    if (slamQueue != null && !slamQueue.offer(stereo)) { slamQueue.poll(); slamQueue.offer(stereo); }
                    var frame = new Frame(stereo.frame.deviceNs, stereo.camera0, stereo.camera1);
                    received.incrementAndGet();
                    if (!pending.offer(frame)) {
                        if (pending.poll() != null) dropped.incrementAndGet();
                        pending.add(frame);
                    }
                }, timestamp -> {
                    long imu = imuTime.get();
                    return imu != 0 && timestamp >= imu - MAX_CAMERA_LAG_NS
                            && timestamp <= imu + MAX_CAMERA_LEAD_NS;
                });
                return null;
            });
            try {
                var trace = seconds == 0 ? null : new Trace(gyro);
                long lastFrame = System.nanoTime();
                long nextStatus = lastFrame;
                long deadline = seconds == 0 ? Long.MAX_VALUE : lastFrame + TimeUnit.SECONDS.toNanos(seconds + 5);
                boolean tracking = false;
                int solved = 0, attempted = 0;
                for (int index = 0; System.nanoTime() < deadline;) {
                    checkInterrupted();
                    String handsError = handSdkError.get();
                    if (handsError != null) throw new IOException("OEM HandSDK failed: " + handsError);
                    if (motion.isDone()) checkInput(motion, "读取 IMU");
                    Frame frame = pending.poll(100, TimeUnit.MILLISECONDS);
                    long now = System.nanoTime();
                    if (seconds == 0 && (now - lastFrame > STREAM_TIMEOUT_NS ||
                            now - imuArrival.get() > STREAM_TIMEOUT_NS)) {
                        throw new IOException("Timed out waiting for synchronized CV10 USB frames and IMU.");
                    }
                    if (capture.isDone()) {
                        checkInput(capture, "实时取流");
                        if (frame == null && pending.isEmpty()) break;
                    }
                    if (frame == null) continue;
                    lastFrame = now;
                    if (cinema) {
                        if (progress != null && now >= nextStatus) {
                            progress.accept("观影模式 · 视点固定，转头使用眼镜 3DoF，无需背景定位。");
                            nextStatus = now + TimeUnit.SECONDS.toNanos(2);
                        }
                        continue;
                    }
                    if (tracking) {
                        if (trace != null) {
                            trace.log(odometry, frame);
                        } else {
                            var pose = odometry.pose(frame.left());
                            attempted++;
                            if (pose != null) {
                                solved++;
                                gyro.visual(frame.time(), pose);
                            }
                        }
                    } else {
                        consider(odometry, frame, index);
                        if (index + 1 >= LIVE_KEYFRAME_FRAMES && odometry.landmarkCount() >= MIN_LIVE_LANDMARKS) {
                            tracking = true;
                            ready.run();
                        }
                    }
                    long reportedAt = System.nanoTime();
                    if (progress != null && reportedAt >= nextStatus) {
                        boolean valid = runtime.ready(reportedAt);
                        String state = valid ? "Parallax stereo reference is ready."
                                : tracking ? "Parallax is waiting for a valid visual pose."
                                : "Parallax is preparing a stereo reference.";
                        if (hands != null) state = "空间模式 · " + state;
                        progress.accept(state + (hands == null ? "" : "\n" + runtime.levelStatus() + "\n背景匹配 " + solved + "/" + attempted + " 帧") + " USB: " + received.get() + " · map: " + odometry.landmarkCount()
                                + " · luma L/R: " + meanLuma(frame.left()) + "/" + meanLuma(frame.right()));
                        nextStatus = reportedAt + TimeUnit.SECONDS.toNanos(2);
                    }
                    index++;
                }
                if (received.get() == 0) throw new IOException("没有收到长曝光双目帧。");
                return trace == null ? null : trace.result(odometry, received.get(), dropped.get(), imuCount.get());
            } finally {
                capture.cancel(true);
            }
        } finally {
            camera.shutdownNow();
        }
    }

    /** Diagnostic: feed IMU + long-exposure stereo to the stock SLAM module and log pose yield. */
    private static void runSlamProbe(Context context, byte[] parameters, LinkedBlockingQueue<Object> queue,
                                     ParallaxRuntimePose runtime) {
        Cv10KitSlam slam = null;
        long frames = 0, poses = 0;
        Cv10KitReport.HmdPose prevHmd = null;
        long prevReceiptNs = 0;
        long lastPublishNs = 0;
        long lastDiagNs = 0;
        long lastValidPoseNs = System.nanoTime();
        float[] linVel = {0, 0, 0}, angVel = {0, 0, 0};
        // Fresh session: never reuse a pose (or velocity) from a prior run.
        slamPose = null;
        slamPoseNs = 0;
        slamLinVel = linVel.clone();
        slamAngVel = angVel.clone();
        byte[] poseBuffer = new byte[Cv10KitReport.HeadPose.BYTES];
        try {
            slam = new Cv10KitSlam(context, parameters);
            Log.i("Cv10KitSlamProbe", "native SLAM session opened");
            while (!Thread.currentThread().isInterrupted()) {
                Object item = queue.poll(50, TimeUnit.MILLISECONDS);
                boolean frameItem = item instanceof Cv10KitReport.StereoFrame;
                if (item instanceof Cv10KitReport.Head head) {
                    try { slam.push(head); } catch (Throwable failure) {
                        Log.w("Cv10KitSlamProbe", "IMU push failed: " + failure);
                        break;
                    }
                } else if (item instanceof Cv10KitReport.StereoFrame stereo) {
                    try {
                        slam.push(stereo);
                    } catch (Throwable failure) {
                        Log.w("Cv10KitSlamProbe", "stereo push failed: " + failure);
                        break;
                    }
                    frames++;
                }
                long nowWall = System.nanoTime();
                // The stock module intermittently loses tracking at low
                // stereo rates and then yields no poses for the rest of
                // the session. Reopen the session after 3s without a
                // valid pose so head 6DoF recovers without a restart.
                if (slam != null && frames > 30 && nowWall - lastValidPoseNs > 3_000_000_000L) {
                    Log.i("Cv10KitSlamProbe", "no valid pose for 3s, reopening session");
                    try { slam.close(); } catch (Throwable ignored) {}
                    try {
                        slam = new Cv10KitSlam(context, parameters);
                    } catch (Throwable failure) {
                        Log.w("Cv10KitSlamProbe", "SLAM reopen failed: " + failure);
                        break;
                    }
                    prevHmd = null;
                    prevReceiptNs = 0;
                    linVel = new float[]{0, 0, 0};
                    angVel = new float[]{0, 0, 0};
                    slamPose = null;
                    slamPoseNs = 0;
                    slamLinVel = linVel.clone();
                    slamAngVel = angVel.clone();
                    lastValidPoseNs = nowWall;
                }
                if (nowWall - lastDiagNs > 5_000_000_000L) {
                    lastDiagNs = nowWall;
                    var p = slamPose;
                    Log.i("Cv10KitSlamProbe", "diag frames=" + frames + " poses=" + poses + " queue=" + queue.size()
                            + (p == null ? " nopose" : String.format(" xyz=%.3f,%.3f,%.3f", p.x, p.y, p.z)));
                }
                // Read on IMU cadence (throttled to 8ms): the module
                // predicts between stereo frames from IMU, keeping the
                // native history fresh at display rate. Stereo pushes
                // are not starved because reads are capped at 125/s.
                if (item == null || System.nanoTime() - lastPublishNs < 8_000_000L) continue;
                lastPublishNs = System.nanoTime();
                var pose = slam.readPose(poseBuffer);
                if (pose == null) {
                    if (frameItem && frames % 300 == 0) {
                        Log.i("Cv10KitSlamProbe", "frames=" + frames + " poses=" + poses + " (no pose yet)");
                    }
                    continue;
                }
                poses++;
                var hmd = pose.toHmd();
                if (hmd != null && Math.abs(hmd.x) < 5 && Math.abs(hmd.y) < 5 && Math.abs(hmd.z) < 5) {
                    long nowNs = System.nanoTime();
                    if (frameItem && prevHmd != null && nowNs > prevReceiptNs) {
                        double dt = (nowNs - prevReceiptNs) * 1e-9;
                        if (dt >= 0.005 && dt <= 0.5) {
                            float[] lin = {
                                (float) ((hmd.x - prevHmd.x) / dt),
                                (float) ((hmd.y - prevHmd.y) / dt),
                                (float) ((hmd.z - prevHmd.z) / dt)};
                            float ll = (float) Math.sqrt(lin[0]*lin[0] + lin[1]*lin[1] + lin[2]*lin[2]);
                            if (ll > 3f && ll > 0) { lin[0] *= 3f/ll; lin[1] *= 3f/ll; lin[2] *= 3f/ll; }
                            float x1=prevHmd.qx, y1=prevHmd.qy, z1=prevHmd.qz, w1=prevHmd.qw;
                            float x2=hmd.qx, y2=hmd.qy, z2=hmd.qz, w2=hmd.qw;
                            float dw = w2*w1 + x2*x1 + y2*y1 + z2*z1;
                            float dx = -w2*x1 + x2*w1 - y2*z1 + z2*y1;
                            float dy = -w2*y1 + y2*w1 - z2*x1 + x2*z1;
                            float dz = -w2*z1 + z2*w1 - x2*y1 + y2*x1;
                            if (dw < 0) { dw=-dw; dx=-dx; dy=-dy; dz=-dz; }
                            double angle = 2 * Math.acos(Math.min(1, dw));
                            double s = Math.sqrt(Math.max(0, 1 - dw*dw));
                            float[] ang = {0, 0, 0};
                            if (s > 1e-6 && angle > 1e-9) {
                                float k = (float) (angle / (s * dt));
                                ang[0]=dx*k; ang[1]=dy*k; ang[2]=dz*k;
                            }
                            float al = (float) Math.sqrt(ang[0]*ang[0]+ang[1]*ang[1]+ang[2]*ang[2]);
                            if (al > 12f && al > 0) { ang[0]*=12f/al; ang[1]*=12f/al; ang[2]*=12f/al; }
                            for (int i = 0; i < 3; i++) {
                                linVel[i] += 0.35f * (lin[i] - linVel[i]);
                                angVel[i] += 0.35f * (ang[i] - angVel[i]);
                            }
                        }
                        prevHmd = hmd;
                        prevReceiptNs = nowNs;
                    }
                    slamPose = hmd;
                    slamLinVel = linVel.clone();
                    slamAngVel = angVel.clone();
                    // Receipt minus a conservative part of the solve latency;
                    // native prediction extrapolates from here.
                    slamPoseNs = nowNs - 30_000_000L;
                    lastValidPoseNs = nowNs;
                }
                if (frameItem && poses % 600 == 1) {
                    var p = slamPose;
                    Log.i("Cv10KitSlamProbe", "frames=" + frames + " poses=" + poses
                            + (p == null ? "" : String.format(" xyz=%.3f,%.3f,%.3f", p.x, p.y, p.z)));
                }
            }
        } catch (Throwable failure) {
            Log.w("Cv10KitSlamProbe", "native SLAM unavailable: " + failure);
        } finally {
            slamPoseNs = 0;
            if (slam != null) {
                try { slam.close(); } catch (Throwable ignored) {}
            }
            Log.i("Cv10KitSlamProbe", "probe done frames=" + frames + " poses=" + poses);
        }
    }


    private static int meanLuma(byte[] pixels) {
        int total = 0;
        for (int i = 0; i < pixels.length; i += 64) total += Byte.toUnsignedInt(pixels[i]);
        return total / ((pixels.length + 63) / 64);
    }

    private static void checkInput(Future<?> input, String description) throws IOException, InterruptedException {
        try {
            input.get();
        } catch (ExecutionException error) {
            throw new IOException(description + "失败：" + error.getCause().getMessage(), error.getCause());
        }
    }

    private static void initialize() throws IOException {
        if (!OpenCVLoader.initLocal()) throw new IOException("OpenCV 未能加载。");
        Core.setNumThreads(2);
        Core.setRNGSeed(0);
    }

    private static void consider(StereoOdometry estimator, Frame frame, int index) {
        if (index % 5 == 3) estimator.considerKeyframe(index, frame.left(), frame.right());
    }

    private static void ensureLandmarks(StereoOdometry estimator) throws IOException {
        if (estimator.landmarkCount() < 8) throw new IOException("场景未提供足够的双目匹配点。");
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static final class Trace {
        private final GyroTrace gyro;
        private final ArrayList<Long> runtimes = new ArrayList<>();
        private final StringBuilder csv = new StringBuilder("seconds,x_m,y_m,z_m,rx_rad,ry_rad,rz_rad,inliers,compute_ms\n");
        private long first;
        private int solved;

        Trace(GyroTrace gyro) { this.gyro = gyro; }

        void log(StereoOdometry estimator, Frame frame) {
            if (first == 0) first = frame.time();
            long before = System.nanoTime();
            var pose = estimator.pose(frame.left());
            long elapsed = System.nanoTime() - before;
            runtimes.add(elapsed);
            csv.append((frame.time() - first) / 1e9).append(',');
            if (pose == null) {
                csv.append(",,,,,,0,");
            } else {
                solved++;
                gyro.visual(frame.time(), pose);
                for (double position : pose.position()) csv.append(position).append(',');
                for (double rotation : pose.rotation()) csv.append(rotation).append(',');
                csv.append(pose.inliers()).append(',');
            }
            csv.append(elapsed / 1e6).append('\n');
        }

        Result result(StereoOdometry estimator, int received, int dropped, int imuCount) {
            Collections.sort(runtimes);
            var propagated = gyro.result();
            return new Result(received, dropped, runtimes.size(), solved, estimator.keyframe(),
                    estimator.landmarkCount(), imuCount, percentile(0.5), percentile(0.95), csv.toString(),
                    propagated.samples(), propagated.compared(), propagated.gyroP95(), propagated.holdP95(),
                    propagated.csv(), propagated.comparisons());
        }

        private double percentile(double p) {
            if (runtimes.isEmpty()) return 0;
            return runtimes.get((int) Math.ceil(p * runtimes.size()) - 1) / 1e6;
        }
    }

    @FunctionalInterface
    private interface ImuReader {
        void read(long time, float gx, float gy, float gz);
    }

    private static final class Recording implements AutoCloseable {
        private final DataInputStream input;
        private final byte[] parameters = new byte[PARAMETER_BYTES];

        Recording(Path path) throws IOException {
            input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
            try {
                if (input.readInt() != PXL1) throw new IOException("无法识别 PXL1 回放文件。");
                input.readFully(parameters);
            } catch (IOException failure) {
                input.close();
                throw failure;
            }
        }

        Frame read() throws IOException { return read(null); }

        Frame read(ImuReader motion) throws IOException {
            for (int kind; (kind = input.read()) != -1;) {
                if (kind == 1) {
                    if (motion == null) {
                        if (input.skipBytes(32) != 32) throw new EOFException("IMU 记录不完整。");
                    } else {
                        long timestamp = input.readLong();
                        if (input.skipBytes(12) != 12) throw new EOFException("IMU 加速度记录不完整。");
                        motion.read(timestamp, input.readFloat(), input.readFloat(), input.readFloat());
                    }
                } else if (kind == 2) {
                    long timestamp = input.readLong();
                    input.readInt();
                    input.readUnsignedShort();
                    byte[] left = new byte[IMAGE_BYTES];
                    byte[] right = new byte[IMAGE_BYTES];
                    input.readFully(left);
                    input.readFully(right);
                    return new Frame(timestamp, left, right);
                } else {
                    throw new IOException("PXL1 中有未知的数据类型：" + kind);
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException { input.close(); }
    }
}
