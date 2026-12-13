// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;
import org.freedesktop.monado.openxr_runtime.StereoHands.Fit;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/**
 * Adapter from Parallax StereoHands to the tracking service's HMD-frame poses.
 * Frame handling mirrors Parallax OpticalHands: fits are expressed relative to
 * the stereo camera midpoint, then axis-remapped from the capture frame
 * (+Y right, -X up, -Z forward) into the worn head-relative frame
 * (+X right, +Y up, -Z forward) via (y, -x, z) plus the matching rotation
 * conjugation, and finally chained with the runtime head pose. Acceptance
 * gates are relaxed relative to OpticalHands and reads coast through short
 * detection dropouts so the controllers do not flicker.
 */
final class Cv10KitStereoTracker {
    private static final long MAX_AGE_NS = 130_000_000L;
    // Coast window: keep republishing the last accepted ring fit (chained
    // with the current rig each frame) through short detection dropouts. The
    // native side hides controllers whose pose is older than 250ms, so a
    // 250ms read age made the hands flicker whenever a fit was missed.
    // The locator camera has a narrow FOV, so LED dropouts regularly last
    // longer than a second while the controller is still in hand; 1.2s made
    // the cubes vanish mid-swing.
    private static final long READ_AGE_NS = 2_500_000_000L;
    // Rz(-90deg): capture axes -> worn axes, (x, y, z) -> (y, -x, z).
    private static final Rotation CAPTURE_TO_RING =
            new Rotation(0, 0, -Math.sqrt(0.5), Math.sqrt(0.5));
    private static final Rotation ROLL_FLIP = new Rotation(0, 0, 1, 0);

    static volatile String lastStatus = "stereoTracker=init";

    private record Position(long ns, Vec ring, Rotation rotation, int count, double rms,
                            Vec vel, Rotation deltaRot, double deltaDtSec) {}

    private static final class Track {
        Vec previousRing;
        long previousNs;
        Position latest;
        // Reacquisition blend: predicted-minus-measured error at the moment a
        // fit returns after a coast, decayed over ~120ms so the pose glides
        // back to the measurement instead of snapping (distance jump).
        Vec blendOffset;
        Rotation blendDelta;
        long blendNs = -1;
        // Rejection counters: which gate is starving the pose chain.
        int rejGeom, rejJump, rejStrong, rejTime, accepts;
        // Latest hand-gyro snapshot (rad/s, IMU frame) and coast rotation
        // integrated from it while vision is lost.
        float gx, gy, gz;
        float ax, ay, az;
        long gyroNs;
        Rotation imuQuat = new Rotation(0, 0, 0, 1);
        Rotation coastRot;
        long coastHostNs;
        // HID-rate gyro integral (rotation vector, IMU frame), drained per
        // camera frame; bias learned while still (Mahony-style).
        Vec gyroAccum = new Vec(0, 0, 0);
        Vec gyroBias = new Vec(0, 0, 0);
        long accumLastNs;
        double accumSpanSec;
        float lastGyroMag;
        // OEM IMU calibration + Mahony bias/frozen state (ported from the
        // niceqwer55555/cv10 fork's RigOrientation, adapted to the coast
        // accumulator): fast bias lock at rest, frozen-payload detection.
        Cv10KitImuCalibrator imuCal;
        float lastRawAx, lastRawAy, lastRawAz, lastRawGx, lastRawGy, lastRawGz;
        int frozenSamples;
        float gyroMeanX, gyroMeanY, gyroMeanZ;
        float gyroDevAvg;
        int biasLockFrames;
        boolean biasLocked;
        float lastAccX, lastAccY, lastAccZ;
        int steadyFrames;
        volatile boolean biasStill;

