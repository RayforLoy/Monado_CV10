package org.freedesktop.monado.openxr_runtime;

import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** Re-bases the factory HMD transform at the visual reference frame and maps locator time to runtime time. */
final class ParallaxRuntimePose {
    static final float DEFAULT_EYE_HEIGHT_M = 1.50f;
    private static final long STALE_NS = 250_000_000L;
    private static final Cv10KitReport.HmdPose REFERENCE =
            Cv10KitReport.HeadPose.hmdFromLocator(0, 0, 0, 0, 0, 0, 1);
    private static final GyroPose.Rotation REFERENCE_INVERSE =
            new GyroPose.Rotation(REFERENCE.qx, REFERENCE.qy, REFERENCE.qz, REFERENCE.qw).normalized().inverse();

    private static final Vec ZERO = new Vec(0,0,0);
    private record TimedPose(long time, long visualNs, double x, double y, double z, Rotation rotation,
                             Vec angularRate, Vec velocity, Rotation level) {}
    private Rotation lastGyro;
    private long gyroTime;
    private Vec upSum = ZERO;
    private long upStart, upLast;
    private volatile Vec roomUp;
    private static final Rotation ID = Rotation.fromVector(0,0,0);
    private Rotation appliedLevel = ID;
    private Rotation pitchGoal;
    private volatile Rotation autoPitch;
    static volatile int trimQuarters;

    // Acquire a fixed room vertical, not a continuously moving horizon. Real
    // head roll and lateral acceleration after acquisition must not steer it.
    void gravity(double x, double y, double z, double omegaSquared) {
        if (cinema) {
            // The optical grip filter still needs to distinguish a head turn from LED noise.
            cinemaTurnRate = Math.sqrt(omegaSquared);
            return;
        }
        if (!optical || roomUp != null) return;
        TimedPose pose = latest;
        double norm = Math.sqrt(x*x+y*y+z*z);
        if (pose == null || !(omegaSquared < .14*.14 && Math.abs(norm-9.81)<.45)) {
            upStart = 0;
            return;
        }
        if (pose.time == upLast) return;
        Vec up = new Vec(x,y,z).scale(1/norm).rotate(pose.rotation);
        if (up.y() < .65) { upStart = 0; return; }
        if (upStart == 0 || pose.time-upLast > 40_000_000L || upSum.unit().dot(up) < .998) {
            upStart = pose.time;
            upSum = ZERO;
        }
        upLast = pose.time;
        upSum = upSum.plus(up);
        if (upLast-upStart >= 450_000_000L) {
            Vec vertical = upSum.unit();
            // Without a saved kit calibration use the initial forward pitch as
            // the mounting angle. Never infer a roll offset from the user's head.
            pitchGoal = Rotation.fromVector(-Math.asin(vertical.z()),0,0);
            roomUp = vertical;
        }
    }

    String levelStatus() {
        if (floor != null) return "使用地面参考";
        Vec up = roomUp;
        if (up == null) return "请静止片刻以自动调平";
        Rotation local = kitLevel;
        Vec n = local == null ? up : up.rotate(local);
        return String.format(java.util.Locale.ROOT,
                "已锁定重力方向 · 横滚 %+.2f° · 俯仰 %+.2f° · %s",
                Math.toDegrees(Math.atan2(n.x(),n.y())), -Math.toDegrees(Math.asin(n.z())),
                local==null ? "初始朝向" : "已校准");
    }

    Rotation defaultHandBasis() {
        PlaneCalibration.Floor reference = floor;
        return reference==null ? autoPitch : reference.local();
    }

    double turnRate() {
        if (cinema) return cinemaTurnRate;
        TimedPose pose = latest;
        return pose==null ? 0 : pose.angularRate.length();
    }

    private long lastDeviceTime;
    private volatile long hostOffset;
    private volatile TimedPose latest;
    // HID thread only. Never expose this as tracking while the camera is lost.
    private TimedPose lastOutput;
    private long lastFrame;
    private StereoHands.Vec lastTarget;
    private Vec ramp = ZERO;
    private Vec previousStep = ZERO;
    private double flow;
    private long rampStart, rampDuration;
    private boolean tentative;
    private long recoveryStart;
    private volatile PlaneCalibration.Floor floor;
    private volatile GyroPose.Rotation kitLevel;

    void setAlignment(PlaneCalibration.Alignment alignment) {
        kitLevel=alignment==null ? null : alignment.level();
    }

    boolean floorActive() { return floor != null; }

    void clearFloor() { floor = null; }

    private volatile long epoch;
    long epoch() { return epoch; }

    void collectFloor(PlaneCalibration.FloorSamples collector, long now, StereoHands.Vec accel, double omega) {
        var pose=latest;
        if (!optical || !fresh(pose,now) || pose.visualNs>now || now-pose.visualNs>STALE_NS) return;
        collector.add(pose.visualNs,new StereoHands.Vec(pose.x,pose.y,pose.z),pose.rotation,accel,omega);
    }

