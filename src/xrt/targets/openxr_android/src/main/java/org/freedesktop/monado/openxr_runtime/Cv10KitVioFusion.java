// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Lightweight, local VIO fusion filter for one hand: IMU high-rate prediction corrected by
 * low-rate optical (monocular P3P or stereo-triangulated) position updates.
 *
 * <p>Replaces the previous hard splice "take PnP translation + adopt IMU rotation". That splice
 * made the position jump on every camera frame and threw away the IMU between frames. This is a
 * small error-state Kalman filter (constant-velocity position/velocity state, world frame):
 *
 * <pre>
 *   state x = [px,py,pz, vx,vy,vz]        (world metres, m/s)
 *   predict: p += v*dt + 0.5*a*dt^2 ; v += a*dt ; P = F P F' + Q
 *   update:  z = optical position, R scaled by measurement quality
 *            K = P H' (H P H' + R)^-1 ; x += K (z - H x) ; P = (I-KH) P
 * </pre>
 *
 * <p>Design choices that keep it robust and dependency-free:
 * <ul>
 *   <li>IMU acceleration is supplied by the caller in WORLD frame (gravity already removed by
 *       the per-hand {@code RigOrientation}); only linear accel should be passed in.</li>
 *   <li>Pure Java with fixed 6x6 matrices; no Android, no native, no allocation in the hot path.
 *       The JVM self-test drives it deterministically.</li>
 *   <li>Optical updates carry a quality in [0,1] (derived from PnP inliers/RMS or stereo inliers).
 *       Low-quality updates get a large R so they nudge rather than yank the state.</li>
 *   <li>A divergence guard rejects non-finite accel/measurement and bounds velocity/position,
 *       so a bad IMU sample can never feed NaNs into the OpenXR pose.</li>
 * </ul>
 */
final class Cv10KitVioFusion {
    private static final int N = 6;
    // A hand peaks near 3 m/s; anything above 1.6 m/s in this state is integrated bias, not
    // motion. The old 8 m/s ceiling let a runaway integration feed itself and walk the position
    // metres away between optical fixes (measured 0.36 -> 1.40 m in three seconds).
    private static final double MAX_SPEED = 1.6;      // m/s
    private static final double MAX_POS = 30.0;       // m, generous for a room

    // state
    private final double[] x = new double[N];
    // covariance, row-major NxN
    private final double[] P = new double[N * N];
    private final double[] tmpF = new double[N * N];
    private final double[] tmpPT = new double[N * N];
    private final double[] tmpFP = new double[N * N];
    private final double[] K = new double[N * 3];    // Kalman gain, 6x3 row-major (reused buffer)
    private final double[] y = new double[3];
    private final double[] hp = new double[3];       // H x (position)
    private final double[] S = new double[9];        // 3x3 innovation covariance
    private final double[] Sinv = new double[9];     // 3x3 inverse

    private boolean initialized;
    private long lastPredictNs;
    private double pNoiseAccel = 2.0;   // process noise density (m/s^2)^2
    private double measNoiseBase = 0.02;// base optical position variance (m^2) at quality=1
    private double minQuality = 0.05;
    // Set by updateWithVelocity() from the finite difference of two consecutive optical fixes.
    // While this is fresh, predict() keeps the (optically confirmed) velocity instead of ZUPT-
    // damping it away — a constant-speed hand has ~0 IMU accel and would otherwise be mistaken
    // for a stationary one, which is the main cause of slow spatial translation. Long.MIN_VALUE
    // means "no optical velocity yet" so legacy callers keep the original ZUPT behaviour.
    private long lastOpticalInjectNs = Long.MIN_VALUE;
    private static final long OPTICAL_VEL_HOLD_NS = 150_000_000L;

    void reset() {
        java.util.Arrays.fill(x, 0);
        identity(P);
        initialized = false;
        lastPredictNs = 0;
        lastOpticalInjectNs = Long.MIN_VALUE;
    }

    private static void identity(double[] m) {
        java.util.Arrays.fill(m, 0);
        for (int i = 0; i < N; i++) m[i * N + i] = 1;
    }