        void update(Fit fit, long ns, Vec midpoint) {
            if (fit == null) return;
            Vec p = fit.center().minus(midpoint);
            Vec ring = new Vec(p.y(), -p.x(), p.z() - 0.055);
            if (!(ring.z() < -0.16 && ring.length() < 1.2)) {
                rejGeom++;
                return;
            }
            Vec old = previousRing;
            long oldNs = previousNs;
            if (old != null && ns <= oldNs) {
                rejTime++;
                return;
            }
            if (old != null && ns - oldNs <= MAX_AGE_NS
                    && ring.minus(old).length() > .05 + (ns - oldNs) * 8e-9) {
                rejJump++;
                return;
            }
            previousRing = ring;
            previousNs = ns;
            long gap = old == null ? Long.MAX_VALUE : ns - oldNs;
            Rotation rotation = CAPTURE_TO_RING.multiply(fit.rotation())
                    .multiply(CAPTURE_TO_RING.inverse());
            // The LED model frame is rotated 180 degrees about the ring
            // centre axis relative to the physical handle (trigger up in
            // the app instead of down). Undo it in model space; the ring
            // normal maps to the ring-frame Z axis under the conjugation.
            rotation = rotation.multiply(ROLL_FLIP);
            if (gap > MAX_AGE_NS) {
                // Strong stereo matches can stand alone. A nearby reappearance may
                // also use the last published point to confirm identity.
                Position last = latest;
                boolean strong = fit.count() >= 5 && fit.rms() <= 2.0;
                boolean nearby = last != null && ns - last.ns <= 500_000_000L
                        && ring.minus(last.ring).length() < .06
                        && fit.count() >= 4 && fit.rms() <= 2.0;
                if (!strong && !nearby) {
                    rejStrong++;
                    return;
                }
            } else {
                Position prior = latest;
                if (prior != null && prior.ns == oldNs) {
                    double dt = gap * 1e-9;
                    Vec delta = ring.minus(prior.ring);
                    double motion = Math.max(0, Math.min(1, (delta.length() - .003) / .009));
                    // Speed-adaptive smoothing: tau=30ms only for fast
                    // deliberate motion; otherwise 85ms so fit noise does
                    // not become visible jitter. Rotation speed counts too.
                    double rotSpeed = prior.rotation.errorDegrees(rotation) * Math.PI / 180.0
                            / Math.max(dt, 1e-6);
                    double tau = (motion > 0.05 || rotSpeed > 1.5) ? .030 : .085;
                    double weight = 1 - Math.exp(-dt / tau) * (1 - motion * motion);
                    ring = prior.ring.plus(delta.scale(weight));
                    rotation = prior.rotation.interpolate(rotation, weight);
                }
            }
            Vec vel = new Vec(0, 0, 0);
            Rotation deltaRot = new Rotation(0, 0, 0, 1);
            double deltaDtSec = 0;
            Position priorPos = latest;
            if (priorPos != null && ns - priorPos.ns > 50_000_000L) {
                Vec err = predictedRing(priorPos, ns).minus(ring);
                blendOffset = err.length() > 0.005 ? err : null;
                Rotation predRot = coastRot != null ? coastRot : predictedRotation(priorPos, ns);
                blendDelta = predRot.errorDegrees(rotation) > 1.0
                        ? predRot.multiply(rotation.inverse()) : null;
                blendNs = ns;
            }
            if (priorPos != null && ns > priorPos.ns && ns - priorPos.ns <= MAX_AGE_NS) {
                deltaDtSec = (ns - priorPos.ns) * 1e-9;
                Vec inst = ring.minus(priorPos.ring).scale(1.0 / deltaDtSec);
                double len = inst.length();
                if (len > 3.0) inst = inst.scale(3.0 / len);
                vel = priorPos.vel() == null
                        ? inst
                        : priorPos.vel().scale(0.5).plus(inst.scale(0.5));
                deltaRot = rotation.multiply(priorPos.rotation.inverse());
            }
            latest = new Position(ns, ring, rotation, fit.count(), fit.rms(), vel, deltaRot, deltaDtSec);
            // Complementary fusion: the gyro-integrated coast orientation is
            // pulled halfway toward each optical fit, so output orientation
            // is the fused state (smooth at HID rate, anchored by vision).
            coastRot = coastRot == null ? rotation : coastRot.interpolate(rotation, 0.5);
            coastHostNs = gyroNs;
            accepts++;
        }

        private static double effSeconds(long ageNs) {
            double age = ageNs * 1e-9;
            double tau = 0.25;
            return tau * (1 - Math.exp(-age / tau));
        }

        private static Vec predictedRing(Position p, long now) {
            long ageNs = now - p.ns();
            if (ageNs <= 0 || p.vel() == null) return p.ring();
            return p.ring().plus(p.vel().scale(effSeconds(ageNs)));
        }

