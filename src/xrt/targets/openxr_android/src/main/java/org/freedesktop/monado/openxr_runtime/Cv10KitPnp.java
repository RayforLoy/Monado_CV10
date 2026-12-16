// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Pure-Java software PnP (perspective-n-point) solver for the CV10 locator hand tracking.
 *
 * <p>The stock {@code libVR6Dof.so} binds its AI detector to Huawei's HiAI/Davinci NPU stack,
 * which does not exist on Qualcomm devices, so the OEM hand pose never becomes valid there.
 * This class provides a platform-independent alternative: given 2D LED-blob pixels (from
 * {@link Cv10KitBlobDetector}) and the 3D LED layout stored in the kit calibration
 * ({@code HandCalibration.ledPositions}), it solves for the rigid transform between the hand and
 * the camera with a Gauss-Newton refinement of the reprojection error, seeded by an IMU/head
 * prior. No Android or native dependency is used, so the whole chain is unit-testable on a plain
 * JVM with synthetic ("fake") data.
 *
 * <p>All poses use Hamilton quaternions {@code {x,y,z,w}} and OpenCV camera convention: +Z
 * forward, +X right, +Y down, projection {@code u = fx*X/Z + cx, v = fy*Y/Z + cy}. The solved
 * transform maps a 3D point in the hand rig frame into the camera frame:
 * {@code p_cam = q * p_hand * q^-1 + t}.
 */
final class Cv10KitPnp {
    /** Last solveFromBlobs diagnostic string (read by the tracking service for logging). */
    static volatile String lastSolveDiag = "";

    /** Pinhole intrinsics fx, fy, cx, cy (pixels), in that order. */
    static final class Intrinsics {
        final double fx, fy, cx, cy;

        Intrinsics(double fx, double fy, double cx, double cy) {
            this.fx = fx;
            this.fy = fy;
            this.cx = cx;
            this.cy = cy;
        }
    }

    /** One 2D observation of a known 3D LED. */
    static final class Pair {
        final double X, Y, Z; // 3D hand-rig coordinates (metres)
        final double u, v;    // observed pixel

        Pair(double x, double y, double z, double u, double v) {
            X = x; Y = y; Z = z; this.u = u; this.v = v;
        }
    }

    /** A solved rigid transform together with fit quality. */
    static final class Pose {
        final double[] q; // {x,y,z,w}
        final double[] t; // {tx,ty,tz}
        final double rmsPixels;
        final int inliers;
        final int pairs;

        Pose(double[] q, double[] t, double rmsPixels, int inliers, int pairs) {
            this.q = q;
            this.t = t;
            this.rmsPixels = rmsPixels;
            this.inliers = inliers;
            this.pairs = pairs;
        }

        boolean usable(int minPairs, double maxRms) {
            return pairs >= minPairs && inliers >= minPairs && Double.isFinite(rmsPixels) && rmsPixels <= maxRms;
        }
    }

    private Cv10KitPnp() {}

    /** Pixel -> unit ray in the camera frame, for the closed-form P3P solver. */
    private static double[] pixelRay(double u, double v, Intrinsics k) {
        double x = (u - k.cx) / k.fx, y = (v - k.cy) / k.fy, z = 1.0;
        double n = Math.sqrt(x * x + y * y + 1.0);
        return new double[] {x / n, y / n, z / n};
    }

    /**
     * Consensus score for a candidate pose: how many observed blobs have an LED projection within
     * {@code thresholdPx}. Unlike greedy association this is tolerant of drop-out — an unmatched
     * blob simply fails the threshold instead of stealing the wrong LED.
     */
    private static int consensus(Pose pose, double[][] leds, double[] pixels, Intrinsics k,
                                 double thresholdPx) {
        int blobCount = pixels.length / 2;
        double[][] proj = new double[leds.length][];
        for (int l = 0; l < leds.length; l++) {
            proj[l] = project(pose, leds[l][0], leds[l][1], leds[l][2], k);
        }
        double thrSq = thresholdPx * thresholdPx;
        int inliers = 0;
        for (int b = 0; b < blobCount; b++) {
            double bu = pixels[2 * b], bv = pixels[2 * b + 1];
            boolean hit = false;
            for (double[] p : proj) {
                if (p == null) continue;
                double du = bu - p[0], dv = bv - p[1];
                if (du * du + dv * dv < thrSq) { hit = true; break; }
            }
            if (hit) inliers++;
        }
        return inliers;
    }