    /** Seed the filter at a known optical position with zero velocity. */
    void initialize(double px, double py, double pz) {
        x[0] = px; x[1] = py; x[2] = pz;
        x[3] = x[4] = x[5] = 0;
        identity(P);
        initialized = true;
    }

    boolean isInitialized() { return initialized; }

    double[] position() { return new double[] {x[0], x[1], x[2]}; }
    double[] velocity() { return new double[] {x[3], x[4], x[5]}; }

    void setProcessNoise(double accelVariance) {
        if (accelVariance > 0 && Double.isFinite(accelVariance)) pNoiseAccel = accelVariance;
    }
    void setMeasurementNoise(double baseVariance) {
        if (baseVariance > 0 && Double.isFinite(baseVariance)) measNoiseBase = baseVariance;
    }

    /**
     * IMU prediction step.
     *
     * @param nowNs monotonic timestamp
     * @param axWorld,ayWorld,azWorld linear acceleration in world frame (m/s^2), gravity removed
     */
    void predict(long nowNs, double axWorld, double ayWorld, double azWorld) {
        if (!initialized) { lastPredictNs = nowNs; return; }
        if (lastPredictNs == 0) { lastPredictNs = nowNs; return; }
        long dtNs = nowNs - lastPredictNs;
        lastPredictNs = nowNs;
        if (dtNs <= 0 || dtNs > 100_000_000L) return; // 0..100 ms; reject clock jumps
        double dt = dtNs * 1e-9;
        if (!Double.isFinite(axWorld) || !Double.isFinite(ayWorld) || !Double.isFinite(azWorld)) {
            axWorld = ayWorld = azWorld = 0;
        }
        double aScale = Math.sqrt(axWorld * axWorld + ayWorld * ayWorld + azWorld * azWorld);
        // Spike rejection: this kit's hand accelerometer emits single-frame outliers up to
        // ~10 m/s^2 when the normal band (|a|~1g) is briefly exited. A real hand translation
        // peaks well under 4 m/s^2. Integrating a spike pushes the position >1 m in one frame,
        // which then trips the runaway guard and teleports the controller ("sudden offset").
        // Drop the whole sample and bleed off velocity instead of clamping it.
        if (aScale > 4.0) {
            axWorld = ayWorld = azWorld = 0;
            double damp = Math.exp(-dt / 0.08);
            x[3] *= damp; x[4] *= damp; x[5] *= damp;
            aScale = 0;
        }
        // Zero-velocity update (ZUPT): without optical correction, raw IMU noise integrates
        // into a slowly growing velocity and then into unbounded position drift — the controller
        // visibly creeps when held still or slides away after a movement stops. Damp the velocity
        // whenever the measured linear accel is below the noise floor, regardless of the current
        // velocity magnitude: gating on vScale < 0.5 meant that once a drift had pushed the speed
        // past 0.5 m/s the ZUPT stopped applying and the controller drifted away for good. Real
        // motion (accel above threshold) is untouched because it keeps feeding the velocity.
        // EXCEPTION (slow-translation fix): a hand moving at constant speed has ~0 accel, so the
        // unconditional ZUPT above killed its velocity every frame and the controller lagged the
        // hand by hundreds of ms. When a fresh optical finite-difference velocity is available,
        // trust it: skip the ZUPT decay so the injected velocity carries the position between
        // optical frames. It expires after OPTICAL_VEL_HOLD_NS so a lost ring re-enables ZUPT.
        boolean opticalVelocityFresh = lastOpticalInjectNs != Long.MIN_VALUE
                && nowNs - lastOpticalInjectNs < OPTICAL_VEL_HOLD_NS
                && nowNs >= lastOpticalInjectNs;
        if (aScale < 0.35 && !opticalVelocityFresh) {
            axWorld = ayWorld = azWorld = 0;
            double damp = Math.exp(-dt / 0.10); // 100 ms velocity decay
            x[3] *= damp; x[4] *= damp; x[5] *= damp;
        }
        double dt2 = 0.5 * dt * dt;
        x[0] += x[3] * dt + dt2 * axWorld;
        x[1] += x[4] * dt + dt2 * ayWorld;
        x[2] += x[5] * dt + dt2 * azWorld;
        x[3] += axWorld * dt;
        x[4] += ayWorld * dt;
        x[5] += azWorld * dt;
        clampState();

        // F = [[I, dt*I],[0, I]]
        java.util.Arrays.fill(tmpF, 0);
        for (int i = 0; i < N; i++) tmpF[i * N + i] = 1;
        for (int i = 0; i < 3; i++) tmpF[i * N + (3 + i)] = dt;

        // P = F P F' + Q. Save P first so the two-sided product reads the pre-update value.
        System.arraycopy(P, 0, Pprev, 0, N * N);
        multiply(tmpF, Pprev, tmpFP);   // tmpFP = F * P
        transpose(tmpF, tmpPT);         // tmpPT = F'
        multiply(tmpFP, tmpPT, P);      // P = (F * P) * F'
        // Add process noise Q = q*[[dt^4/4 I, dt^3/2 I],[dt^3/2 I, dt^2 I]]
        double q = pNoiseAccel;
        double q00 = q * dt * dt * dt * dt / 4.0;
        double q01 = q * dt * dt * dt / 2.0;
        double q11 = q * dt * dt;
        for (int i = 0; i < 3; i++) {
            P[i * N + i] += q00;
            P[(3 + i) * N + (3 + i)] += q11;
            P[i * N + (3 + i)] += q01;
            P[(3 + i) * N + i] += q01;
        }
    }

