// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from the Parallax project (ParallaxRuntimePose.java), GPL-3.0-or-later.
package org.freedesktop.monado.openxr_runtime;

/** Re-bases the factory HMD transform at the visual reference frame and maps locator time to runtime time. */
final class ParallaxRuntimePose {
    static final float DEFAULT_EYE_HEIGHT_M = 1.50f;
    // Visual solves arrive at a few Hz and the gyro anchor can gap for
    // seconds in poor scenes; hold the last published pose through those
    // gaps instead of flickering ready/not-ready (user-reported flicker).
    // Matches GyroPose's 30s anchor window so ready stays continuous while
    // gyro coasting (observe() also resets on backward device time).
    private static final long STALE_NS = 30_000_000_000L;
    private static final Cv10KitReport.HmdPose REFERENCE =
            Cv10KitReport.HeadPose.hmdFromLocator(0, 0, 0, 0, 0, 0, 1);
    private static final GyroPose.Rotation REFERENCE_INVERSE =
            new GyroPose.Rotation(REFERENCE.qx, REFERENCE.qy, REFERENCE.qz, REFERENCE.qw).normalized().inverse();

    private record TimedPose(long time, double x, double y, double z, GyroPose.Rotation rotation) {}

    private long lastDeviceTime;
    private volatile long hostOffset;
    private volatile TimedPose latest;
    private volatile PlaneCalibration.Floor floor;
    // Long-press HOME recenter: current XZ becomes the origin and the
    // current heading becomes forward. Applied in read() so the published
    // head pose and the hands rig (both read through here) stay consistent.
    private volatile StereoHands.Vec recenterOrigin;
    private volatile GyroPose.Rotation recenterYaw;
    private volatile GyroPose.Rotation recenterPosYaw;
    // One-shot gravity alignment of the tracking frame: the odometry map
    // frame inherits the camera pitch/roll at the first keyframe, which
    // showed up as a pitched-down initial view. Averaged accelerometer
    // samples while still define true up; applied in read() before recenter.
    private volatile GyroPose.Rotation gravityQ;
    private StereoHands.Vec gravitySum;
    private int gravityCount;

    GyroPose.Rotation currentRotation() {
        TimedPose pose = latest;
        return pose == null ? null : pose.rotation;
    }

    synchronized void observeGravity(StereoHands.Vec accelRuntime, boolean still) {
        if (true) return; // disabled: default frame unchanged, HOME recenter is the level fix
        if (gravityQ != null || !still) return;
        gravitySum = gravitySum == null ? accelRuntime : gravitySum.plus(accelRuntime);
        if (++gravityCount < 50) return;
        StereoHands.Vec avg = gravitySum.scale(1.0 / gravityCount);
        gravitySum = null;
        gravityCount = 0;
        double len = avg.length();
        android.util.Log.i("Cv10KitTracking", "gravity eval norm=" + len
                + " avg=" + avg.x() + "," + avg.y() + "," + avg.z());
        if (!(len > 7.0 && len < 13.0)) return;
        StereoHands.Vec d = avg.scale(1.0 / len);
        if (d.y() < 0) d = d.scale(-1.0);
        double dot = Math.max(-1.0, Math.min(1.0, d.y()));
        double ang = Math.acos(dot);
        if (ang < Math.toRadians(2.0) || ang > Math.toRadians(45.0)) return;
        StereoHands.Vec axis = d.cross(new StereoHands.Vec(0, 1, 0));
        double axisLen = axis.length();
        if (axisLen < 1e-9) return;
        double k = Math.sin(ang / 2) / axisLen;
        gravityQ = new GyroPose.Rotation(axis.x() * k, axis.y() * k, axis.z() * k,
                Math.cos(ang / 2)).normalized();
        android.util.Log.i("Cv10KitTracking", "gravity aligned, tiltDeg=" + Math.toDegrees(ang));
    }

    boolean recenter() {
        // Kit HOME recenter goes through the native view recenter (same as
        // CF20/phone) in Cv10KitTrackingService; the Java offset stays off.
        return false;
    }