    /**
     * Generate an initial pose from unordered blobs with RANSAC + closed-form P3P. A geometric
     * seed provides, for each blob, a short list of plausible LEDs (its nearest projections);
     * RANSAC samples triples from those lists, solves P3P, and keeps the pose with the largest
     * consensus. This avoids the symmetric-ring nearest-neighbour failure that plagues a single
     * centroid/scale seed.
     */
    private static Pose ransacP3P(double[][] leds, double[] pixels, Intrinsics k,
                                  Pose seed, double[] rotationAnchor) {
        int blobCount = pixels.length / 2;
        if (blobCount < 3 || leds.length < 3) return null;

        // For each blob, keep the top-3 nearest LED projections under the coarse seed.
        double[][] proj = new double[leds.length][];
        for (int l = 0; l < leds.length; l++) {
            proj[l] = project(seed, leds[l][0], leds[l][1], leds[l][2], k);
        }
        int[][] candidates = new int[blobCount][3];
        double[][] candDist = new double[blobCount][3];
        for (int b = 0; b < blobCount; b++) {
            for (int kk = 0; kk < 3; kk++) { candidates[b][kk] = -1; candDist[b][kk] = Double.POSITIVE_INFINITY; }
            for (int l = 0; l < leds.length; l++) {
                if (proj[l] == null) continue;
                double du = pixels[2 * b] - proj[l][0], dv = pixels[2 * b + 1] - proj[l][1];
                double d = du * du + dv * dv;
                for (int kk = 0; kk < 3; kk++) { // insertion into the sorted top-3
                    if (d < candDist[b][kk]) {
                        for (int j = 2; j > kk; j--) {
                            candDist[b][j] = candDist[b][j - 1];
                            candidates[b][j] = candidates[b][j - 1];
                        }
                        candDist[b][kk] = d;
                        candidates[b][kk] = l;
                        break;
                    }
                }
            }
        }

        Random rng = new Random(0xC710L); // deterministic for reproducible diagnostics
        Pose best = null;
        int bestScore = -1;
        double bestRms = Double.POSITIVE_INFINITY;
        int iterations = 160;
        for (int iter = 0; iter < iterations; iter++) {
            int b0 = rng.nextInt(blobCount), b1, b2;
            int guard = 0;
            do { b1 = rng.nextInt(blobCount); } while (b1 == b0 && ++guard < 20);
            guard = 0;
            do { b2 = rng.nextInt(blobCount); } while ((b2 == b0 || b2 == b1) && ++guard < 20);
            if (b1 == b0 || b2 == b0 || b2 == b1) continue;
            int[] bs = {b0, b1, b2};

            double[][] pts = new double[3][];
            double[][] rays = new double[3][];
            boolean ok = true;
            for (int i = 0; i < 3; i++) {
                int b = bs[i];
                int led = candidates[b][rng.nextInt(3)];
                if (led < 0) { ok = false; break; }
                for (int j = 0; j < i; j++) {
                    if (pts[j] == leds[led]) { ok = false; break; }
                }
                if (!ok) break;
                pts[i] = leds[led];
                rays[i] = pixelRay(pixels[2 * b], pixels[2 * b + 1], k);
            }
            if (!ok) continue;

            List<Pose> cands = Cv10KitP3p.solve(pts, rays);
            for (Pose cand : cands) {
                if (rotationAnchor != null && quatAngleDeg(cand.q, rotationAnchor) > 35.0) continue;
                int score = consensus(cand, leds, pixels, k, 9.0);
                double rms = rms(cand, associate(leds, pixels, cand, k, 12.0), k);
                if (score > bestScore || (score == bestScore && rms < bestRms)) {
                    bestScore = score;
                    bestRms = rms;
                    best = cand;
                }
            }
        }
        return bestScore >= 3 ? best : null;
    }

    /** Rotate a vector by a Hamilton quaternion. */
    static double[] rotate(double[] q, double x, double y, double z) {
        double qx = q[0], qy = q[1], qz = q[2], qw = q[3];
        // t = 2 * (q_vec cross p)
        double tx = 2 * (qy * z - qz * y);
        double ty = 2 * (qz * x - qx * z);
        double tz = 2 * (qx * y - qy * x);
        return new double[] {
                x + qw * tx + (qy * tz - qz * ty),
                y + qw * ty + (qz * tx - qx * tz),
                z + qw * tz + (qx * ty - qy * tx)
        };
    }