        private static Rotation predictedRotation(Position p, long now) {
            long ageNs = now - p.ns();
            if (ageNs <= 0 || p.deltaDtSec() <= 0 || p.deltaRot() == null) return p.rotation();
            double frac = Math.min(effSeconds(ageNs) / p.deltaDtSec(), 3.0);
            Rotation scaled = new Rotation(0, 0, 0, 1).interpolate(p.deltaRot(), frac);
            return scaled.multiply(p.rotation()).normalized();
        }

        // Prediction (dead-reckoning) runs only while tracking is lost, i.e.
        // the caller passes predict=true only for frames without a fit.
        // The reacquisition blend applies on top of measured poses too.
        Position read(long now, boolean predict) {
            Position p = latest;
            if (p == null || now < p.ns) return null;
            // While tracking is lost, never expire as long as the caller
            // keeps predicting (it gates on fresh hand HID): gyro+gravity
            // coast below keeps orientation bounded, position freezes.
            if (!predict && now - p.ns > READ_AGE_NS) return null;
            long ageNs = now - p.ns;
            Vec ring = p.ring();
            Rotation rot = p.rotation();
            boolean predicting = predict && ageNs > 0;
            if (predicting) {
                // Position: integrate last smoothed velocity with exponential
                // decay (tau=250ms): bounded coast, then freeze.
                ring = predictedRing(p, now);
                rot = predictedRotation(p, now);
            }
            // Fused orientation: always drain the HID-rate gyro integral
            // into the coast state (bias-corrected, IMU -> handle -> ring),
            // even when a fit landed this frame; optical fits pull the
            // state back in update(). Sub-deadband turns hold the pose
            // (OEM predictor rule) so residual bias cannot creep at rest.
            // Accelerometer gravity then corrects roll/pitch drift
            // (Mahony-style, gain reduced while moving).
            {
                Vec accum;
                double span;
                float gyroMag;
                boolean still;
                synchronized (this) {
                    accum = gyroAccum;
                    gyroAccum = new Vec(0, 0, 0);
                    span = accumSpanSec;
                    accumSpanSec = 0;
                    gyroMag = lastGyroMag;
                    still = biasStill;
                }
                if (coastRot != null && accum.length() > 0.004) {
                    Vec wRing = accum.rotate(imuQuat).rotate(coastRot);
                    double len = wRing.length();
                    if (len > 0.6) wRing = wRing.scale(0.6 / len);
                    Rotation delta = Rotation.fromVector(wRing.x(), wRing.y(), wRing.z());
                    coastRot = delta.multiply(coastRot).normalized();
                    coastHostNs = gyroNs;
                    double amag = Math.sqrt(ax * ax + ay * ay + az * az);
                    if (amag > 8.3 && amag < 11.3) {
                        Vec aRing = new Vec(ax, ay, az).rotate(imuQuat).rotate(coastRot);
                        Vec aUnit = aRing.scale(1.0 / amag);
                        Vec up = new Vec(0, 1, 0);
                        Vec axis = aUnit.cross(up);
                        double axisLen = axis.length();
                        if (axisLen > 1e-6) {
                            double ang = Math.acos(Math.max(-1.0, Math.min(1.0, aUnit.y())));
                            double kp = gyroMag > 1.0 ? 0.0 : (still ? 1.2 : 0.3);
                            double corrected = Math.min(ang, kp * Math.max(span, 0.001));
                            double k = Math.sin(corrected / 2) / axisLen;
                            Rotation corr = Rotation.fromVector(
                                    axis.x() * k, axis.y() * k, axis.z() * k);
                            coastRot = corr.multiply(coastRot).normalized();
                        }
                    }
                    rot = coastRot;
                }
            }
            if (blendOffset != null || blendDelta != null) {
                double d = Math.max(0, (now - blendNs) * 1e-9);
                double decay = Math.exp(-d / 0.12);
                if (decay < 0.01) {
                    blendOffset = null;
                    blendDelta = null;
                } else {
                    if (blendOffset != null) ring = ring.plus(blendOffset.scale(decay));
                    if (blendDelta != null) {
                        Rotation scaled = new Rotation(0, 0, 0, 1).interpolate(blendDelta, decay);
                        rot = scaled.multiply(rot).normalized();
                    }
                }
            }
            if (!predicting && ring == p.ring() && rot == p.rotation()) return p;
            return new Position(now, ring, rot, p.count(), p.rms(), p.vel(), p.deltaRot(), p.deltaDtSec());
        }
    }

