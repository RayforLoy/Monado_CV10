package org.freedesktop.monado.openxr_runtime;

/**
 * Gyro-based pose extrapolation with the OEM anti-drift guard, ported from the
 * CV10 VR framework's {@code libWalleAlg.so!VrPoseState::predictPose} (offset 0x22d44).
 *
 * <p>The framework does three things that the naive "delta quaternion = exp(omega*dt)"
 * extrapolation does not:
 * <ol>
 *   <li><b>Stationary deadband.</b> When the predicted turn {@code |omega| * dt} is at or below
 *       {@link #DEADBAND_RAD} (~0.004 rad, measured from the OEM binary), it KEEPS the last
 *       orientation instead of extrapolating. Without this, the residual gyro bias that remains
 *       after calibration (~0.01-0.05 rad/s) integrates every frame into a slowly rotating
 *       controller — the visible "hand drifts when held still" symptom. The framework's rule is
 *       literally "predicted turn &lt;= ~0.004 rad -> keep pose".</li>
 *   <li><b>Rate-dependent extrapolation window.</b> The OEM shortens the extrapolation time as
 *       angular rate grows. A fixed long window overshoots on a fast flick and then snaps back,
 *       which reads as jitter. We cap the predicted angle at {@link #MAX_PREDICT_RAD} by shrinking
 *       the effective dt (equivalent to shortening the window at high rate).</li>
 *   <li><b>Guards.</b> Non-finite omega, non-finite/negative dt and a bogus quaternion fall back
 *       to holding the input orientation, so a broken IMU sample can never spin the controller.</li>
 * </ol>
 *
 * <p>Pure Java, no Android/native dependencies — driven directly by {@code GyroDeadbandSelfTest}
 * on the JVM. Call sites pass the sample's own age as {@code dtNs} (dynamic window) exactly as
 * before; this class only decides whether/how far to extrapolate.
 */
public final class Cv10KitPosePredictor {

    /** OEM measured deadband: predicted turn <= 0.004 rad keeps the pose. */
    public static final double DEADBAND_RAD = 0.004;

    /** Cap the extrapolated turn so a fast flick does not overshoot (rate-dependent window). */
    public static final double MAX_PREDICT_RAD = 0.35;

    private Cv10KitPosePredictor() {}

    /**
     * Extrapolate a quaternion by a world-frame angular velocity over a time window.
     *
     * @param qx,qy,qz,qw input orientation (x,y,z,w); need not be perfectly normalized
     * @param wx,wy,wz    world-frame angular velocity in rad/s
     * @param dtNs        extrapolation window in nanoseconds (sample age)
     * @return {@code {x,y,z,w}}; the input orientation held when stationary or on bad input,
     *         otherwise the orientation advanced by the guarded predicted angle
     */
    public static float[] predict(float qx, float qy, float qz, float qw,
                                  float wx, float wy, float wz, long dtNs) {
        float[] held = normalizeOrHold(qx, qy, qz, qw);
        if (!Float.isFinite(wx) || !Float.isFinite(wy) || !Float.isFinite(wz)) return held;
        if (dtNs <= 0 || dtNs > 100_000_000L) return held; // 0..100 ms, reject clock jumps

        double omega = Math.sqrt((double) wx * wx + wy * wy + wz * wz);
        if (!Double.isFinite(omega)) return held;

        double dt = dtNs * 1e-9;
        double predictedTurn = omega * dt;

        // (1) OEM stationary deadband: do NOT extrapolate a sub-threshold turn.
        // This is the drift fix — residual bias applied every frame is exactly this case.
        if (predictedTurn <= DEADBAND_RAD) return held;

        // (2) Rate-dependent window: clamp the effective dt so the turn never exceeds the cap.
        double effDt = dt;
        if (predictedTurn > MAX_PREDICT_RAD) {
            effDt = MAX_PREDICT_RAD / omega;
        }
        double angle = omega * effDt;
        double half = 0.5 * angle;
        double s = Math.sin(half) / omega; // sin(half)/|omega| scales the axis vector

        // dq = (omega_hat * sin(half), cos(half)), applied as dq * q (Hamilton product),
        // matching the existing Cv10KitTrackingService.quatMul convention.
        float dx = (float) (wx * s), dy = (float) (wy * s), dz = (float) (wz * s);
        float dw = (float) Math.cos(half);
        return normalizeOrHold(
                dw * qx + dx * qw + dy * qz - dz * qy,
                dw * qy - dx * qz + dy * qw + dz * qx,
                dw * qz + dx * qy - dy * qx + dz * qw,
                dw * qw - dx * qx - dy * qy - dz * qz);
    }

    /** Normalize a quaternion; if non-finite or zero-norm, return identity. */
    private static float[] normalizeOrHold(float x, float y, float z, float w) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z) || !Float.isFinite(w)) {
            return new float[] {0f, 0f, 0f, 1f};
        }
        double n = Math.sqrt((double) x * x + y * y + z * z + w * w);
        if (n < 1e-12 || !Double.isFinite(n)) return new float[] {0f, 0f, 0f, 1f};
        return new float[] {(float) (x / n), (float) (y / n), (float) (z / n), (float) (w / n)};
    }

    /** Signed turn actually applied — diagnostics / self-tests. */
    public static double appliedTurn(float wx, float wy, float wz, long dtNs) {
        if (!Float.isFinite(wx) || !Float.isFinite(wy) || !Float.isFinite(wz)
                || dtNs <= 0 || dtNs > 100_000_000L) return 0.0;
        double omega = Math.sqrt((double) wx * wx + wy * wy + wz * wz);
        double turn = omega * dtNs * 1e-9;
        if (turn <= DEADBAND_RAD) return 0.0;
        return Math.min(turn, MAX_PREDICT_RAD);
    }
}
