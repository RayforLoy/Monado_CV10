// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * Closed-form Perspective-3-Point (P3P) solver, the software analogue of the OEM
 * {@code P3pDetect} stage seen in the PC driver's {@code HandlerDLL.dll}.
 *
 * <p>Given three 3D points (in the hand-rig frame) and their three normalised image rays (unit
 * vectors in the camera frame, obtained by un-projecting pixels through the intrinsics), P3P
 * recovers the rigid transform rig→camera without any initial pose. It reduces the law-of-cosines
 * system to a quartic in the depth ratio, roots it with Durand–Kerner, then recovers rotation by
 * analytic 3-point absolute orientation. Up to four physically valid solutions are returned; the
 * caller picks the one with the best consensus.
 *
 * <p>No Android or native dependency — independently unit-testable on a plain JVM.
 */
final class Cv10KitP3p {
    private Cv10KitP3p() {}

    /** Minimal complex number, used only by the quartic root finder. */
    private static final class C {
        final double r, i;
        C(double r, double i) { this.r = r; this.i = i; }
    }
    private static C csub(C a, C b) { return new C(a.r - b.r, a.i - b.i); }
    private static C cmul(C a, C b) { return new C(a.r * b.r - a.i * b.i, a.r * b.i + a.i * b.r); }
    private static C cdiv(C a, C b) {
        double d = b.r * b.r + b.i * b.i;
        return new C((a.r * b.r + a.i * b.i) / d, (a.i * b.r - a.r * b.i) / d);
    }

    private static double[] polyMul(double[] a, double[] b) {
        double[] out = new double[a.length + b.length - 1];
        for (int i = 0; i < a.length; i++)
            for (int j = 0; j < b.length; j++) out[i + j] += a[i] * b[j];
        return out;
    }
    private static double[] polyScale(double[] a, double s) {
        double[] out = a.clone();
        for (int i = 0; i < out.length; i++) out[i] *= s;
        return out;
    }
    private static double[] polyAddInto(double[] acc, double[] term) {
        for (int i = 0; i < term.length; i++) acc[i] += term[i];
        return acc;
    }
    /** Polynomials are ascending: index == power of w. */
    private static C polyEval(double[] c, C z) {
        C acc = new C(c[c.length - 1], 0);
        for (int k = c.length - 2; k >= 0; k--) {
            acc = cmul(acc, z);
            acc = new C(acc.r + c[k], acc.i);
        }
        return acc;
    }

    /**
     * Find real roots of a polynomial by Durand–Kerner (Weierstrass) iteration. Robust for the
     * degree-4 P3P quartic and far shorter than a full companion-matrix eigensolver.
     */
    private static double[] realRoots(double[] polyAsc) {
        int n = polyAsc.length - 1;
        // Normalise to monic.
        double lead = polyAsc[n];
        if (Math.abs(lead) < 1e-15) return new double[0];
        double[] p = new double[n + 1];
        for (int i = 0; i <= n; i++) p[i] = polyAsc[i] / lead;

        double radius = 1.0;
        for (int i = 0; i < n; i++) radius = Math.max(radius, Math.abs(p[i]));

        C[] z = new C[n];
        C stepBase = new C(0.4, 0.9);
        C cur = new C(1, 0);
        for (int k = 0; k < n; k++) {
            z[k] = new C(cur.r * radius, cur.i * radius);
            cur = cmul(cur, stepBase);
        }
        for (int iter = 0; iter < 300; iter++) {
            double maxStep = 0;
            for (int i = 0; i < n; i++) {
                C denom = new C(1, 0);
                for (int j = 0; j < n; j++) {
                    if (j == i) continue;
                    denom = cmul(denom, csub(z[i], z[j]));
                }
                if (Math.abs(denom.r) + Math.abs(denom.i) < 1e-14) continue;
                C dz = cdiv(polyEval(p, z[i]), denom);
                z[i] = csub(z[i], dz);
                maxStep = Math.max(maxStep, Math.hypot(dz.r, dz.i));
            }
            if (maxStep < 1e-12) break;
        }
        List<Double> real = new ArrayList<>();
        for (C root : z) {
            double scale = Math.max(1.0, Math.abs(root.r));
            if (Double.isFinite(root.r) && Math.abs(root.i) < 1e-6 * scale) real.add(root.r);
        }
        java.util.Collections.sort(real);
        // De-duplicate roots that converged to the same value.
        List<Double> unique = new ArrayList<>();
        for (double v : real) {
            if (unique.isEmpty() || Math.abs(v - unique.get(unique.size() - 1)) > 1e-5 * Math.max(1, Math.abs(v))) {
                unique.add(v);
            }
        }
        double[] out = new double[unique.size()];
        for (int i = 0; i < out.length; i++) out[i] = unique.get(i);
        return out;
    }