    synchronized boolean applyFloor(PlaneCalibration.Floor reference, long sampleEpoch, long now) {
        var pose=latest;
        if (reference==null || sampleEpoch!=epoch || !fresh(pose,now) ||
                pose.visualNs>now || now-pose.visualNs>STALE_NS) return false;
        floor=reference;
        return true;
    }

    private final float eyeHeight;
    private final boolean optical;
    private final boolean cinema;
    private volatile double cinemaTurnRate;

    ParallaxRuntimePose(float eyeHeight, boolean optical) {
        this(eyeHeight, optical, false);
    }

    ParallaxRuntimePose(float eyeHeight, boolean optical, boolean cinema) {
        this.cinema = cinema && optical;
        this.optical = optical;
        this.eyeHeight = eyeHeight >= 0.50f && eyeHeight <= 2.50f ? eyeHeight : DEFAULT_EYE_HEIGHT_M;
    }

    // Called from the HID reader. The lower envelope limits forward skew from USB scheduling delays.
    void observe(long deviceTime, long arrival) {
        long observedOffset = arrival - deviceTime;
        if (lastDeviceTime == 0 || deviceTime <= lastDeviceTime || deviceTime - lastDeviceTime > STALE_NS) {
            synchronized (this) {
                epoch++;
                latest = null;
                lastOutput = null;
                lastTarget = null;
                tentative = false;
                recoveryStart = 0;
                roomUp = null;
                upStart = upLast = 0;
                appliedLevel = ID;
                autoPitch = null;
                lastGyro = null;
                floor = null;
                hostOffset = observedOffset;
            }
        } else {
            hostOffset = Math.min(observedOffset, hostOffset + (deviceTime - lastDeviceTime) / 1000);
        }
        lastDeviceTime = deviceTime;
    }