    private final StereoHands tracker;
    private final Track left = new Track();
    private final Track right = new Track();
    private final Vec midpoint;
    private int frames;
    private int hitsLeft;
    private int hitsRight;
    private int predLeft;
    private int predRight;
    private long detectNs;
    private int detectCount;
    private float gyroLx, gyroLy, gyroLz, gyroRx, gyroRy, gyroRz;
    private float accLx, accLy, accLz, accRx, accRy, accRz;
    private long gyroLNs, gyroRNs;

    /** HID-rate integration (called from the HID thread per report). */
    void accumulateGyro(boolean right, float x, float y, float z,
            float ax_, float ay_, float az_, long hostNs) {
        Track t = right ? this.right : this.left;
        synchronized (t) {
            if (t.imuCal != null) {
                float[] c = t.imuCal.gyro(x, y, z);
                x = c[0]; y = c[1]; z = c[2];
                c = t.imuCal.accel(ax_, ay_, az_);
                ax_ = c[0]; ay_ = c[1]; az_ = c[2];
            }
            double dt = t.accumLastNs == 0 ? 0
                    : Math.min(Math.max((hostNs - t.accumLastNs) * 1e-9, 0.0), 0.05);
            t.accumLastNs = hostNs;
            t.gx = x; t.gy = y; t.gz = z;
            t.ax = ax_; t.ay = ay_; t.az = az_;
            t.gyroNs = hostNs;
            double gm = Math.sqrt(x * x + y * y + z * z);
            t.lastGyroMag = (float) gm;
            double am = Math.sqrt(ax_ * ax_ + ay_ * ay_ + az_ * az_);
            if (dt <= 0) return;
            // Frozen payload: identical consecutive samples mean the firmware
            // is replaying a stale vector; integrating it would spin the hand.
            double rawDelta = Math.sqrt(
                    (ax_ - t.lastRawAx) * (ax_ - t.lastRawAx)
                            + (ay_ - t.lastRawAy) * (ay_ - t.lastRawAy)
                            + (az_ - t.lastRawAz) * (az_ - t.lastRawAz)
                            + (x - t.lastRawGx) * (x - t.lastRawGx)
                            + (y - t.lastRawGy) * (y - t.lastRawGy)
                            + (z - t.lastRawGz) * (z - t.lastRawGz));
            t.lastRawAx = ax_; t.lastRawAy = ay_; t.lastRawAz = az_;
            t.lastRawGx = x; t.lastRawGy = y; t.lastRawGz = z;
            t.frozenSamples = rawDelta < 0.02 ? Math.min(t.frozenSamples + 1, 10000) : 0;
            boolean imuFrozen = t.frozenSamples > 50;
            // Constant-vector bias lock (fork's RigOrientation): near-zero
            // gyro variance at 1 g means a fixed zero offset, not motion.
            float kMean = 0.02f;
            t.gyroMeanX += kMean * (x - t.gyroMeanX);
            t.gyroMeanY += kMean * (y - t.gyroMeanY);
            t.gyroMeanZ += kMean * (z - t.gyroMeanZ);
            float dev = (float) ((Math.abs(x - t.gyroMeanX) + Math.abs(y - t.gyroMeanY)
                    + Math.abs(z - t.gyroMeanZ)) / 3.0);
            t.gyroDevAvg += kMean * (dev - t.gyroDevAvg);
            boolean accelIsGravity = am > 8.3 && am < 11.3;
            boolean biasStillNow = accelIsGravity && t.gyroDevAvg < 0.004 && gm < 0.06;
            t.biasStill = biasStillNow;
            t.biasLockFrames = biasStillNow ? Math.min(t.biasLockFrames + 1, 4000) : 0;
            if (t.biasLockFrames >= 25) {
                t.gyroBias = new Vec(t.gyroMeanX, t.gyroMeanY, t.gyroMeanZ);
                t.biasLocked = true;
            } else if (!biasStillNow) {
                t.biasLocked = false;
            }
            // Steady-state slow bias tracking (Huawei Gyro_Cali equivalent).
            double accDelta = Math.sqrt(
                    (ax_ - t.lastAccX) * (ax_ - t.lastAccX)
                            + (ay_ - t.lastAccY) * (ay_ - t.lastAccY)
                            + (az_ - t.lastAccZ) * (az_ - t.lastAccZ));
            t.lastAccX = ax_; t.lastAccY = ay_; t.lastAccZ = az_;
            boolean steady = Math.abs(am - 9.80665) < 0.4 && accDelta < 2.0 && gm < 0.15;
            t.steadyFrames = steady ? Math.min(t.steadyFrames + 1, 1000) : 0;
            if (t.steadyFrames >= 40 && t.biasLockFrames < 25) {
                float a = t.steadyFrames < 200 ? 0.05f : 0.01f;
                t.gyroBias = t.gyroBias.plus(
                        new Vec(x, y, z).minus(t.gyroBias).scale(a));
            }
            if (imuFrozen) return;
            Vec eff = new Vec(x - t.gyroBias.x(), y - t.gyroBias.y(), z - t.gyroBias.z());
            double em = eff.length();
            if (em > 10.0) eff = eff.scale(10.0 / em);
            t.gyroAccum = t.gyroAccum.plus(eff.scale(dt));
            t.accumSpanSec += dt;
        }
    }

