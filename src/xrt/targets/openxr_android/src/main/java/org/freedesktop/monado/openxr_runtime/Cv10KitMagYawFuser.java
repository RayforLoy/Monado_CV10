package org.freedesktop.monado.openxr_runtime;

/**
 * Self-calibrating magnetometer yaw fusion for the CV10 controller, modelled on the OEM
 * {@code libVR6Dof.so!ARVR_CONTROLLER::ComplementaryFilter::GpeAhrs} / "PoseWithMagCalibration"
 * path. Pure Java, no Android/native dependency, driven by {@code MagYawSelfTest} on the JVM.
 *
 * <h2>Why this exists</h2>
 * The controller's 6-axis IMU integrates gyro rate for yaw. After bias learning a small residual
 * rate (~0.005 rad/s, see Cv10KitTrackingService's "18 deg/min of yaw drift" comment) integrates
 * into a steadily rotating controller. Pitch/roll are corrected by the accelerometer, but yaw has
 * no absolute reference without a magnetometer. The OEM PC library fixes exactly this with a
 * geomagnetic AHRS ({@code GpeAhrs}) fed by the compass sample that the HID also carries
 * ({@code magn:x,y,z,magAccuracy} in {@code Hmd.dll}).
 *
 * <h2>Why self-calibration (no hard-coded scale)</h2>
 * The CV10 HID exposes the magnetometer as three UNSIGNED 16-bit words at report offsets
 * 0x11/0x13/0x15 with no documented sign or scale. Rather than guess those numbers, this class
 * calibrates them ONLINE. It fits the full 3x3 soft-iron ellipsoid from the sample covariance:
 * with {@code c} the hard-iron centre ({@code (max+min)/2} / running mean) and {@code S} the
 * soft-iron matrix, samples of a rotating compass lie on {@code (m-c) = S * unitSphere}, so the
 * covariance {@code Σ = E[(m-c)(m-c)^T] ∝ S·S^T}. A symmetric eigendecomposition
 * {@code Σ = V·diag(λ)·V^T} yields the whitening {@code W = Σ^-1/2 = V·diag(1/√λ)·V^T}:
 * {@code b = W·(m-c)} maps the ellipsoid back to a sphere. The symmetric square root (rather
 * than a triangular Cholesky factor) keeps the corrected magnitude well-conditioned across
 * attitudes, which the anomaly gate relies on. Crucially {@code Σ}'s off-diagonal terms capture
 * the CROSS-AXIS misalignment that the old per-axis min/max soft-iron (diagonal only) could not.
 *
 * <h2>Fallback</h2>
 * When the hand only yaws about a level axis, only two body axes show spread and the covariance
 * is rank-deficient — a 3x3 ellipsoid is not identifiable. In that case the code falls back to
 * the original diagonal (per-axis radius) soft-iron, which is still useful for a level compass.
 * The full matrix is used only once all three axes vary enough for a stable Cholesky.
 *
 * <h2>Gain schedule (OEM GetAdaptiveGain)</h2>
 * A hard "still-only" gate is what makes a controller "keep drifting": during play the hand is
 * never still, so a residual gyro bias integrates with NO counteracting correction at all. This
 * class applies an ADAPTIVE gain instead — full gain near rest, reduced but STILL NONZERO during
 * normal motion, cut off only under violent rotation ({@code >3 rad/s}) where AHRS fusion is not
 * trustworthy. That continuously bleeds off the residual rate the still-only bias learner cannot
 * remove. The latched reference is FIXED after the first valid reading — it must NOT be
 * re-centred toward the current reading, or the accumulated drift becomes the "new north" and can
 * never be caught up (a second cause of endless drift).
 *
 * <h2>What it does NOT do</h2>
 * It never writes absolute yaw from a single magnetic reading (indoor magnetic anomalies would
 * snap the controller): it only applies a SMALL, gated, adaptive corrective rate toward the
 * geomagnetic heading. Disabling it leaves the existing gyro-only yaw untouched, so this is an
 * additive, switchable fix.
 */
public final class Cv10KitMagYawFuser {

    /** Number of samples before the hard/soft-iron estimate is considered usable. */
    private final int warmupSamples;

    /** Gyro rate (rad/s) below which the magnetic correction runs at FULL gain. */
    private final float stillGyroRad;

    /** Maximum correction rate (rad/s) applied per second — deliberately tiny to avoid snapping. */
    private final float maxCorrectionRadPerSec;