    private static double dist2(double[] a, double[] b) {
        double dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return dx * dx + dy * dy + dz * dz;
    }
    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1],
                a[2] * b[0] - a[0] * b[2],
                a[0] * b[1] - a[1] * b[0]};
    }
    private static double[] norm(double[] v) {
        double n = Math.sqrt(dot(v, v));
        if (n < 1e-15) return new double[] {1, 0, 0};
        return new double[] {v[0] / n, v[1] / n, v[2] / n};
    }
    private static double[] sub3(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    /** Quaternion {x,y,z,w} from a rotation matrix that maps rig vectors into the camera frame. */
    private static double[] quatFromMatrix(double[][] r) {
        double tr = r[0][0] + r[1][1] + r[2][2];
        double[] q = new double[4];
        if (tr > 0) {
            double s = 0.5 / Math.sqrt(tr + 1.0);
            q[3] = 0.25 / s;
            q[0] = (r[2][1] - r[1][2]) * s;
            q[1] = (r[0][2] - r[2][0]) * s;
            q[2] = (r[1][0] - r[0][1]) * s;
        } else if (r[0][0] > r[1][1] && r[0][0] > r[2][2]) {
            double s = 2 * Math.sqrt(1.0 + r[0][0] - r[1][1] - r[2][2]);
            q[3] = (r[2][1] - r[1][2]) / s;
            q[0] = 0.25 * s;
            q[1] = (r[0][1] + r[1][0]) / s;
            q[2] = (r[0][2] + r[2][0]) / s;
        } else if (r[1][1] > r[2][2]) {
            double s = 2 * Math.sqrt(1.0 + r[1][1] - r[0][0] - r[2][2]);
            q[3] = (r[0][2] - r[2][0]) / s;
            q[0] = (r[0][1] + r[1][0]) / s;
            q[1] = 0.25 * s;
            q[2] = (r[1][2] + r[2][1]) / s;
        } else {
            double s = 2 * Math.sqrt(1.0 + r[2][2] - r[0][0] - r[1][1]);
            q[3] = (r[1][0] - r[0][1]) / s;
            q[0] = (r[0][2] + r[2][0]) / s;
            q[1] = (r[1][2] + r[2][1]) / s;
            q[2] = 0.25 * s;
        }
        Cv10KitPnp.normalize(q);
        return q;
    }

    /**
     * Analytic rigid transform mapping three rig points {@code P} onto three camera-frame points
     * {@code Q} (both ordered, non-collinear). Builds orthonormal triads from each point set.
     */
    private static Cv10KitPnp.Pose orient3(double[][] P, double[][] Q) {
        double[] wa = norm(sub3(P[1], P[0]));
        double[] wtmp = sub3(P[2], P[0]);
        double[] wc = norm(cross(wa, wtmp));
        double[] wb = cross(wc, wa);

        double[] ca = norm(sub3(Q[1], Q[0]));
        double[] ctmp = sub3(Q[2], Q[0]);
        double[] cc = norm(cross(ca, ctmp));
        double[] cb = cross(cc, ca);

        // R[i][j] maps rig basis (wa,wb,wc) to camera basis (ca,cb,cc).
        double[][] r = new double[3][3];
        double[][] w = {wa, wb, wc};
        double[][] c = {ca, cb, cc};
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++)
                r[i][j] = c[0][i] * w[0][j] + c[1][i] * w[1][j] + c[2][i] * w[2][j];

        double[] q = quatFromMatrix(r);
        // t = Q0 - R * P0
        double[] rp = Cv10KitPnp.rotate(q, P[0][0], P[0][1], P[0][2]);
        double[] t = new double[] {Q[0][0] - rp[0], Q[0][1] - rp[1], Q[0][2] - rp[2]};
        return new Cv10KitPnp.Pose(q, t, 0, 0, 0);
    }

    /**
     * Solve P3P from three 3D rig points and their three unit image rays in the camera frame.
     *
     * @return up to four candidate poses (rig→camera); caller ranks by consensus
     */
    static List<Cv10KitPnp.Pose> solve(double[][] pts, double[][] rays) {
        List<Cv10KitPnp.Pose> out = new ArrayList<>();
        if (pts.length < 3 || rays.length < 3) return out;

        double[][] P = {pts[0], pts[1], pts[2]};
        double[][] u = {norm(rays[0]), norm(rays[1]), norm(rays[2])};

        double A = dist2(P[1], P[2]); // a^2, opposite P0, between rays 1,2
        double B = dist2(P[0], P[2]); // b^2, opposite P1, between rays 0,2
        double C = dist2(P[0], P[1]); // c^2, opposite P2, between rays 0,1
        if (A < 1e-12 || B < 1e-12 || C < 1e-12) return out;

        double u1 = dot(u[0], u[1]); // cos angle between rays 0,1 (side c)
        double u2 = dot(u[0], u[2]); // cos angle between rays 0,2 (side b)
        double u3 = dot(u[1], u[2]); // cos angle between rays 1,2 (side a)
        u1 = Math.max(-1, Math.min(1, u1));
        u2 = Math.max(-1, Math.min(1, u2));
        u3 = Math.max(-1, Math.min(1, u3));

        // v = y/x, w = z/x. Nv(w)/Dv(w) derived by eliminating v from the two cosine-law
        // quadratics (see class docs). Substituting back yields a quartic in w.
        double n0 = -(A + B - C);
        double n1 = 2 * u2 * (A - C);
        double n2 = (B + C - A);
        double d0 = -2 * B * u1;
        double d1 = 2 * B * u3;
        double[] Nv = {n0, n1, n2};
        double[] Dv = {d0, d1};

        double[] term1 = polyScale(polyMul(Nv, Nv), -B);
        double[] wNv = polyMul(new double[] {0, 1}, Nv); // w * Nv
        double[] term2 = polyScale(polyMul(wNv, Dv), 2 * B * u3);
        double[] Dv2 = polyMul(Dv, Dv);
        double[] coeff3 = {A, -2 * A * u2, A - B};
        double[] term3 = polyMul(coeff3, Dv2);

        int deg = Math.max(term1.length, Math.max(term2.length, term3.length));
        double[] quartic = new double[deg];
        polyAddInto(quartic, term1);
        polyAddInto(quartic, term2);
        polyAddInto(quartic, term3);

        double[] roots = realRoots(quartic);
        for (double w : roots) {
            double dv = d0 + d1 * w;
            if (Math.abs(dv) < 1e-12) continue;
            double v = (n0 + n1 * w + n2 * w * w) / dv;
            double denomX = v * v + w * w - 2 * v * w * u3;
            if (denomX <= 1e-12) continue;
            double x2 = A / denomX;
            if (x2 <= 0 || !Double.isFinite(x2)) continue;
            double x = Math.sqrt(x2);
            double y = v * x;
            double z = w * x;
            if (x <= 0 || y <= 0 || z <= 0) continue;
            if (x > 10 || y > 10 || z > 10) continue;

            double[][] Q = {
                    new double[] {x * u[0][0], x * u[0][1], x * u[0][2]},
                    new double[] {y * u[1][0], y * u[1][1], y * u[1][2]},
                    new double[] {z * u[2][0], z * u[2][1], z * u[2][2]}
            };
            Cv10KitPnp.Pose pose = orient3(P, Q);

            // Validate: the recovered pose must reproduce the input ray directions.
            boolean ok = true;
            for (int i = 0; i < 3; i++) {
                double[] rp = Cv10KitPnp.rotate(pose.q, P[i][0], P[i][1], P[i][2]);
                double[] cam = new double[] {rp[0] + pose.t[0], rp[1] + pose.t[1], rp[2] + pose.t[2]};
                double nrm = Math.sqrt(dot(cam, cam));
                if (nrm < 1e-9) { ok = false; break; }
                double aligns = dot(new double[] {cam[0] / nrm, cam[1] / nrm, cam[2] / nrm}, u[i]);
                if (aligns < 0.9999) { ok = false; break; }
            }
            if (ok && pose.t[2] > 0.02 && pose.t[2] < 5.0) out.add(pose);
        }
        return out;
    }
}