    void setGyro(boolean right, float x, float y, float z,
            float ax_, float ay_, float az_, long hostNs) {
        if (right) {
            gyroRx = x; gyroRy = y; gyroRz = z; gyroRNs = hostNs;
            accRx = ax_; accRy = ay_; accRz = az_;
        } else {
            gyroLx = x; gyroLy = y; gyroLz = z; gyroLNs = hostNs;
            accLx = ax_; accLy = ay_; accLz = az_;
        }
    }

    static final class Result {
        Cv10KitReport.HmdPose left;
        Cv10KitReport.HmdPose right;
    }

    Cv10KitStereoTracker(byte[] locatorCalibration, byte[] handTemplate,
            Cv10KitCalibration.HandCalibration leftCal, Cv10KitCalibration.HandCalibration rightCal)
            throws IOException {
        tracker = new StereoHands(locatorCalibration, handTemplate);
        var cameras = Cv10KitCalibration.locatorCameras(locatorCalibration);
        double[] a = cameras[0].tbc, b = cameras[1].tbc;
        midpoint = new Vec((a[4] + b[4]) / 2, (a[5] + b[5]) / 2, (a[6] + b[6]) / 2);
        if (leftCal != null) {
            double[] q = leftCal.imuToHandle;
            left.imuQuat = new Rotation(q[0], q[1], q[2], q[3]).normalized();
            if (leftCal.imu != null) {
                left.imuCal = new Cv10KitImuCalibrator(leftCal.imu.gyroScale,
                        leftCal.imu.gyroMisalignment, leftCal.imu.gyroBias,
                        leftCal.imu.accelScale, leftCal.imu.accelMisalignment,
                        leftCal.imu.accelBias, leftCal.imu.gyroToAccel);
            }
        }
        if (rightCal != null) {
            double[] q = rightCal.imuToHandle;
            right.imuQuat = new Rotation(q[0], q[1], q[2], q[3]).normalized();
            if (rightCal.imu != null) {
                right.imuCal = new Cv10KitImuCalibrator(rightCal.imu.gyroScale,
                        rightCal.imu.gyroMisalignment, rightCal.imu.gyroBias,
                        rightCal.imu.accelScale, rightCal.imu.accelMisalignment,
                        rightCal.imu.accelBias, rightCal.imu.gyroToAccel);
            }
        }
    }