    /** Above this gyro rate (rad/s) the hand is rotating too fast for AHRS fusion: skip correction. */
    private static final float FAST_GYRO_CUTOFF = 3.0f;

    /** Gain floor during vigorous (but sub-cutoff) motion, so drift is still bled off. */
    private static final float MOTION_GAIN_FLOOR = 0.20f;

    /**
     * Sign of the world-frame yaw correction. -1 (default) drives an estimated yaw that drifted
     * +delta back toward zero; +1 flips it. Exposed because it depends on the quaternion
     * multiplication convention of the caller (the OEM code has the same convention caveat),
     * and a wrong sign can be fixed on device with one property, no rebuild.
     */
    private volatile float sign = -1f;

    /** Acceptable field-magnitude window, relative to the running median length (0.7..1.3). */
    private final float magLo, magHi;

    // Per-axis running extrema (raw unsigned words) for the hard-iron centre and the diagonal
    // soft-iron fallback / spread check.
    private float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
    private float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
    private float minZ = Float.POSITIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
    private int samples;

    // Incremental (Welford) mean and covariance of the raw words for the full 3x3 soft-iron fit.
    private final double[] mean = new double[3];
    private final double[][] cov = new double[3][3];   // sum of outer products about the mean
    // Symmetric whitening W = Σ^-1/2 (row-major 3x3). Symmetric (not Cholesky) whitening maps
    // any direction of the true field to the SAME length, which keeps the magnitude anomaly
    // gate well-conditioned; a triangular factor L^-1 would make length direction-dependent.
    private final double[] whitener = new double[9];
    private boolean fullRank;                           // true when W is usable (3-axis spread)

    /** Smoothed field length, for anomaly rejection (raw words, pre-calibration). */
    private float fieldLen = Float.NaN;

    /** Smoothed whitened field length, for anomaly rejection once calibrated. */
    private float fieldLenCal = Float.NaN;

    /** Whether calibration has collected enough spread to be trusted. */
    private boolean calibrated;

    public Cv10KitMagYawFuser() {
        this(600, 0.05f, 0.25f, 0.70f, 1.30f);
    }

    public Cv10KitMagYawFuser(int warmupSamples, float stillGyroRad,
                              float maxCorrectionRadPerSec, float magLo, float magHi) {
        this.warmupSamples = warmupSamples;
        this.stillGyroRad = stillGyroRad;
        this.maxCorrectionRadPerSec = maxCorrectionRadPerSec;
        this.magLo = magLo;
        this.magHi = magHi;
    }

    /**
     * Feed one magnetometer sample (raw words) to update the online hard/soft-iron estimate.
     * Call this on EVERY sample, moving or not — the extrema and covariance need attitude
     * diversity to converge, and a moving hand supplies that diversity.
     *
     * @param mx,my,mz raw unsigned magnetometer words from Cv10KitReport.Hand
     */
    public void observe(float mx, float my, float mz) {
        if (!Float.isFinite(mx) || !Float.isFinite(my) || !Float.isFinite(mz)) return;
        if (mx < minX) minX = mx;
        if (mx > maxX) maxX = mx;
        if (my < minY) minY = my;
        if (my > maxY) maxY = my;
        if (mz < minZ) minZ = mz;
        if (mz > maxZ) maxZ = mz;
        samples++;

        // Welford incremental mean + scatter matrix (cov = Σ/(n-1)).
        double[] x = {mx, my, mz};
        if (samples == 1) {
            mean[0] = x[0]; mean[1] = x[1]; mean[2] = x[2];
        } else {
            double[] d = new double[3], d2 = new double[3];
            for (int i = 0; i < 3; i++) {
                d[i] = x[i] - mean[i];
                mean[i] += d[i] / samples;
                d2[i] = x[i] - mean[i];
            }
            for (int i = 0; i < 3; i++)
                for (int j = 0; j < 3; j++)
                    cov[i][j] += d[i] * d2[j];
        }

        float len = (float) Math.sqrt((double) mx * mx + my * my + mz * mz);
        if (Float.isFinite(len)) {
            fieldLen = Float.isNaN(fieldLen) ? len : fieldLen + 0.01f * (len - fieldLen);
        }

        // Calibration is usable once we have enough samples AND the field shows real spread.
        // A hand that yaws in place varies only the two horizontal body axes; the vertical axis
        // stays constant, so requiring all three to vary would never calibrate a level compass.
        // Two axes -> calibrated via the diagonal fallback; three axes -> full 3x3 ellipsoid.
        if (samples >= warmupSamples) {
            float sx = maxX - minX, sy = maxY - minY, sz = maxZ - minZ;
            float floor = Math.max(sx, Math.max(sy, sz)) * 0.10f;
            int varied = (sx > floor ? 1 : 0) + (sy > floor ? 1 : 0) + (sz > floor ? 1 : 0);
            calibrated = varied >= 2;
            fullRank = updateWhitener(samples);
        }

        // Track the HARD-IRON-CORRECTED field strength |m - centre| once calibrated. This is the
        // physical total field magnitude (raw words are dominated by the ~32768 unsigned offset,
        // which carries no magnetic information). Using the corrected magnitude — not the
        // whitened magnitude, which varies with attitude because Σ is only an estimate — makes
        // nearby-magnet detection well-conditioned for both the diagonal and full-3x3 paths.
        if (calibrated) {
            double dx = mx - mean[0], dy = my - mean[1], dz = mz - mean[2];
            float l = (float) Math.sqrt(dx*dx + dy*dy + dz*dz);
            if (Float.isFinite(l) && l > 1e-6f)
                fieldLenCal = Float.isNaN(fieldLenCal) ? l : fieldLenCal + 0.01f * (l - fieldLenCal);
        }
    }

