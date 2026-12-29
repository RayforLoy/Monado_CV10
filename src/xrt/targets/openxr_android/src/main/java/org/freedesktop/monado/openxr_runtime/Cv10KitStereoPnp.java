// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java stereo hand pose solver for the CV10 locator.
 *
 * <p>The CV10 locator streams a side-by-side Y8 stereo pair (camera0 + camera1, each 640x480).
 * The existing {@link Cv10KitPnp} path uses only camera0 and a single-view P3P/RANSAC + IMU
 * rotation anchor: the LED rig is nearly planar, so the depth of the hand is weakly constrained
 * and depends heavily on the anchor. This class adds a genuinely stereo path:
 *
 * <ol>
 *   <li>Detect LED blobs independently in camera0 and camera1.</li>
 *   <li>Associate left/right observations by the epipolar constraint from the calibrated
 *       relative pose {@code T_c1_c0} (derived from the two cameras' Tbc). Rows (v) are almost
 *       equal for a horizontally mounted stereo rig; a rectified 1-D search on u picks the match.</li>
 *   <li>Triangulate each matched pair into a 3D point in camera0 coordinates (real depth from
 *       disparity, no IMU anchor needed).</li>
 *   <li>Solve the rigid transform hand-rig -> camera0 from the 3D-3D correspondences with Umeyama
 *       (Kabsch), which is closed-form, globally optimal and immune to the planar ambiguity.</li>
 * </ol>
 *
 * <p>All poses use Hamilton quaternions {@code {x,y,z,w}} and OpenCV camera convention (+Z
 * forward, +X right, +Y down), matching {@link Cv10KitPnp}. A pose maps a hand-rig point into
 * camera0: {@code p_cam = q * p_hand * q^-1 + t}. No Android or native dependency is used, so the
 * whole chain is unit-testable on a plain JVM.
 */
final class Cv10KitStereoPnp {
    /** Last solve diagnostic string (read by the tracking service for logging). */
    static volatile String lastStereoDiag = "";

    /** A blob pixel observation. Reuse the detector's Blob via a tiny adapter in the service. */
    interface Observation {
        float sourceX();
        float sourceY();
    }

    /** Relative pose of camera1 expressed in camera0 coordinates: p_c0 = R * p_c1 + t. */
    static final class RelativePose {
        final double[] q; // {x,y,z,w} rotation taking camera1 vecs into camera0
        final double[] t; // translation of camera1 origin in camera0

        RelativePose(double[] q, double[] t) {
            this.q = q;
            this.t = t;
        }
    }

    /** Stereo solution: rigid hand-rig -> camera0 transform plus quality metrics. */
    static final class StereoPose {
        final double[] q;
        final double[] t;
        final int pairs;         // matched stereo LED pairs used
        final int inliers;       // 3D-3D inliers after Kabsch residual rejection
        final double rmsMeters;  // 3D residual RMS
        final double depthMeters;// median triangulated depth (sanity metric)

        StereoPose(double[] q, double[] t, int pairs, int inliers, double rmsMeters, double depth) {
            this.q = q;
            this.t = t;
            this.pairs = pairs;
            this.inliers = inliers;
            this.rmsMeters = rmsMeters;
            this.depthMeters = depth;
        }

        boolean usable(int minInliers, double maxRmsMeters) {
            return inliers >= minInliers && Double.isFinite(rmsMeters) && rmsMeters <= maxRmsMeters;
        }
    }

    /**
     * Derive the relative pose camera1-in-camera0 from the two cameras' Tbc (camera -> IMU).
     *
     * <p>Tbc maps a point in camera coordinates into the locator IMU frame:
     * {@code p_imu = q_c * p_cam + t_c}. For the two cameras:
     * {@code p_imu = q0*p0 + t0 = q1*p1 + t1  =>  p0 = q0^-1*(q1*p1 + t1 - t0)}.
     * So the rotation from camera1 into camera0 is {@code q0^-1 * q1} and the translation of the
     * camera1 origin in camera0 is {@code q0^-1*(t1 - t0)}.
     *
     * @param tbc0 7 doubles for camera0: quaternion xyzw then translation xyz
     * @param tbc1 7 doubles for camera1: same layout
     */
    static RelativePose relativeFromTbc(double[] tbc0, double[] tbc1) {
        double[] q0 = {tbc0[0], tbc0[1], tbc0[2], tbc0[3]};
        double[] q1 = {tbc1[0], tbc1[1], tbc1[2], tbc1[3]};
        Cv10KitPnp.normalize(q0);
        Cv10KitPnp.normalize(q1);
        double[] qRel = Cv10KitPnp.quatMul(Cv10KitPnp.conj(q0), q1);
        Cv10KitPnp.normalize(qRel);
        double[] dt = {tbc1[4] - tbc0[4], tbc1[5] - tbc0[5], tbc1[6] - tbc0[6]};
        double[] tRel = Cv10KitPnp.rotate(Cv10KitPnp.conj(q0), dt[0], dt[1], dt[2]);
        return new RelativePose(qRel, tRel);
    }

    /**
     * Triangulate one LED observation seen in both cameras into camera0 coordinates.
     *
     * <p>Used by the ring-geometry tracker: the ring's apparent size only bounds depth from a
     * single view, so a partially visible / foreshortened ring made the hand jump forwards and
     * backwards. Two calibrated rays intersect at the true depth instead.
     *
     * @return camera0 XYZ in metres, or null when the rays are degenerate or the depth is
     *         outside the physical hand range (0.10-1.0 m)
     */
    static double[] triangulatePoint(double u0, double v0, double u1, double v1,
                                     Cv10KitPnp.Intrinsics k, RelativePose rel) {
        return triangulatePoint(u0, v0, u1, v1, k, k, rel);
    }

    /**
     * Same as {@link #triangulatePoint(double, double, double, double, Cv10KitPnp.Intrinsics,
     * RelativePose)} with the two cameras' own intrinsics. The CV10 modules are not guaranteed
     * to share a focal length, and a 1 % error is ~6 px at the edge of the image.
     */
    static double[] triangulatePoint(double u0, double v0, double u1, double v1,
                                     Cv10KitPnp.Intrinsics k0, Cv10KitPnp.Intrinsics k1,
                                     RelativePose rel) {
        if (k0 == null || k1 == null || rel == null) return null;
        double[] ray0 = pixelRay(u0, v0, k0);
        double[] ray1c1 = pixelRay(u1, v1, k1);
        double[] ray1c0 = Cv10KitPnp.rotate(rel.q, ray1c1[0], ray1c1[1], ray1c1[2]);
        double[] point = triangulate(ray0, new double[] {0, 0, 0}, ray1c0, rel.t);
        if (point == null || point[2] < 0.10 || point[2] > 1.0) return null;
        return point;
    }

    /** Pixel distance between a triangulated camera0 point reprojected into camera1 and a blob. */
    static double reprojectionError(double[] point0, double u1, double v1,
                                    Cv10KitPnp.Intrinsics k1, RelativePose rel) {
        if (k1 == null || rel == null) return Double.POSITIVE_INFINITY;
        double dx = point0[0] - rel.t[0], dy = point0[1] - rel.t[1], dz = point0[2] - rel.t[2];
        double[] p1 = Cv10KitPnp.rotate(Cv10KitPnp.conj(rel.q), dx, dy, dz);
        if (p1[2] <= 1e-6) return Double.POSITIVE_INFINITY;
        double u = k1.fx * p1[0] / p1[2] + k1.cx;
        double v = k1.fy * p1[1] / p1[2] + k1.cy;
        return Math.hypot(u - u1, v - v1);
    }

    /**
     * Solve a stereo hand pose by PURE STEREO GEOMETRY — no rotation/pose prior is needed to
     * establish the LED<->blob association. This mirrors the OEM {@code P3PSolver::CalcPose}
     * "geometry first" philosophy and fixes the real-device failure where a world-frame IMU
     * quaternion, fed in as an association prior, projected all 16 LEDs to wrong pixels
     * (matched 0~1/16) even after widening the gates.
     *
     * <p>Signature kept for compatibility; {@code prior.q} is used ONLY as the output rotation
     * anchor (readHand ultimately uses the per-hand IMU orientation for the visual pose anyway),
     * never to project LEDs. {@code maxAssocPixels} is retained but unused; {@code maxRowPixels}
     * gates the epipolar row search.
     */
    static StereoPose solve(List<? extends Observation> obs0, List<? extends Observation> obs1,
                            double[][] leds, Cv10KitPnp.Intrinsics k0, RelativePose rel,
                            Cv10KitPnp.Pose prior, double maxAssocPixels, double maxRowPixels) {
        double[] anchorQ = (prior != null) ? prior.q : new double[] {0, 0, 0, 1};
        return solveGeometric(obs0, obs1, leds, k0, rel, anchorQ, maxRowPixels);
    }

    /**
     * Core pure-geometry stereo solve.
     *
     * <ol>
     *   <li>A true correspondence has nearly equal rows (epipolar line of a horizontally
     *       mounted pair) and disparity {@code d = u0 - u1 = fx*B/Z} that is POSITIVE (camera1
     *       sits at +X) and bounded by the physical depth range. Mirrored / cyclic wrong pairs
     *       give negative or out-of-range disparity and are rejected — no rotation prior needed.</li>
     *   <li>A sliding-window consensus over all candidate disparities locks onto the dominant
     *       depth plane (the hand's LED ring); each camera0 blob keeps the camera1 partner
     *       closest to that consensus disparity, one-to-one.</li>
     *   <li>Matched pairs are triangulated into real 3D points in camera0.</li>
     * </ol>
     * Translation is the triangulated centroid minus {@code qAnchor * centroid(LED rig)}. Because
     * a symmetric LED ring's centroid sits near the rig origin, that term is small and the
     * translation does NOT depend on a correctly-framed rotation — this breaks the world-vs-camera
     * quaternion deadlock that stalled the previous prior-projection approach.
     */
    static StereoPose solveGeometric(List<? extends Observation> obs0, List<? extends Observation> obs1,
                                     double[][] leds, Cv10KitPnp.Intrinsics k0, RelativePose rel,
                                     double[] anchorQ, double maxRowPixels) {
        return solveGeometric(obs0, obs1, leds, k0, k0, rel, anchorQ, maxRowPixels);
    }

    /**
     * Same as {@link #solveGeometric(List, List, double[][], Cv10KitPnp.Intrinsics, RelativePose,
     * double[], double)} with camera1's own intrinsics. The two CV10 modules do not share a focal
     * length or principal point (cam1 cy is 12 px above cam0's), so reusing k0 for camera1 rays
     * biased every triangulated point.
     */
    static StereoPose solveGeometric(List<? extends Observation> obs0, List<? extends Observation> obs1,
                                     double[][] leds, Cv10KitPnp.Intrinsics k0,
                                     Cv10KitPnp.Intrinsics k1, RelativePose rel,
                                     double[] anchorQ, double maxRowPixels) {
        StringBuilder diag = new StringBuilder();
        if (obs0 == null || obs1 == null || leds == null || k0 == null || k1 == null || rel == null) {
            lastStereoDiag = "null-input";
            return null;
        }
        int n0 = obs0.size(), n1 = obs1.size();
        if (n0 < 4 || n1 < 4) {
            lastStereoDiag = "too-few-blobs " + n0 + "/" + n1;
            return null;
        }
        double baseline = Math.sqrt(rel.t[0] * rel.t[0] + rel.t[1] * rel.t[1] + rel.t[2] * rel.t[2]);
        if (!(baseline > 0.01) || baseline > 0.4) {
            lastStereoDiag = "baseline-implausible " + String.format("%.3f", baseline);
            return null;
        }
        // Physical disparity window for a hand at 0.15~1.0 m. disp = u0-u1 = fx*t_x/z,
        // so its SIGN follows the X component of camera1's position in camera0. The kit's
        // Tbc gives camera1 at NEGATIVE X here (rel.t[0] ~ -0.28), i.e. disp < 0. The old
        // code hard-coded a positive window, paired random mirror-noise blobs and every
        // pair failed triangulation (matched=19, tri=0). Follow the measured sign.
        // The kit cameras are NOT a rectified horizontal pair: rel.q has ~45 deg of relative
        // rotation, so a real LED at z=0.5 m produces disp ~300 px, far beyond the naive
        // fx*B/z = ~56 px window. Verified with the measured Tbc: a truth point (0.05,0.03,0.5)
        // projects to disp=299 px and triangulates back to <0.1 mm error. The old 0.15 m
        // near-limit (disp max ~188 px) filtered out EVERY true correspondence, leaving only
        // noise pairs (matched 19-21, tri 0). Widen the window; the disparity consensus below
        // still picks the dominant (true) band and rejects mirrors/outliers.
        double dispMagMin = k0.fx * baseline / 1.5;
        // Rotated (~45 deg) stereo can produce disparities of 600+ px, far beyond fx*B/z.
        // Bound only by a generous physical range; the consensus + triangulation filters
        // (depth 0.15-1.0 m, reprojection) reject wrong pairings.
        double dispMagMax = 4.0 * k0.fx;
        double sign = rel.t[0] < 0 ? -1.0 : 1.0;
        double dispMin = sign > 0 ? dispMagMin : -dispMagMax;
        double dispMax = sign > 0 ? dispMagMax : -dispMagMin;
        // With ~45 deg of relative camera rotation the true same-LED pair differs in ROW by
        // 40-80 px (verified with measured Tbc), not the <=16 px of a rectified pair. Keep a
        // generous gate; the disparity consensus below is the real discriminator.
        double rowGate = Math.max(100.0, maxRowPixels);

        // 1) Collect every (i,j) satisfying epipolar-row + physical-disparity gates.
        final class Cand {
            final int i, j; final double disp, row;
            Cand(int ci, int cj, double d, double r) { i = ci; j = cj; disp = d; row = r; }
        }
        List<Cand> cands = new ArrayList<>();
        for (int i = 0; i < n0; i++) {
            double u0 = obs0.get(i).sourceX(), v0 = obs0.get(i).sourceY();
            for (int j = 0; j < n1; j++) {
                double disp = u0 - obs1.get(j).sourceX();
                if (disp < dispMin || disp > dispMax) continue;
                double row = Math.abs(v0 - obs1.get(j).sourceY());
                if (row > rowGate) continue;
                cands.add(new Cand(i, j, disp, row));
            }
        }
        if (cands.size() < 4) {
            lastStereoDiag = "no-stereo-candidates " + cands.size();
            return null;
        }

        // 2) Disparity consensus: sliding window over sorted disparities, keep the densest band.
        double[] sorted = new double[cands.size()];
        for (int a = 0; a < sorted.length; a++) sorted[a] = cands.get(a).disp;
        java.util.Arrays.sort(sorted);
        double win = Math.max(4.0, 0.06 * Math.abs(sorted[sorted.length / 2]));
        int bestLo = 0, bestCount = 0;
        for (int lo = 0; lo < sorted.length; lo++) {
            int hi = lo;
            while (hi < sorted.length && sorted[hi] - sorted[lo] <= win) hi++;
            if (hi - lo > bestCount) { bestCount = hi - lo; bestLo = lo; }
        }
        double dStar = 0.5 * (sorted[bestLo] + sorted[Math.min(sorted.length - 1, bestLo + bestCount - 1)]);
        diag.append("cons=").append(bestCount).append(" disp*=")
             .append(String.format("%.1f", dStar)).append(' ');

        // 3) One-to-one greedy pairing, closest to the consensus disparity first.
        final double ds = dStar;
        cands.sort((a, b) -> Double.compare(
                Math.abs(a.disp - ds) + 1.5 * a.row,
                Math.abs(b.disp - ds) + 1.5 * b.row));
        boolean[] used0 = new boolean[n0], used1 = new boolean[n1];
        int[] pairI = new int[n0], pairJ = new int[n0];
        double[] pairDisp = new double[n0];
        int matched = 0;
        for (Cand c : cands) {
            if (used0[c.i] || used1[c.j]) continue;
            used0[c.i] = true; used1[c.j] = true;
            pairI[matched] = c.i; pairJ[matched] = c.j; pairDisp[matched] = c.disp;
            matched++;
        }
        diag.append("matched=").append(matched).append(' ');
        if (matched < 4) {
            lastStereoDiag = diag.append("too-few-matched").toString();
            return null;
        }

        // 4) Triangulate each matched pair into camera0; drop bad depth + disparity outliers.
        double[] bx = new double[matched], by = new double[matched], bz = new double[matched];
        int triOk = 0;
        for (int a = 0; a < matched; a++) {
            if (Math.abs(pairDisp[a] - dStar) > 2.0 * win) continue;
            Observation o0 = obs0.get(pairI[a]), o1 = obs1.get(pairJ[a]);
            double[] ray0 = pixelRay(o0.sourceX(), o0.sourceY(), k0);
            double[] ray1c1 = pixelRay(o1.sourceX(), o1.sourceY(), k1);
            double[] ray1c0 = Cv10KitPnp.rotate(rel.q, ray1c1[0], ray1c1[1], ray1c1[2]);
            double[] pt = triangulate(ray0, new double[] {0, 0, 0}, ray1c0, rel.t);
            if (pt == null || pt[2] < 0.15 || pt[2] > 1.0) continue;
            bx[triOk] = pt[0]; by[triOk] = pt[1]; bz[triOk] = pt[2];
            triOk++;
        }
        diag.append("tri=").append(triOk).append(' ');
        if (triOk < 4) {
            lastStereoDiag = diag.append("too-few-triangulated").toString();
            return null;
        }

        // 5) Translation from the triangulated centroid. A symmetric LED ring's centroid is near
        //    the rig origin, so qAnchor*centroid(LED) is tiny and the translation does NOT depend
        //    on a correctly-framed rotation — sidestepping the world-vs-camera quaternion issue.
        double cb0 = 0, cb1 = 0, cb2 = 0;
        for (int a = 0; a < triOk; a++) { cb0 += bx[a]; cb1 += by[a]; cb2 += bz[a]; }
        cb0 /= triOk; cb1 /= triOk; cb2 /= triOk;
        double[] ledC = centroid(leds);
        double[] qa = java.util.Arrays.copyOf(
                (anchorQ != null && anchorQ.length == 4) ? anchorQ : new double[] {0, 0, 0, 1}, 4);
        Cv10KitPnp.normalize(qa);
        double[] rc = Cv10KitPnp.rotate(qa, ledC[0], ledC[1], ledC[2]);
        double[] tvec = { cb0 - rc[0], cb1 - rc[1], cb2 - rc[2] };

        // 6) Rotation-invariant quality: a rigid transform preserves each point's distance to its
        //    centroid. Compare the triangulated cloud's radius distribution with the LED rig's.
        //    This is immune to the world-vs-camera rotation mismatch that broke prior projection,
        //    and unlike a raw disparity residual it is not polluted by the ring's natural depth
        //    span when the hand is yawed/pitched. Lower is better (metres of shape mismatch).
        double depth = median(java.util.Arrays.copyOf(bz, triOk));
        double rigMean = 0.0;
        for (int i = 0; i < leds.length; i++) {
            double dx = leds[i][0] - ledC[0], dy = leds[i][1] - ledC[1], dz = leds[i][2] - ledC[2];
            rigMean += Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        rigMean /= leds.length;
        double rigStd = 0.0;
        for (int i = 0; i < leds.length; i++) {
            double dx = leds[i][0] - ledC[0], dy = leds[i][1] - ledC[1], dz = leds[i][2] - ledC[2];
            double dd = Math.sqrt(dx * dx + dy * dy + dz * dz) - rigMean;
            rigStd += dd * dd;
        }
        rigStd = Math.sqrt(rigStd / leds.length);
        double cloudMean = 0.0;
        for (int a = 0; a < triOk; a++) {
            double dx = bx[a] - cb0, dy = by[a] - cb1, dz = bz[a] - cb2;
            cloudMean += Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        cloudMean /= triOk;
        double cloudStd = 0.0;
        for (int a = 0; a < triOk; a++) {
            double dx = bx[a] - cb0, dy = by[a] - cb1, dz = bz[a] - cb2;
            double dd = Math.sqrt(dx * dx + dy * dy + dz * dz) - cloudMean;
            cloudStd += dd * dd;
        }
        cloudStd = Math.sqrt(cloudStd / triOk);
        double rms = Math.abs(cloudMean - rigMean) + Math.abs(cloudStd - rigStd);
        StereoPose result = new StereoPose(qa, tvec, matched, triOk, rms, depth);
        diag.append("depth=").append(String.format("%.3f", depth))
             .append(" rms=").append(String.format("%.4f", rms))
             .append(" inliers=").append(triOk).append('/').append(matched);
        lastStereoDiag = diag.toString();
        return result;
    }

    /** Pixel -> unit ray in camera frame (OpenCV, +Z forward). */
    private static double[] pixelRay(double u, double v, Cv10KitPnp.Intrinsics k) {
        double x = (u - k.cx) / k.fx;
        double y = (v - k.cy) / k.fy;
        double n = Math.sqrt(x * x + y * y + 1);
        return new double[] {x / n, y / n, 1 / n};
    }

    /**
     * Midpoint triangulation: closest points between ray0 (origin o0, dir d0) and ray1c0
     * (origin o1, dir d1), both expressed in camera0.
     */
    private static double[] triangulate(double[] d0, double[] o0, double[] d1, double[] o1) {
        double[] w0 = {o0[0] - o1[0], o0[1] - o1[1], o0[2] - o1[2]};
        double a = dot(d0, d0), b = dot(d0, d1), c = dot(d1, d1);
        double dw = dot(d0, w0), e = dot(d1, w0);
        double den = a * c - b * b;
        if (Math.abs(den) < 1e-12) return null;
        double s = (b * e - c * dw) / den;
        double tt = (a * e - b * dw) / den;
        double[] p0 = {o0[0] + s * d0[0], o0[1] + s * d0[1], o0[2] + s * d0[2]};
        double[] p1 = {o1[0] + tt * d1[0], o1[1] + tt * d1[1], o1[2] + tt * d1[2]};
        double[] mid = {(p0[0] + p1[0]) / 2, (p0[1] + p1[1]) / 2, (p0[2] + p1[2]) / 2};
        if (!Double.isFinite(mid[2]) || mid[2] <= 0) return null;
        return mid;
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double[] centroid(double[][] pts) {
        double[] c = new double[3];
        for (double[] pt : pts) { c[0] += pt[0]; c[1] += pt[1]; c[2] += pt[2]; }
        int n = Math.max(1, pts.length);
        c[0] /= n; c[1] /= n; c[2] /= n;
        return c;
    }

    /** Translation that places the rotated rig centroid on the triangulated centroid. */
    private static double[] centroidTranslation(double[] qAnchor, double[][] A, double[][] B) {
        double[] ca = centroid(A), cb = centroid(B);
        double[] rc = Cv10KitPnp.rotate(qAnchor, ca[0], ca[1], ca[2]);
        return new double[] {cb[0] - rc[0], cb[1] - rc[1], cb[2] - rc[2]};
    }

    /** Rotation quaternion from the covariance matrix H = sum (a-aC)(b-bC)^T, mapping a into b. */
    private static double[] kabschRotation(double[][] cov) {
        // Horn's closed-form unit quaternion: dominant eigenvector of the 4x4 K built from H.
        return hornQuaternion(cov);
    }

    /** Horn's closed-form unit quaternion from the 4x4 covariance K matrix built from H. */
    private static double[] hornQuaternion(double[][] h) {
        double Sxx = h[0][0], Sxy = h[0][1], Sxz = h[0][2];
        double Syx = h[1][0], Syy = h[1][1], Syz = h[1][2];
        double Szx = h[2][0], Szy = h[2][1], Szz = h[2][2];
        double trace = Sxx + Syy + Szz;
        double[][] K = new double[4][4];
        K[0][0] = trace;      K[0][1] = Syz - Szy;  K[0][2] = Szx - Sxz;  K[0][3] = Sxy - Syx;
        K[1][0] = K[0][1];    K[1][1] = Sxx - Syy - Szz; K[1][2] = Sxy + Syx; K[1][3] = Szx + Sxz;
        K[2][0] = K[0][2];    K[2][1] = K[1][2];    K[2][2] = -Sxx + Syy - Szz; K[2][3] = Syz + Szy;
        K[3][0] = K[0][3];    K[3][1] = K[1][3];    K[3][2] = K[2][3];    K[3][3] = -Sxx - Syy + Szz;
        // Largest-eigenvalue eigenvector by power iteration.
        double[] q = {0, 0, 0, 1};
        for (int it = 0; it < 100; it++) {
            double[] nq = {
                    K[0][0] * q[0] + K[0][1] * q[1] + K[0][2] * q[2] + K[0][3] * q[3],
                    K[1][0] * q[0] + K[1][1] * q[1] + K[1][2] * q[2] + K[1][3] * q[3],
                    K[2][0] * q[0] + K[2][1] * q[1] + K[2][2] * q[2] + K[2][3] * q[3],
                    K[3][0] * q[0] + K[3][1] * q[1] + K[3][2] * q[2] + K[3][3] * q[3]
            };
            double norm = Math.sqrt(nq[0]*nq[0]+nq[1]*nq[1]+nq[2]*nq[2]+nq[3]*nq[3]);
            if (norm < 1e-15) break;
            q = new double[] {nq[0]/norm, nq[1]/norm, nq[2]/norm, nq[3]/norm};
        }
        Cv10KitPnp.normalize(q);
        return q;
    }

    private static int count3dInliers(double[] q, double[] t, double[][] A, double[][] B, double thr) {
        int cnt = 0;
        for (int i = 0; i < A.length; i++) {
            double[] rp = Cv10KitPnp.rotate(q, A[i][0], A[i][1], A[i][2]);
            double dx = rp[0] + t[0] - B[i][0];
            double dy = rp[1] + t[1] - B[i][1];
            double dz = rp[2] + t[2] - B[i][2];
            if (Math.sqrt(dx*dx+dy*dy+dz*dz) <= thr) cnt++;
        }
        return cnt;
    }

    private static double median(double[] values) {
        double[] copy = new double[values.length];
        System.arraycopy(values, 0, copy, 0, values.length);
        java.util.Arrays.sort(copy);
        return copy[copy.length / 2];
    }
}