    boolean recenterUnused() {
        TimedPose pose = latest;
        if (pose == null) return false;
        // Derive everything from the current orientation only (no headset
        // position is read): the target orientation is level (up = +Y)
        // facing the current horizontal heading, so after the press the
        // view fronts the gaze heading with a level horizon. Positions are
        // rotated by the yaw-only part about the fixed origin so the floor
        // itself never tilts.
        GyroPose.Rotation effective = pose.rotation;
        GyroPose.Rotation gq0 = gravityQ;
        if (gq0 != null) effective = gq0.multiply(effective).normalized();
        StereoHands.Vec forward = new StereoHands.Vec(0, 0, -1).rotate(effective);
        if (Math.hypot(forward.x(), forward.z()) >= 0.2) {
            double theta = Math.atan2(-forward.x(), -forward.z());
            GyroPose.Rotation target = new GyroPose.Rotation(
                    0, Math.sin(theta / 2), 0, Math.cos(theta / 2)).normalized();
            recenterYaw = target.multiply(effective.inverse()).normalized();
            double yaw = Math.atan2(forward.x(), -forward.z());
            recenterPosYaw = new GyroPose.Rotation(
                    0, Math.sin(yaw / 2), 0, Math.cos(yaw / 2)).normalized();
            android.util.Log.i("Cv10KitTracking", "recenter yawDeg=" + Math.toDegrees(yaw)
                    + " fwd=" + forward.x() + "," + forward.y() + "," + forward.z());
        } else if (recenterYaw == null) {
            recenterYaw = new GyroPose.Rotation(0, 0, 0, 1);
            recenterPosYaw = recenterYaw;
        }
        recenterOrigin = new StereoHands.Vec(0, 0, 0);
        return true;
    }

    boolean floorActive() { return floor != null; }

    void clearFloor() { floor = null; }

    PlaneCalibration.Floor floorAt(PlaneCalibration.Result result, long now) {
        TimedPose pose = latest;
        if (!optical || !fresh(pose,now) || !Double.isFinite(result.eyeHeight())) return null;
        return PlaneCalibration.Floor.at(new StereoHands.Vec(pose.x,pose.y,pose.z),
                pose.rotation,result.up(),result.eyeHeight());
    }

    void applyFloor(PlaneCalibration.Floor reference) { floor = reference; }
    private final float eyeHeight;
    private final boolean optical;

    ParallaxRuntimePose(float eyeHeight, boolean optical) {
        this.optical = optical;
        this.eyeHeight = eyeHeight >= 0.50f && eyeHeight <= 2.50f ? eyeHeight : DEFAULT_EYE_HEIGHT_M;
    }

    // Called from the HID reader. The lower envelope limits forward skew from USB scheduling delays.
    void observe(long deviceTime, long arrival) {
        long observedOffset = arrival - deviceTime;
        if (lastDeviceTime == 0 || deviceTime <= lastDeviceTime || deviceTime - lastDeviceTime > STALE_NS) {
            latest = null;
            floor = null;
            hostOffset = observedOffset;
        } else {
            hostOffset = Math.min(observedOffset, hostOffset + (deviceTime - lastDeviceTime) / 1000);
        }
        lastDeviceTime = deviceTime;
    }