    Result update(Cv10KitReport.StereoFrame frame, Cv10KitReport.HmdPose rigHmd) {
        Result result = new Result();
        long ns = frame.frame.deviceNs;
        StereoHands.Pair pair;
        long detectStart = System.nanoTime();
        try {
            // StereoHands flood-fill consumes its input buffers; pass copies.
            pair = tracker.detect((byte[]) frame.camera0.clone(), (byte[]) frame.camera1.clone(), ns);
        } catch (RuntimeException failure) {
            lastStatus = "stereoTracker=error " + failure;
            return result;
        }
        detectNs += System.nanoTime() - detectStart;
        detectCount++;
        frames++;
        left.update(pair.left(), ns, midpoint);
        right.update(pair.right(), ns, midpoint);
        if (pair.left() != null) hitsLeft++;
        if (pair.right() != null) hitsRight++;
        // Coast never expires while hand HID is fresh (gyro timestamp from
        // the hands thread); with no HID the predicted pose must not stick.
        long hostNow = System.nanoTime();
        boolean gyroFreshL = left.gyroNs > 0 && hostNow - left.gyroNs < 1_000_000_000L;
        boolean gyroFreshR = right.gyroNs > 0 && hostNow - right.gyroNs < 1_000_000_000L;
        Position lp = (pair.left() == null && !gyroFreshL) ? null : left.read(ns, pair.left() == null);
        Position rp = (pair.right() == null && !gyroFreshR) ? null : right.read(ns, pair.right() == null);
        if (pair.left() == null && lp != null) predLeft++;
        if (pair.right() == null && rp != null) predRight++;
        if (lp != null) result.left = chain(lp, rigHmd);
        if (rp != null) result.right = chain(rp, rigHmd);
        lastStatus = "stereoTracker=frames" + frames + " hitsL=" + hitsLeft + " hitsR=" + hitsRight
                + (detectCount > 0 ? " dt=" + Math.round(detectNs / detectCount / 1e6) + "ms" : "")
                + (lp != null ? " L" + lp.count() + "@" + Math.round(lp.rms() * 10) : "")
                + (rp != null ? " R" + rp.count() + "@" + Math.round(rp.rms() * 10) : "")
                + " pred=" + predLeft + "/" + predRight
                + " acc=" + left.accepts + "/" + right.accepts
                + " rejG=" + left.rejGeom + "/" + right.rejGeom
                + " rejJ=" + left.rejJump + "/" + right.rejJump
                + " rejS=" + left.rejStrong + "/" + right.rejStrong
                + " rejT=" + left.rejTime + "/" + right.rejTime
                + " tSpots=" + (StereoHands.dbgSpotsCalls > 0 ? StereoHands.dbgSpotsNs / StereoHands.dbgSpotsCalls / 1_000_000 : 0)
                + " tTri=" + (StereoHands.dbgSpotsCalls > 0 ? StereoHands.dbgTriNs / StereoHands.dbgSpotsCalls / 1_000_000 : 0)
                + " tSearch=" + (StereoHands.dbgSpotsCalls > 0 ? StereoHands.dbgSearchNs / StereoHands.dbgSpotsCalls / 1_000_000 : 0)
                + " tFollow=" + (StereoHands.dbgSpotsCalls > 0 ? StereoHands.dbgFollowNs / StereoHands.dbgSpotsCalls / 1_000_000 : 0)
                + " gpu=" + (StereoHands.dbgGpuActive ? 1 : 0)
                + " gpuScore=" + (StereoHands.dbgGpuScoreActive ? 1 : 0)
                + " gScoreMs=" + (Cv10GpuScore.dbgCalls > 0 ? Cv10GpuScore.dbgNs / Cv10GpuScore.dbgCalls / 1_000_000 : 0)
                + " gUp=" + (Cv10GpuSpots.dbgCalls > 0 ? Cv10GpuSpots.dbgUpNs / Cv10GpuSpots.dbgCalls / 1_000_000 : 0)
                + " gDisp=" + (Cv10GpuSpots.dbgCalls > 0 ? Cv10GpuSpots.dbgDispNs / Cv10GpuSpots.dbgCalls / 1_000_000 : 0)
                + " gRead=" + (Cv10GpuSpots.dbgCalls > 0 ? Cv10GpuSpots.dbgReadNs / Cv10GpuSpots.dbgCalls / 1_000_000 : 0)
                + " gScan=" + (Cv10GpuSpots.dbgCalls > 0 ? Cv10GpuSpots.dbgScanNs / Cv10GpuSpots.dbgCalls / 1_000_000 : 0);
        return result;
    }

    private static Cv10KitReport.HmdPose chain(Position position, Cv10KitReport.HmdPose rig) {
        Rotation rigRot = new Rotation(rig.qx, rig.qy, rig.qz, rig.qw);
        Vec rotated = position.ring.rotate(rigRot);
        Rotation combined = rigRot.multiply(position.rotation);
        return Cv10KitReport.HmdPose.of(
                (float) (rig.x + rotated.x()), (float) (rig.y + rotated.y()), (float) (rig.z + rotated.z()),
                (float) combined.x(), (float) combined.y(), (float) combined.z(), (float) combined.w());
    }
}