    void publish(GyroPose.Sample sample) {
        if (cinema) return;
        if (sample == null) {
            latest = null;
            lastTarget = null;
            lastGyro = null;
            return;
        }
        long time = sample.time() + hostOffset;
        TimedPose previous = lastOutput;
        if (lastDeviceTime == 0 || previous != null && time <= previous.time()) return;
        var locator = sample.locator();
        var q = locator.rotation();
        Vec angularRate = ZERO, velocity = ZERO;
        GyroPose.Rotation rotated, translated;
        if (optical) {
            // Same worn locator axes as the LED reconstruction. Relative poses need a basis
            // change on both sides. Rotate the lever arm about the locator IMU first.
            var eye = new GyroPose.Rotation(0, -0.021, 0.055, 0);
            var lever = q.multiply(eye).multiply(q.inverse());
            translated = new GyroPose.Rotation(locator.y() + lever.y() - eye.y(),
                    -locator.x() - lever.x(), locator.z() + lever.z() - eye.z(), 0);
            rotated = new GyroPose.Rotation(q.y(), -q.x(), q.z(), q.w()).normalized();
            // The integrated gyro excludes visual corrections. Apply its full
            // increment immediately and spread only the camera residual over time.
            long interval = sample.time() - gyroTime;
            if (lastGyro != null && interval > 0 && interval <= 20_000_000L) {
                Rotation dq = lastGyro.inverse().multiply(locator.gyro()).normalized();
                Rotation delta = new Rotation(dq.y(),-dq.x(),dq.z(),dq.w());
                Rotation predicted = previous.rotation.multiply(delta);
                rotated = predicted.interpolate(rotated,-Math.expm1(-interval/42_000_000.0));
                Vec rate = new Vec(delta.x(),delta.y(),delta.z()).scale(2e9/interval);
                if (rate.length() < 12) angularRate = previous.angularRate.plus(
                        rate.minus(previous.angularRate).scale(-Math.expm1(-interval/5_000_000.0)));
            }
            lastGyro = locator.gyro();
            gyroTime = sample.time();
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
        if (previous != null) {
            if (latest == null) recoveryStart = time;
            double dx = x - previous.x(), dy = y - previous.y(), dz = z - previous.z();
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Multiple IMU samples can repeat one bad camera solution. Only a
            // different exposure can confirm a large correction in the same direction.
            if (lastTarget == null || sample.visualTime() != lastFrame) {
                var target = new StereoHands.Vec(x,y,z);
                var delta = new StereoHands.Vec(dx,dy,dz);
                var origin = new StereoHands.Vec(previous.x(),previous.y(),previous.z());
                long frameDt = sample.visualTime()-lastFrame;
                // Reconstruct the segment between accepted camera centers over
                // one exposure interval. Never extrapolate a candidate outlier.
                ramp = ZERO;
                rampDuration = 0;
                flow = 0;
                if (optical && lastTarget != null && frameDt>=10_000_000L && frameDt<=100_000_000L) {
                    Vec step = target.minus(lastTarget);
                    if (step.length() < .9*frameDt*1e-9) {
                        ramp = step;
                        rampStart = time;
                        rampDuration = Math.min(frameDt,70_000_000L);
                        // Two consistent steps indicate a real translation. Relax
                        // damping without speeding up isolated flicker or a reversal.
                        double support = previousStep.dot(step);
                        double travel = previousStep.plus(step).length();
                        if (support>0 && travel>.010) flow = Math.min(1,(travel-.010)/.006)
                                * Math.min(1,Math.sqrt(support)/(frameDt*.17e-9))
                                * Math.min(1,2*support/(previousStep.dot(previousStep)+step.dot(step)));
                    }
                }
                previousStep = ramp;
                tentative = flow < .25 && distance > .012 && (lastTarget == null ||
                        lastTarget.minus(origin).dot(delta) < .25 * distance * distance);
                lastTarget = target;
                lastFrame = sample.visualTime();
            }
            if (rampDuration>0 && !tentative) {
                double remaining = Math.max(0, 1-(time-rampStart)/(double)rampDuration);
                dx -= remaining*ramp.x();
                dy -= remaining*ramp.y();
                dz -= remaining*ramp.z();
                distance = Math.sqrt(dx*dx + dy*dy + dz*dz);
            }
            double movement = Math.max(0, Math.min(1, (distance-.005)/.011));
            double tauNs = (235 - 210*movement) * 1e6;
            if (!tentative) tauNs = Math.min(tauNs, 235e6 / (1+14*flow*flow));
            // After fallback the missing interval is not time spent filtering.
            long dt = Math.min(time - previous.time(), 16_000_000L);
            double weight = -Math.expm1(-dt / tauNs);
            if (tentative) weight = Math.min(weight, .06 * (dt * 1e-9) / Math.max(distance, 1e-9));
            if (recoveryStart != 0 && time - recoveryStart < 240_000_000L) {
                // Ramp up after loss even when two exposures confirm the new location.
                double speed = .14 + 5 * (time - recoveryStart) * 1e-9;
                weight = Math.min(weight, speed * (dt * 1e-9) / Math.max(distance, 1e-9));
            }
            x = previous.x() + weight * dx;
            y = previous.y() + weight * dy;
            z = previous.z() + weight * dz;
        }
        if (optical && previous != null && latest != null && time-previous.time < 25_000_000L) {
            double dt = time-previous.time;
            Vec rate = new Vec(x-previous.x,y-previous.y,z-previous.z).scale(1e9/dt);
            if (!tentative && rate.length()<1.8)
                velocity = previous.velocity.plus(rate.minus(previous.velocity).scale(-Math.expm1(-dt/26_000_000.0)));
        }
        Vec up = roomUp;
        if (up != null) {
            // Align the complete yaw axis. Correcting roll alone leaves pitch
            // in the axis, so turning left/right produces opposite screen tilts.
            Rotation goal = PlaneCalibration.level(up);
            double dt = previous == null ? 0 : Math.min(16_000_000L,time-previous.time);
            double weight = -Math.expm1(-dt/140_000_000.0);
            appliedLevel = appliedLevel.interpolate(goal,weight);
            autoPitch = (autoPitch==null ? ID : autoPitch).interpolate(pitchGoal,weight);
        } else {
            appliedLevel = kitLevel == null ? ID : kitLevel;
        }
        lastOutput = new TimedPose(time, sample.visualTime()+hostOffset, x, y, z, rotated, angularRate, velocity, appliedLevel);
        latest = lastOutput;
    }

    long read(float[] output, long now) {
        TimedPose pose = latest;
        if (!fresh(pose, now)) return 0;
        PlaneCalibration.Floor reference = floor;
        var position = new StereoHands.Vec(pose.x,pose.y,pose.z);
        var rotation = pose.rotation;
        Vec velocity = pose.velocity;
        var local=kitLevel;
        if (reference != null) {
            if (local==null) local=reference.local();
            position = reference.position(position);
            rotation = reference.level().multiply(rotation).normalized();
            velocity = velocity.rotate(reference.level());
        } else if (optical) {
            if (local==null) local=autoPitch;
            Rotation level = roomUp==null ? (local==null ? ID : local) : pose.level;
            // Rotate displacements around the initial eye, keeping the default eye height.
            var origin=new StereoHands.Vec(0,eyeHeight,0);
            position=position.minus(origin).rotate(level).plus(origin);
            rotation=level.multiply(rotation);
            velocity=velocity.rotate(level);
        }
        if (output.length >= 13) {
            Vec rate=pose.angularRate.rotate(rotation);
            output[7]=(float)rate.x(); output[8]=(float)rate.y(); output[9]=(float)rate.z();
            output[10]=(float)velocity.x(); output[11]=(float)velocity.y(); output[12]=(float)velocity.z();
        }
        // OpticalHands has already moved the controller into the level headset basis.
        if (local!=null) rotation=rotation.multiply(local.inverse()).normalized();
        if (optical && trimQuarters!=0)
            rotation=rotation.multiply(Rotation.fromVector(0,0,Math.toRadians(trimQuarters*.25)));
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
    boolean cinema() { return cinema; }

    private static boolean fresh(TimedPose pose, long now) {
        return pose != null && now >= pose.time() && now - pose.time() <= STALE_NS;
    }
}