    /**
     * Compute the symmetric whitening W = Σ^-1/2 from Σ = cov/(n-1) via Jacobi eigendecomposition
     * of the 3x3 symmetric covariance: Σ = V·diag(λ)·V^T, then W = V·diag(1/√λ)·V^T. Requires
     * all three axes to have meaningful spread; a rank-deficient (level-compass) covariance
     * returns false and the diagonal fallback is used instead.
     */
    private boolean updateWhitener(int n) {
        if (n < 2) return false;
        double inv = 1.0 / (n - 1);
        double s00 = cov[0][0]*inv, s01 = cov[0][1]*inv, s02 = cov[0][2]*inv;
        double s11 = cov[1][1]*inv, s12 = cov[1][2]*inv, s22 = cov[2][2]*inv;
        if (!Double.isFinite(s00) || !Double.isFinite(s11) || !Double.isFinite(s22)) return false;
        // Require each axis to carry at least 10% of the largest spread — a rank-deficient
        // covariance (e.g. yaw-only level sweeps) cannot identify a full 3x3 ellipsoid.
        double peak = Math.max(Math.sqrt(s00), Math.max(Math.sqrt(s11), Math.sqrt(s22)));
        double floor = peak * 0.10;
        if (Math.sqrt(s00) < floor || Math.sqrt(s11) < floor || Math.sqrt(s22) < floor) return false;

        double[][] a = {{s00, s01, s02}, {s01, s11, s12}, {s02, s12, s22}};
        double[][] v = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        // Cyclic Jacobi sweeps: annihilate off-diagonal entries by plane rotations.
        for (int sweep = 0; sweep < 24; sweep++) {
            double max = 0; int p = 0, q = 1;
            for (int i = 0; i < 3; i++) for (int j = i+1; j < 3; j++) {
                double av = Math.abs(a[i][j]);
                if (av > max) { max = av; p = i; q = j; }
            }
            if (max < 1e-12 * peak) break;
            double app = a[p][p], aqq = a[q][q], apq = a[p][q];
            double tau = (aqq - app) / (2 * apq);
            double t = (tau >= 0 ? 1 : -1) / (Math.abs(tau) + Math.sqrt(1 + tau*tau));
            double c = 1 / Math.sqrt(1 + t*t), s = t*c;
            for (int k = 0; k < 3; k++) {
                double akp = a[k][p], akq = a[k][q];
                a[k][p] = a[p][k] = c*akp - s*akq;
                a[k][q] = a[q][k] = s*akp + c*akq;
                double vkp = v[k][p], vkq = v[k][q];
                v[k][p] = c*vkp - s*vkq;
                v[k][q] = s*vkp + c*vkq;
            }
        }
        double l0 = a[0][0], l1 = a[1][1], l2 = a[2][2];
        double eigenFloor = peak * 1e-6;
        if (!(l0 > eigenFloor) || !(l1 > eigenFloor) || !(l2 > eigenFloor)) return false;
        if (!Double.isFinite(l0) || !Double.isFinite(l1) || !Double.isFinite(l2)) return false;
        double inv0 = 1/Math.sqrt(l0), inv1 = 1/Math.sqrt(l1), inv2 = 1/Math.sqrt(l2);
        // W = V·diag(1/√λ)·V^T
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            double w = v[i][0]*inv0*v[j][0] + v[i][1]*inv1*v[j][1] + v[i][2]*inv2*v[j][2];
            if (!Double.isFinite(w)) return false;
            whitener[i*3 + j] = w;
        }
        return true;
    }

    /**
     * Map a raw reading to the soft-iron-corrected domain. Symmetric whitening W=Σ^-1/2
     * (cross-axis included) when the ellipsoid is identifiable, else diagonal fallback.
     */
    private float[] whiten(float mx, float my, float mz) {
        if (fullRank) {
            double d0 = mx - mean[0], d1 = my - mean[1], d2 = mz - mean[2];
            double b0 = whitener[0]*d0 + whitener[1]*d1 + whitener[2]*d2;
            double b1 = whitener[3]*d0 + whitener[4]*d1 + whitener[5]*d2;
            double b2 = whitener[6]*d0 + whitener[7]*d1 + whitener[8]*d2;
            if (Double.isFinite(b0) && Double.isFinite(b1) && Double.isFinite(b2))
                return new float[] {(float) b0, (float) b1, (float) b2};
            return null;
        }
        float cx = 0.5f*(minX+maxX), cy = 0.5f*(minY+maxY), cz = 0.5f*(minZ+maxZ);
        float rx = 0.5f*(maxX-minX), ry = 0.5f*(maxY-minY), rz = 0.5f*(maxZ-minZ);
        if (rx < 1e-3f || ry < 1e-3f || rz < 1e-3f) return null;
        return new float[] {(mx-cx)/rx, (my-cy)/ry, (mz-cz)/rz};
    }

    /** Whether the full 3x3 soft-iron ellipsoid is being used (else diagonal fallback). */
    public boolean fullEllipsoid() { return calibrated && fullRank; }

    /**
     * Compute a small yaw-correction rate (rad/s, world frame) that pulls the integrated yaw
     * toward the latched geomagnetic heading. Returns 0 only when calibration is invalid, the
     * field magnitude is anomalous, inputs are non-finite, or the hand is rotating violently.
     * Otherwise the correction is ADAPTIVE: full gain near rest, reduced (nonzero) gain during
     * normal motion. The caller integrates this rate alongside the gyro; capped and gated, it
     * bleeds off slow drift during play without visible snapping.
     *
     * <p>Frame convention matches Cv10KitTrackingService: the published quaternion maps body to
     * world with world +Y up, and "yaw" is rotation about world +Y. Gravity-free magnetic north
     * is derived from the horizontal projection of the soft-iron-corrected field.</p>
     *
     * @param qx,qy,qz,qw current body->world orientation (x,y,z,w)
     * @param mx,my,mz    raw magnetometer words at this instant
     * @param gx,gy,gz    body-frame gyro rate (rad/s), for the adaptive gain schedule
     * @return world-frame yaw correction rate (rad/s), nonzero whenever safe to apply
     */
    public float correction(float qx, float qy, float qz, float qw,
                            float mx, float my, float mz,
                            float gx, float gy, float gz) {
        if (!calibrated) return 0f;
        if (!Float.isFinite(qx) || !Float.isFinite(qy) || !Float.isFinite(qz) || !Float.isFinite(qw))
            return 0f;
        if (!Float.isFinite(mx) || !Float.isFinite(my) || !Float.isFinite(mz)) return 0f;
        if (!Float.isFinite(gx) || !Float.isFinite(gy) || !Float.isFinite(gz)) return 0f;

        // Adaptive gain (OEM GetAdaptiveGain): do NOT gate the correction off just because the
        // hand is moving — playing always moves the hand, and a residual gyro bias then
        // integrates unchecked (the "keeps drifting" symptom). Instead scale the correction:
        // full gain when still, a reduced but nonzero floor during motion, and none at all only
        // under violent rotation where the magnetic attitude estimate is unreliable.
        float gyroMag = (float) Math.sqrt((double) gx * gx + gy * gy + gz * gz);
        if (gyroMag > FAST_GYRO_CUTOFF) return 0f;
        float gain = 1.0f;
        if (gyroMag > stillGyroRad) {
            float t = (gyroMag - stillGyroRad) / (FAST_GYRO_CUTOFF - stillGyroRad);
            gain = 1.0f - t * (1.0f - MOTION_GAIN_FLOOR);
        }

        // Hard-iron removal + full (or diagonal) soft-iron whitening to a unit sphere.
        float[] b = whiten(mx, my, mz);
        if (b == null) return 0f;
        float bx = b[0], by = b[1], bz = b[2];

        // Field sanity: reject local magnetic anomalies (motors, magnets) whose total field
        // magnitude departs strongly from the learned baseline. Compare the hard-iron-corrected
        // magnitude |m - centre| (same domain as the baseline learned in observe), which is
        // independent of the soft-iron whitening and stable across attitudes.
        double dcx = mx - mean[0], dcy = my - mean[1], dcz = mz - mean[2];
        float corrLen = (float) Math.sqrt(dcx*dcx + dcy*dcy + dcz*dcz);
        if (!Float.isFinite(fieldLenCal) || fieldLenCal <= 1e-3f) return 0f;
        // The corrected magnitude varies with attitude under soft iron (up to ~40% on a strongly
        // sheared ellipsoid), so widen the anomaly window here. A real nearby magnet still changes
        // it by multiples, far outside [0.56, 1.5]; only gross anomalies are rejected.
        float lo = magLo * 0.80f, hi = magHi * 1.15f;
        if (corrLen < fieldLenCal * lo || corrLen > fieldLenCal * hi) return 0f;

        // Rotate the corrected field into the WORLD frame using the current attitude.
        float[] world = rotateByQuat(qx, qy, qz, qw, bx, by, bz);
        // Horizontal (world X/Z) projection: magnetic north direction in the ground plane.
        float hx = world[0], hz = world[2];
        float hmag = (float) Math.sqrt((double) hx * hx + hz * hz);
        if (hmag < 0.15f) return 0f; // near vertical field -> heading ill-conditioned (high latitude)
        hx /= hmag; hz /= hmag;

        // The horizontal field should be a FIXED world direction when the controller is still.
        // Its X component encodes the heading error relative to the latched reference. We latch
        // the first valid horizontal heading as the reference and drive the difference to zero.
        if (Float.isNaN(refHx)) {
            refHx = hx; refHz = hz;
            return 0f;
        }
        // Signed angle from reference (hx,hz) to current (hx,hz) about world +Y.
        // cross_y = ref_z*cur_x - ref_x*cur_z ; dot = ref·cur (both unit in XZ).
        float crossY = refHz * hx - refHx * hz;
        float dot = refHx * hx + refHz * hz;
        float err = (float) Math.atan2(crossY, dot); // (-pi, pi]

        // err is the field's rotation about world +Y from the latched reference. If the
        // controller's estimated yaw drifted +delta while the physical heading held, the field
        // appears rotated +delta (R_est = Ry(delta)*R_true), so the correction must be -delta.
        // sign (-1 by default) applies that; a wrong convention is fixed on device via setprop.
        // The reference is FIXED: never fold the current reading back into it, otherwise the
        // accumulated drift is absorbed as the new north and can never be pulled back.
        // Apply the adaptive motion gain to the error so drift keeps bleeding off during play.
        float rate = clamp(sign * err * 0.5f * gain, -maxCorrectionRadPerSec, maxCorrectionRadPerSec);
        return rate;
    }

    /** Latched horizontal magnetic reference (world X/Z), NaN until first valid reading. */
    private float refHx = Float.NaN, refHz = Float.NaN;

    /** Rotate a body-frame vector into the world frame by quaternion q (body->world). */
    private static float[] rotateByQuat(float qx, float qy, float qz, float qw,
                                        float vx, float vy, float vz) {
        // t = 2 * (q_vec x v); v' = v + q_w*t + (q_vec x t)
        float tx = 2f * (qy * vz - qz * vy);
        float ty = 2f * (qz * vx - qx * vz);
        float tz = 2f * (qx * vy - qy * vx);
        return new float[] {
                vx + qw * tx + (qy * tz - qz * ty),
                vy + qw * ty + (qz * tx - qx * tz),
                vz + qw * tz + (qx * ty - qy * tx)
        };
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public boolean calibrated() { return calibrated; }
    public int samples() { return samples; }
    public void setSign(float s) { this.sign = s >= 0f ? 1f : -1f; }
    public float sign() { return sign; }

    /** Reset calibration and latched reference (call on recenter / session restart). */
    public void reset() {
        minX = minY = minZ = Float.POSITIVE_INFINITY;
        maxX = maxY = maxZ = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < 3; i++) { mean[i] = 0; for (int j = 0; j < 3; j++) cov[i][j] = 0; }
        for (int i = 0; i < 9; i++) whitener[i] = 0;
        fullRank = false;
        samples = 0;
        fieldLen = Float.NaN;
        fieldLenCal = Float.NaN;
        calibrated = false;
        refHx = Float.NaN; refHz = Float.NaN;
    }
}