    void publish(GyroPose.Sample sample) {
        if (sample == null) {
            latest = null;
            return;
        }
        long time = sample.time() + hostOffset;
        // hostOffset is a min-envelope estimate and can overshoot after
        // startup stalls, putting sample times in the future; the native
        // side then rejects the pose as not-yet-fresh and flickers between
        // kit pose and fallback. Clamp to now (monotonic guard below drops
        // any resulting non-increasing samples).
        long nowNs = System.nanoTime();
        if (time > nowNs) time = nowNs;
        TimedPose previous = latest;
        if (lastDeviceTime == 0) return;
        if (previous != null && time <= previous.time()) {
            // Host-offset regression would freeze the pose (and with it the
            // native kit history -> position-invalid fallback) until sample
            // times catch up. Clamp forward instead of dropping the sample.
            time = previous.time() + 1_000_000L;
        }
        var locator = sample.locator();
        var q = locator.rotation();
        GyroPose.Rotation rotated, translated;
        if (optical) {
            // Same worn locator axes as the LED reconstruction. Relative poses need a basis
            // change on both sides. Rotate the lever arm about the locator IMU first.
            var eye = new GyroPose.Rotation(0, -0.021, 0.055, 0);
            var lever = q.multiply(eye).multiply(q.inverse());
            translated = new GyroPose.Rotation(locator.y() + lever.y() - eye.y(),
                    -locator.x() - lever.x(), locator.z() + lever.z() - eye.z(), 0);
            rotated = new GyroPose.Rotation(q.y(), -q.x(), q.z(), q.w()).normalized();
        } else {
            var factory = Cv10KitReport.HeadPose.hmdFromLocator(
                    (float) locator.x(), (float) locator.y(), (float) locator.z(),
                    (float) q.x(), (float) q.y(), (float) q.z(), (float) q.w());
            var displaced = new GyroPose.Rotation(factory.x - REFERENCE.x, factory.y - REFERENCE.y,
                    factory.z - REFERENCE.z, 0);
            translated = REFERENCE_INVERSE.multiply(displaced).multiply(REFERENCE_INVERSE.inverse());
            rotated = REFERENCE_INVERSE.multiply(
                    new GyroPose.Rotation(factory.qx, factory.qy, factory.qz, factory.qw)).normalized();
        }
        // The CV10 driver uses floor-relative positions, with no additional tracking-origin lift.
        double x = translated.x(), y = eyeHeight + translated.y(), z = translated.z();
        if (previous != null && time - previous.time() < 120_000_000L) {
            double dx = x - previous.x(), dy = y - previous.y(), dz = z - previous.z();
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Smooth small jumps while giving a larger correction less damping during translation.
            double movement = Math.max(0, Math.min(1, (distance - 0.008) / 0.022));
            double tauNs = (90 - 62 * movement) * 1e6;
            double weight = -Math.expm1(-(time - previous.time()) / tauNs);
            x = previous.x() + weight * dx;
            y = previous.y() + weight * dy;
            z = previous.z() + weight * dz;
        }
        latest = new TimedPose(time, x, y, z, rotated);
    }

    long read(float[] output, long now) {
        TimedPose pose = latest;
        if (!fresh(pose, now)) return 0;
        PlaneCalibration.Floor reference = floor;
        var position = new StereoHands.Vec(pose.x,pose.y,pose.z);
        var rotation = pose.rotation;
        if (reference != null) {
            position = reference.position(position);
            rotation = reference.level().multiply(rotation).normalized();
        }
        GyroPose.Rotation gq = gravityQ;
        if (gq != null) {
            position = position.rotate(gq);
            rotation = gq.multiply(rotation).normalized();
        }
        StereoHands.Vec origin = recenterOrigin;
        GyroPose.Rotation yawOff = recenterYaw;
        GyroPose.Rotation posYawOff = recenterPosYaw;
        if (origin != null && yawOff != null) {
            StereoHands.Vec rel = new StereoHands.Vec(
                    position.x() - origin.x(), position.y(), position.z() - origin.z());
            position = rel.rotate(posYawOff != null ? posYawOff : yawOff);
            rotation = yawOff.multiply(rotation).normalized();
        }
        output[0] = (float) position.x();
        output[1] = (float) position.y();
        output[2] = (float) position.z();
        output[3] = (float) rotation.x();
        output[4] = (float) rotation.y();
        output[5] = (float) rotation.z();
        output[6] = (float) rotation.w();
        return pose.time();
    }

    boolean ready(long now) { return fresh(latest, now); }

    long exposureTime(long deviceNs) {
        long offset = hostOffset;
        return offset == 0 ? 0 : deviceNs + offset;
    }

    float eyeHeight() { return eyeHeight; }

    private static boolean fresh(TimedPose pose, long now) {
        return pose != null && now >= pose.time() && now - pose.time() <= STALE_NS;
    }
}