    /** Hamilton product of two quaternions. */
    static double[] conj(double[] q) {
        return new double[] {-q[0], -q[1], -q[2], q[3]};
    }

    static double[] quatMul(double[] a, double[] b) {
        return new double[] {
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
        };
    }

    static double[] quatFromRotationVector(double wx, double wy, double wz) {
        double angle = Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (angle < 1e-12) return new double[] {0, 0, 0, 1};
        double s = Math.sin(angle * 0.5) / angle;
        return new double[] {wx * s, wy * s, wz * s, Math.cos(angle * 0.5)};
    }

    static void normalize(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n < 1e-12) {
            q[0] = q[1] = q[2] = 0;
            q[3] = 1;
            return;
        }
        for (int i = 0; i < 4; i++) q[i] /= n;
    }

    /** Angle in degrees between two unit quaternions. */
    static double quatAngleDeg(double[] a, double[] b) {
        double[] rel = quatMul(a, new double[] {-b[0], -b[1], -b[2], b[3]});
        double w = Math.min(1.0, Math.abs(rel[3]));
        return 2 * Math.toDegrees(Math.acos(w));
    }

    /** Project a hand-rig point through a pose; returns {u,v} or null if behind the camera. */
    static double[] project(Pose pose, double x, double y, double z, Intrinsics k) {
        double[] r = rotate(pose.q, x, y, z);
        double xc = r[0] + pose.t[0], yc = r[1] + pose.t[1], zc = r[2] + pose.t[2];
        if (zc <= 1e-4) return null;
        return new double[] {k.fx * xc / zc + k.cx, k.fy * yc / zc + k.cy};
    }

    /**
     * Associate unordered 2D blobs with known 3D LEDs using a prior pose: project each LED with
     * the prior, then greedily pair it with the nearest unused blob within {@code maxPixels}.
     * Each blob and each LED is used at most once.
     */
    static List<Pair> associate(double[][] leds, double[] pixels /* u0,v0,u1,v1,... */,
                                Pose prior, Intrinsics k, double maxPixels) {
        int blobCount = pixels.length / 2;
        List<Pair> pairs = new ArrayList<>();
        double maxSq = maxPixels * maxPixels;
        // Global greedy: collect every (LED, blob) candidate within the gate, sort by
        // distance, then accept best-first with each LED/blob used once. The previous
        // LED-major order let an early LED steal a blob a later LED fit far better,
        // which dominates the error when many noise blobs (other hand, head LEDs)
        // are present — the real locator frame routinely has 20-40 blobs for 16 LEDs.
        class Candidate {
            final int led, blob; final double d2;
            Candidate(int led, int blob, double d2) { this.led = led; this.blob = blob; this.d2 = d2; }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < leds.length; i++) {
            double[] uv = project(prior, leds[i][0], leds[i][1], leds[i][2], k);
            if (uv == null) continue;
            for (int b = 0; b < blobCount; b++) {
                double du = pixels[2 * b] - uv[0], dv = pixels[2 * b + 1] - uv[1];
                double d2 = du * du + dv * dv;
                if (d2 < maxSq) candidates.add(new Candidate(i, b, d2));
            }
        }
        candidates.sort((a, b) -> Double.compare(a.d2, b.d2));
        boolean[] usedLed = new boolean[leds.length];
        boolean[] usedBlob = new boolean[blobCount];
        for (Candidate c : candidates) {
            if (usedLed[c.led] || usedBlob[c.blob]) continue;
            usedLed[c.led] = true; usedBlob[c.blob] = true;
            pairs.add(new Pair(leds[c.led][0], leds[c.led][1], leds[c.led][2],
                    pixels[2 * c.blob], pixels[2 * c.blob + 1]));
        }
        return pairs;
    }

    /** Reprojection RMS in pixels over the supplied pairs. */
    static double rms(Pose pose, List<Pair> pairs, Intrinsics k) {
        if (pairs.isEmpty()) return Double.POSITIVE_INFINITY;
        double sum = 0;
        int n = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) continue;
            double du = uv[0] - p.u, dv = uv[1] - p.v;
            sum += du * du + dv * dv;
            n++;
        }
        return n == 0 ? Double.POSITIVE_INFINITY : Math.sqrt(sum / n);
    }

    /**
     * Refine a pose by Levenberg-Marquardt minimisation of the reprojection error. Parameters are
     * a 6-vector [wx,wy,wz,tx,ty,tz]: a small body-frame rotation increment and a translation
     * increment. Jacobians are numerical (central differences), which keeps the implementation
     * compact and robust for the small (6x6) normal equations solved here.
     *
     * <p>The LED rig is nearly planar, which makes rotation about the rig normal and the
     * depth/scale weakly observable from 2D alone. When {@code rotationAnchor} is supplied (the
     * hand IMU orientation, in the same camera frame), a soft prior keeps the rotation near that
     * anchor while still allowing small optical correction. Pass null for a pure visual solve.
     */
    static Pose refine(Pose initial, List<Pair> pairs, Intrinsics k, int iterations,
                       double huberPixels, double[] rotationAnchor, double rotationWeight) {
        double[] q = initial.q.clone();
        double[] t = initial.t.clone();
        normalize(q);
        Pose current = new Pose(q, t, rms(initial, pairs, k), 0, pairs.size());
        double lambda = 1e-3;
        double eps = 1e-6;

        for (int iter = 0; iter < iterations; iter++) {
            int m = 2 * pairs.size();
            double[] r = residuals(current, pairs, k);
            double[][] j = new double[m][6];
            for (int c = 0; c < 6; c++) {
                double step = (c < 3 ? eps : eps * 1e-3); // radians vs metres
                Pose plus = perturb(current, c, step);
                Pose minus = perturb(current, c, -step);
                double[] rp = residuals(plus, pairs, k);
                double[] rm = residuals(minus, pairs, k);
                for (int row = 0; row < m; row++) {
                    j[row][c] = (rp[row] - rm[row]) / (2 * step);
                }
            }
            // Robust weights (Huber) suppress a few misassociated blobs.
            double[][] jtj = new double[6][6];
            double[] jtr = new double[6];
            for (int row = 0; row < m; row++) {
                double mag = Math.abs(r[row]);
                double w = mag <= huberPixels ? 1.0 : huberPixels / mag;
                for (int a = 0; a < 6; a++) {
                    jtr[a] -= w * j[row][a] * r[row];
                    for (int b = 0; b < 6; b++) jtj[a][b] += w * j[row][a] * j[row][b];
                }
            }
            // Soft rotation prior: penalise deviation of the current rotation increment from the
            // anchor. We linearise around the anchor quaternion in the same body-frame convention.
            if (rotationAnchor != null && rotationWeight > 0) {
                double[] rel = quatMul(rotationAnchor, conj(current.q)); // anchor * current^-1
                if (rel[3] < 0) for (int i = 0; i < 4; i++) rel[i] = -rel[i];
                double[] rotErr = new double[] {rel[0], rel[1], rel[2]}; // ~ half-angle vector
                for (int a = 0; a < 3; a++) {
                    jtr[a] -= rotationWeight * rotErr[a];
                    jtj[a][a] += rotationWeight;
                }
            }
            for (int a = 0; a < 6; a++) jtj[a][a] += lambda * Math.max(jtj[a][a], 1e-6);
            double[] delta = solve6(jtj, jtr);
            if (delta == null) break;
            // Clamp step size to keep the iteration in a physically sane region.
            double dnorm = Math.sqrt(delta[3] * delta[3] + delta[4] * delta[4] + delta[5] * delta[5]);
            if (dnorm > 0.15) {
                for (int i = 3; i < 6; i++) delta[i] *= 0.15 / dnorm;
            }
            Pose trial = perturb(current, delta);
            // Reject poses that push the rig behind the camera or implausibly far away.
            if (trial.t[2] < 0.05 || trial.t[2] > 3.0) { lambda = Math.min(lambda * 4, 1e6); continue; }
            double trialRms = rms(trial, pairs, k);
            if (trialRms < current.rmsPixels) {
                current = new Pose(trial.q, trial.t, trialRms, countInliers(trial, pairs, k, huberPixels), pairs.size());
                lambda = Math.max(lambda * 0.3, 1e-9);
            } else {
                lambda = Math.min(lambda * 4, 1e6);
            }
        }
        return current;
    }

    /**
     * Estimate a starting pose from the 2D blobs alone, using the known 3D rig geometry: the
     * ratio of the rig's mean radius to the blob cloud's mean pixel radius gives the depth, and
     * aligning the two centroids gives translation. This avoids depending on a good external
     * prior — critical on the first frame, where no previous pose exists.
     *
     * @param priorRotation optional rotation quaternion (e.g. from the head IMU); identity if null
     */
    static Pose seedFromBlobs(double[][] leds, double[] pixels /* u0,v0,... */, Intrinsics k,
                              double[] priorRotation) {
        int n = leds.length;
        int b = pixels.length / 2;
        if (n == 0 || b == 0) {
            double[] q0 = priorRotation == null ? new double[] {0, 0, 0, 1} : priorRotation.clone();
            return new Pose(q0, new double[] {0, 0, 0.30}, 0, 0, 0);
        }
        double[] q = priorRotation == null ? new double[] {0, 0, 0, 1} : priorRotation.clone();
        normalize(q);

        // Medians are robust to the random drop-out a real detector produces.
        double[] colX = new double[n], colY = new double[n], colZ = new double[n];
        double[] colU = new double[b], colV = new double[b];
        for (int i = 0; i < n; i++) { colX[i] = leds[i][0]; colY[i] = leds[i][1]; colZ[i] = leds[i][2]; }
        for (int i = 0; i < b; i++) { colU[i] = pixels[2 * i]; colV[i] = pixels[2 * i + 1]; }
        double lcx = median(colX), lcy = median(colY), lcz = median(colZ);
        double uc = median(colU), vc = median(colV);
        double[] rc = rotate(q, lcx, lcy, lcz);

        // Geometric scale estimate: the outermost LED ring gives the most reliable anchor.
        // The median radius is biased when a tilted ring projects as an ellipse and blobs are
        // dropped; the maximum radius survives both and maps directly to the pixel envelope.
        double[] rad3 = new double[n], rad2 = new double[b];
        for (int i = 0; i < n; i++) rad3[i] = Math.hypot(leds[i][0] - lcx, leds[i][1] - lcy);
        for (int i = 0; i < b; i++) rad2[i] = Math.hypot(pixels[2 * i] - uc, pixels[2 * i + 1] - vc);
        double r3 = 0;
        for (double x : rad3) r3 = Math.max(r3, x);
        // Use a high percentile instead of the max: a single noise blob from the other hand
        // or a head LED at the image edge would otherwise double r2 and halve the depth seed.
        java.util.Arrays.sort(rad2);
        double r2 = rad2[(int) (0.75 * (rad2.length - 1))];
        double z0 = r2 > 1.0 ? 0.5 * (k.fx + k.fy) * r3 / r2 : 0.35;
        // A grip is held roughly 0.25-0.6 m in front of the locator camera. Never let a
        // noisy envelope push the seed below that physical floor (the old 0.12 m clamp
        // gave a depth 3x too small and made P3P solve from the wrong geometry).
        z0 = Math.max(0.25, Math.min(1.2, z0));

        // Refine depth within a narrow band around the geometric estimate. A wide Chamfer scan is
        // biased by occluded LEDs (it shrinks the rig to fit sparse blobs), so keep it tight.
        double bestCost = Double.POSITIVE_INFINITY;
        double bestZ = z0;
        for (int step = -4; step <= 4; step++) {
            double z = z0 * (1.0 + step * 0.02); // z0 * [0.92, 1.08]
            if (z < 0.08 || z > 2.0) continue;
            double tx = (uc - k.cx) * z / k.fx - rc[0];
            double ty = (vc - k.cy) * z / k.fy - rc[1];
            Pose candidate = new Pose(q, new double[] {tx, ty, z}, 0, 0, 0);
            double cost = chamfer(candidate, leds, pixels, k);
            if (cost < bestCost) { bestCost = cost; bestZ = z; }
        }
        double tx = (uc - k.cx) * bestZ / k.fx - rc[0];
        double ty = (vc - k.cy) * bestZ / k.fy - rc[1];
        return new Pose(q, new double[] {tx, ty, bestZ}, 0, 0, 0);
    }

    /** Symmetric Chamfer distance (pixels) between projected LEDs and observed blobs. */
    private static double chamfer(Pose pose, double[][] leds, double[] pixels, Intrinsics k) {
        int b = pixels.length / 2;
        double sum = 0;
        int count = 0;
        for (double[] led : leds) {
            double[] uv = project(pose, led[0], led[1], led[2], k);
            if (uv == null) continue;
            double best = Double.POSITIVE_INFINITY;
            for (int i = 0; i < b; i++) {
                double d = Math.hypot(pixels[2 * i] - uv[0], pixels[2 * i + 1] - uv[1]);
                if (d < best) best = d;
            }
            sum += best; count++;
        }
        for (int i = 0; i < b; i++) {
            double best = Double.POSITIVE_INFINITY;
            for (double[] led : leds) {
                double[] uv = project(pose, led[0], led[1], led[2], k);
                if (uv == null) continue;
                double d = Math.hypot(pixels[2 * i] - uv[0], pixels[2 * i + 1] - uv[1]);
                if (d < best) best = d;
            }
            sum += best; count++;
        }
        return count == 0 ? Double.POSITIVE_INFINITY : sum / count;
    }

    private static double median(double[] values) {
        double[] copy = values.clone();
        java.util.Arrays.sort(copy);
        int m = copy.length / 2;
        return copy.length % 2 == 0 ? 0.5 * (copy[m - 1] + copy[m]) : copy[m];
    }

    /** Full solve with an optional IMU rotation anchor. */
    static Pose solve(Pose initial, List<Pair> pairs, Intrinsics k,
                      double[] rotationAnchor, double rotationWeight) {
        Pose refined = refine(initial, pairs, k, 80, 8.0, rotationAnchor, rotationWeight);
        return new Pose(refined.q, refined.t, refined.rmsPixels,
                countInliers(refined, pairs, k, 6.0), pairs.size());
    }

    /** Pure-visual solve (no IMU anchor). */
    static Pose solve(Pose initial, List<Pair> pairs, Intrinsics k) {
        return solve(initial, pairs, k, null, 0);
    }

    /**
     * Robust end-to-end solve from raw blobs, with no known LED correspondence.
     *
     * <p>Primary path: RANSAC + closed-form P3P finds a consensus pose immune to the ring-centroid
     * ambiguity; that pose seeds the alternated associate/solve refinement. Falls back to the
     * geometric seed when P3P cannot reach consensus (too few visible LEDs).
     *
     * @return the best pose by consensus reprojection error, or null if too few blobs were seen
     */
    static Pose solveFromBlobs(double[][] leds, double[] pixels, Intrinsics k,
                               double[] rotationAnchor, int minPairs) {
        if (pixels.length / 2 < minPairs) return null;
        Pose seed = seedFromBlobs(leds, pixels, k, rotationAnchor);
        Pose current = seed;
        StringBuilder diag = new StringBuilder();
        diag.append("seedZ=").append(String.format("%.3f", seed.t[2]))
            .append(" seedCons=").append(consensus(seed, leds, pixels, k, 9.0))
            .append(" anchor=").append(rotationAnchor != null);
        // Closed-form P3P + RANSAC gives a consensus pose that is immune to the ring-centroid
        // ambiguity of the geometric seed. Use it when it explains at least as many blobs.
        Pose p3p = ransacP3P(leds, pixels, k, seed, rotationAnchor);
        int p3pCons = p3p == null ? -1 : consensus(p3p, leds, pixels, k, 9.0);
        diag.append(" p3p=").append(p3p != null).append(" p3pCons=").append(p3pCons);
        if (p3p != null && consensus(p3p, leds, pixels, k, 9.0) >= consensus(seed, leds, pixels, k, 9.0)) {
            // The LED rig is nearly planar, so P3P's rotation about the ring normal is weakly
            // observable and can be off by tens of degrees while still fitting the pixels. Its
            // translation, however, is well determined. When the hand IMU supplies an orientation,
            // keep P3P's translation but adopt the IMU rotation — this is the OEM "P2pWrot"
            // (2-point PnP with known rotation) idea and removes the planar degeneracy.
            if (rotationAnchor != null) {
                current = new Pose(rotationAnchor.clone(), p3p.t.clone(), p3p.rmsPixels, p3p.inliers, p3p.pairs);
            } else {
                current = p3p;
            }
        }
        Pose best = null;
        int bestInliers = -1;
        double bestRms = Double.POSITIVE_INFINITY;
        double[] gateSchedule = {40.0, 25.0, 18.0, 14.0, 10.0, 8.0};
        for (int round = 0; round < gateSchedule.length; round++) {
            List<Pair> pairs = associate(leds, pixels, current, k, gateSchedule[round]);
            diag.append(" g").append((int)gateSchedule[round]).append(':').append(pairs.size());
            if (pairs.size() < minPairs) break;
            Pose solved = solve(current, pairs, k, rotationAnchor, rotationAnchor == null ? 0 : 40.0);
            if (solved == null) { diag.append("!solve"); break; }
            int inl = consensus(solved, leds, pixels, k, 20.0);
            if (inl > bestInliers || (inl == bestInliers && solved.rmsPixels < bestRms)) {
                bestInliers = inl;
                bestRms = solved.rmsPixels;
                best = solved;
            }
            current = solved;
            if (!Double.isFinite(solved.rmsPixels)) break;
        }
        diag.append(" bestInl=").append(bestInliers).append(" bestRms=")
            .append(Double.isFinite(bestRms) ? String.format("%.1f", bestRms) : "inf");
        lastSolveDiag = diag.toString();
        // Keep a weak consensus result too: with a synthetic rig and noisy real blobs the
        // fit can be imperfect yet still track relative hand motion far better than a
        // fixed synthetic grip. The caller validates the final RMS.
        Pose result = bestInliers >= minPairs ? best : (best != null && bestInliers >= 2 ? best : null);
        // With a trustworthy hand-IMU orientation, adopt it directly for the returned pose. The
        // near-planar LED ring cannot disambiguate rotation about its normal from 2D alone, so the
        // visual solve's rotation can drift tens of degrees while translation stays accurate. The
        // gyro is reliable over the short term; this is the OEM "P2pWrot" arrangement.
        if (result != null && rotationAnchor != null) {
            result = new Pose(rotationAnchor.clone(), result.t.clone(),
                    result.rmsPixels, result.inliers, result.pairs);
        }
        return result;
    }

    private static int countInliers(Pose pose, List<Pair> pairs, Intrinsics k, double threshold) {
        int inliers = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) continue;
            double du = uv[0] - p.u, dv = uv[1] - p.v;
            if (Math.sqrt(du * du + dv * dv) <= threshold) inliers++;
        }
        return inliers;
    }

    private static double[] residuals(Pose pose, List<Pair> pairs, Intrinsics k) {
        double[] out = new double[2 * pairs.size()];
        int i = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) {
                out[i++] = 1e4;
                out[i++] = 1e4;
            } else {
                out[i++] = uv[0] - p.u;
                out[i++] = uv[1] - p.v;
            }
        }
        return out;
    }

    private static Pose perturb(Pose pose, int index, double amount) {
        double[] d = new double[6];
        d[index] = amount;
        return perturb(pose, d);
    }

    private static Pose perturb(Pose pose, double[] d) {
        double[] dq = quatFromRotationVector(d[0], d[1], d[2]);
        double[] q = quatMul(pose.q, dq);
        normalize(q);
        return new Pose(q,
                new double[] {pose.t[0] + d[3], pose.t[1] + d[4], pose.t[2] + d[5]},
                pose.rmsPixels, pose.inliers, pose.pairs);
    }

    /** Solve a 6x6 symmetric system by Gaussian elimination with partial pivoting. */
    private static double[] solve6(double[][] a, double[] b) {
        int n = 6;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) m[i][j] = a[i][j];
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) {
                if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            }
            if (Math.abs(m[pivot][col]) < 1e-15) return null;
            if (pivot != col) {
                double[] tmp = m[pivot];
                m[pivot] = m[col];
                m[col] = tmp;
            }
            double inv = 1.0 / m[col][col];
            for (int j = col; j <= n; j++) m[col][j] *= inv;
            for (int row = 0; row < n; row++) {
                if (row == col) continue;
                double f = m[row][col];
                if (f == 0) continue;
                for (int j = col; j <= n; j++) m[row][j] -= f * m[col][j];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }
}