    private final double[] Pprev = new double[N * N];

    /**
     * Optical position correction.
     *
     * @param zx,zy,zz measured position in the same world frame (metres)
     * @param quality in [0,1]; <=0 rejects the update. Higher quality => lower measurement R.
     * @return true if the update was applied
     */
    boolean update(double zx, double zy, double zz, double quality) {
        if (!initialized) { initialize(zx, zy, zz); return true; }
        if (!Double.isFinite(zx) || !Double.isFinite(zy) || !Double.isFinite(zz)) return false;
        if (!Double.isFinite(quality) || quality < minQuality) return false;

        hp[0] = x[0]; hp[1] = x[1]; hp[2] = x[2];
        y[0] = zx - hp[0]; y[1] = zy - hp[1]; y[2] = zz - hp[2];

        // R = (measNoiseBase / quality^2) * I -- low quality strongly inflates measurement
        // noise, so a shaky optical solve nudges the state instead of yanking it.
        double qc = Math.max(0.05, Math.min(1.0, quality));
        double r = measNoiseBase / (qc * qc);
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                double hph = 0;
                // S = H P H' + R ; H selects positions [0..2]
                for (int k = 0; k < N; k++) {
                    double hRow = (k == row) ? 1 : 0;
                    if (hRow == 0) continue;
                    for (int l = 0; l < N; l++) {
                        double hCol = (l == col) ? 1 : 0;
                        if (hCol != 0) hph += hRow * P[k * N + l] * hCol;
                    }
                }
                S[row * 3 + col] = hph + (row == col ? r : 0);
            }
        }
        if (!invert3(S, Sinv)) return false;

        // K = P H' S^-1 : since H selects first 3 rows, K[n][j] = sum_c P[n][c] * Sinv[c][j]
        // P H' is P's first 3 columns.
        for (int n = 0; n < N; n++) {
            for (int j = 0; j < 3; j++) {
                double k = 0;
                for (int c = 0; c < 3; c++) k += P[n * N + c] * Sinv[c * 3 + j];
                K[n * 3 + j] = k; // reuse K as 6x3 buffer
            }
        }
        for (int n = 0; n < N; n++) {
            double delta = 0;
            for (int j = 0; j < 3; j++) delta += K[n * 3 + j] * y[j];
            x[n] += delta;
        }
        clampState();

        // Joseph-form-ish P = (I-KH)P(I-KH)' + K R K' is overkill for 6x6; use P = (I-KH)P.
        // KH is K (6x3) * H (3x6) = P*H'*S^-1*H, only first 3 columns/rows meaningful.
        double[] KH = new double[N * N];
        for (int n = 0; n < N; n++) {
            for (int c = 0; c < N; c++) {
                double v = 0;
                if (c < 3) for (int j = 0; j < 3; j++) v += K[n * 3 + j] * ((j == c) ? 1 : 0);
                KH[n * N + c] = v;
            }
        }
        double[] IKH = new double[N * N];
        for (int i = 0; i < N; i++) for (int j = 0; j < N; j++) IKH[i * N + j] = (i == j ? 1 : 0) - KH[i * N + j];
        multiply(IKH, P, tmpFP);
        System.arraycopy(tmpFP, 0, P, 0, N * N);
        return true;
    }

    /**
     * Optical correction that also re-seeds the velocity state from a finite difference of two
     * consecutive optical fixes (the C part of the slow-translation fix).
     *
     * <p>The plain {@link #update} only corrects position; with a Kalman gain kept low for
     * stability, a hand moving at constant speed drags the position along ~0.3 m behind. Here the
     * measured velocity (vx,vy,vz, world frame, m/s) is blended into the velocity state after the
     * position update, and its timestamp marks the velocity "fresh" so predict() skips ZUPT for
     * the next optical interval. A blend (not a hard set) keeps a single noisy optical delta from
     * yanking velocity; the value is clamped to MAX_SPEED.
     *
     * @return true if the underlying position update was applied
     */
    boolean updateWithVelocity(double zx, double zy, double zz, double quality,
                               double vx, double vy, double vz, long nowNs) {
        boolean applied = update(zx, zy, zz, quality);
        if (!applied) return false;
        if (Double.isFinite(vx) && Double.isFinite(vy) && Double.isFinite(vz)) {
            final double blend = 0.55;
            x[3] += blend * (vx - x[3]);
            x[4] += blend * (vy - x[4]);
            x[5] += blend * (vz - x[5]);
            clampState();
            lastOpticalInjectNs = nowNs;
        }
        return true;
    }

    private void clampState() {
        for (int i = 0; i < 6; i++) {
            if (!Double.isFinite(x[i])) x[i] = 0;
        }
        for (int i = 3; i < 6; i++) {
            if (x[i] > MAX_SPEED) x[i] = MAX_SPEED;
            if (x[i] < -MAX_SPEED) x[i] = -MAX_SPEED;
        }
        for (int i = 0; i < 3; i++) {
            if (x[i] > MAX_POS) x[i] = MAX_POS;
            if (x[i] < -MAX_POS) x[i] = -MAX_POS;
        }
    }

    private static void multiply(double[] a, double[] b, double[] out) {
        for (int i = 0; i < N; i++) {
            for (int j = 0; j < N; j++) {
                double s = 0;
                for (int k = 0; k < N; k++) s += a[i * N + k] * b[k * N + j];
                out[i * N + j] = s;
            }
        }
    }

    private static void transpose(double[] a, double[] out) {
        for (int i = 0; i < N; i++) for (int j = 0; j < N; j++) out[i * N + j] = a[j * N + i];
    }

    /** Invert a 3x3 (row-major) via adjugate; returns false on near-singular. */
    private static boolean invert3(double[] m, double[] out) {
        double a = m[0], b = m[1], c = m[2];
        double d = m[3], e = m[4], f = m[5];
        double g = m[6], h = m[7], i = m[8];
        double A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g;
        double det = a * A + b * B + c * C;
        if (!Double.isFinite(det) || Math.abs(det) < 1e-12) return false;
        double inv = 1.0 / det;
        out[0] = A * inv; out[1] = (-(b * i - c * h)) * inv; out[2] = (b * f - c * e) * inv;
        out[3] = B * inv; out[4] = (a * i - c * g) * inv; out[5] = (-(a * f - c * d)) * inv;
        out[6] = C * inv; out[7] = (-(a * h - b * g)) * inv; out[8] = (a * e - b * d) * inv;
        return true;
    }
}
