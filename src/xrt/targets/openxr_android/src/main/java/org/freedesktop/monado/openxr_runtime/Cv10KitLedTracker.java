// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Classical stereo LED tracker for the 6DoF kit controllers.
 *
 * Short-exposure frames show the controller LEDs as bright blobs on a near-black
 * background. Blobs are detected per camera, undistorted (equidistant fisheye),
 * matched across the stereo pair, triangulated into the locator body frame, and
 * registered against the known 16-LED ring geometry from the OEM hand template
 * (hand-config.bin) with a RANSAC/Kabsch point-set registration. This replaces
 * the HiAI-based detection in libVR6Dof.so, which cannot run on non-Huawei
 * hardware (vendor compute libraries are absent).
 */
final class Cv10KitLedTracker {
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;
    private static final int BLOB_THRESHOLD = 110;
    private static final int MAX_BLOBS = 48;
    private static final double MATCH_GAP_BASE = 0.003;
    private static final double MATCH_GAP_DEPTH = 0.010;
    private static final double CLUSTER_DIST = 0.15;
    private static final double INLIER_DIST = 0.006;
    private static final double ACCEPT_RESID = 0.004;
    private static final int ACCEPT_INLIERS = 5;
    private static final int RANSAC_ITERS = 300;

    private static final class Cam {
        double fx, fy, cx, cy;
        double[] kb;      // equidistant coefficients [k1,k2,k3,k4]
        double[] R;       // body-from-camera rotation (row-major 3x3)
        double[] C;       // camera center in body frame
    }

    private final Cam[] cams = new Cam[2];
    private final double[][] modelLeft;
    private final double[][] modelRight;
    private final Map<String, List<int[]>> modelTriplesLeft = new HashMap<>();
    private final Map<String, List<int[]>> modelTriplesRight = new HashMap<>();
    private final List<int[]> tripleListLeft = new ArrayList<>();
    private final List<double[]> tripleDistsLeft = new ArrayList<>();
    private final List<int[]> tripleListRight = new ArrayList<>();
    private final List<double[]> tripleDistsRight = new ArrayList<>();
    private final Random rng = new Random(12345);
    private double[] lastRtLeft;
    private double[] lastRtRight;
    private final java.util.ArrayDeque<double[][]> recentPoints = new java.util.ArrayDeque<>();

    static volatile String lastStatus = "ledTracker=init";

    Cv10KitLedTracker(Cv10KitCalibration.CameraCalibration[] cameras, byte[] handTemplate) {
        for (int i = 0; i < 2; i++) {
            Cv10KitCalibration.CameraCalibration c = cameras[i];
            Cam cam = new Cam();
            cam.fx = c.intrinsics[0];
            cam.fy = c.intrinsics[1];
            cam.cx = c.intrinsics[2];
            cam.cy = c.intrinsics[3];
            // Authored distortion order is [k1,k2,p1,p2,k3,k4,k5,k6]; the equidistant
            // model uses [k1,k2,k3,k4] = indices [0,1,3,4] (validated offline).
            cam.kb = new double[] {c.distortion[0], c.distortion[1], c.distortion[3], c.distortion[4]};
            // tbc quaternion is stored xyzw; tbc maps camera coords into the body frame.
            double[] q = new double[] {c.tbc[0], c.tbc[1], c.tbc[2], c.tbc[3]};
            cam.R = quatToMatrix(q[0], q[1], q[2], q[3]);
            cam.C = new double[] {c.tbc[4], c.tbc[5], c.tbc[6]};
            cams[i] = cam;
        }
        modelLeft = parseLedModel(handTemplate, 0);
        modelRight = parseLedModel(handTemplate, 0xc18);
        indexTriples(modelLeft, modelTriplesLeft);
        indexTriples(modelRight, modelTriplesRight);
        buildTripleList(modelLeft, modelTriplesLeft, tripleListLeft, tripleDistsLeft);
        buildTripleList(modelRight, modelTriplesRight, tripleListRight, tripleDistsRight);
    }

    private static double[][] parseLedModel(byte[] template, int base) {
        ByteBuffer data = ByteBuffer.wrap(template).order(ByteOrder.LITTLE_ENDIAN);
        double[][] points = new double[16][3];
        for (int i = 0; i < 16; i++) {
            int at = base + 0x1a8 + i * 0x1c;
            for (int axis = 0; axis < 3; axis++) {
                points[i][axis] = data.getFloat(at + axis * 4);
            }
        }
        return points;
    }

    // ---- per-frame entry point -------------------------------------------------

    static final class Result {
        Cv10KitReport.HmdPose left;
        Cv10KitReport.HmdPose right;
    }

    /** Runs detection/registration on one short-exposure frame. rigHmd is the locator
     *  pose in HMD frame (from HeadPose.toHmd) near the frame timestamp. */
    Result update(Cv10KitReport.StereoFrame frame, Cv10KitReport.HmdPose rigHmd) {
        Result result = new Result();
        List<double[]> blobs0 = detectBlobs(frame.camera0, WIDTH, HEIGHT);
        List<double[]> blobs1 = detectBlobs(frame.camera1, WIDTH, HEIGHT);
        if (blobs0.size() < 4 || blobs1.size() < 4) {
            lastStatus = "ledTracker=fewBlobs " + blobs0.size() + "/" + blobs1.size();
            return result;
        }
        double[][] pts = matchAndTriangulate(blobs0, blobs1);
        if (pts.length < 4) {
            lastStatus = "ledTracker=fewMatches " + pts.length;
            return result;
        }
        // Accumulate the last few frames' points for acquisition: only a subset of
        // LEDs is lit per short frame, so a single frame may not reach 5 points.
        recentPoints.addLast(pts);
        while (recentPoints.size() > 3) {
            recentPoints.removeFirst();
        }
        List<double[]> unionList = new ArrayList<>();
        for (double[][] framePts : recentPoints) {
            java.util.Collections.addAll(unionList, framePts);
        }
        double[][] unionPts = unionList.toArray(new double[0][]);
        List<double[][]> clusters = cluster(unionPts);
        StringBuilder status = new StringBuilder("ledTracker=pts").append(pts.length)
                .append(" clusters=").append(clusters.size());
        double residL = Double.MAX_VALUE;
        double residR = Double.MAX_VALUE;
        // Maintain existing locks first (cheap, runs on current-frame points only);
        // acquisition below only fills sides that prediction could not maintain.
        if (lastRtLeft != null) {
            Registration reg = refineFromPrediction(lastRtLeft, modelLeft, pts);
            if (reg != null) {
                result.left = toHmd(reg.R, reg.t, rigHmd);
                System.arraycopy(reg.R, 0, lastRtLeft, 0, 9);
                System.arraycopy(reg.t, 0, lastRtLeft, 9, 3);
                residL = reg.resid;
                status.append(" Lpred:").append(reg.inliers);
            }
        }
        if (lastRtRight != null) {
            Registration reg = refineFromPrediction(lastRtRight, modelRight, pts);
            if (reg != null) {
                result.right = toHmd(reg.R, reg.t, rigHmd);
                System.arraycopy(reg.R, 0, lastRtRight, 0, 9);
                System.arraycopy(reg.t, 0, lastRtRight, 9, 3);
                residR = reg.resid;
                status.append(" Rpred:").append(reg.inliers);
            }
        }
        for (double[][] clusterPts : clusters) {
            double[][] remaining = clusterPts;
            // A cluster may contain both controllers (held close): register one,
            // remove its inliers, then try the remainder for the other side.
            for (int round = 0; round < 2 && remaining.length >= ACCEPT_INLIERS; round++) {
                Registration regL = register(remaining, modelLeft, tripleListLeft, tripleDistsLeft);
                Registration regR = register(remaining, modelRight, tripleListRight, tripleDistsRight);
                Registration best;
                boolean left;
                if (regL != null && regR != null) {
                    left = regL.inliers != regR.inliers ? regL.inliers > regR.inliers
                            : regL.resid <= regR.resid;
                    best = left ? regL : regR;
                } else if (regL != null) {
                    best = regL; left = true;
                } else if (regR != null) {
                    best = regR; left = false;
                } else {
                    break;
                }
                if (best.inliers < ACCEPT_INLIERS || best.resid > ACCEPT_RESID) {
                    break;
                }
                double tNorm = Math.sqrt(best.t[0] * best.t[0] + best.t[1] * best.t[1]
                        + best.t[2] * best.t[2]);
                if (tNorm < 0.12 || tNorm > 2.0) {
                    break;
                }
                double[] previous = left ? lastRtLeft : lastRtRight;
                if (previous != null) {
                    double jump = Math.sqrt(
                            (best.t[0] - previous[9]) * (best.t[0] - previous[9])
                            + (best.t[1] - previous[10]) * (best.t[1] - previous[10])
                            + (best.t[2] - previous[11]) * (best.t[2] - previous[11]));
                    if (jump > 0.30) {
                        break;
                    }
                }
                double[] rt = new double[12];
                System.arraycopy(best.R, 0, rt, 0, 9);
                System.arraycopy(best.t, 0, rt, 9, 3);
                if (left) {
                    if (result.left == null) {
                        result.left = toHmd(best.R, best.t, rigHmd);
                        lastRtLeft = rt;
                        residL = best.resid;
                    }
                } else if (result.right == null) {
                    result.right = toHmd(best.R, best.t, rigHmd);
                    lastRtRight = rt;
                    residR = best.resid;
                }
                status.append(left ? " L:" : " R:").append(best.inliers)
                        .append('@').append(Math.round(best.resid * 1000));
                boolean[] usedObs = new boolean[remaining.length];
                if (best.matchObs != null) {
                    for (int j : best.matchObs) {
                        if (j >= 0) usedObs[j] = true;
                    }
                }
                List<double[]> rest = new ArrayList<>();
                for (int j = 0; j < remaining.length; j++) {
                    if (!usedObs[j]) rest.add(remaining[j]);
                }
                remaining = rest.toArray(new double[0][]);
            }
        }

        // Both sides locked to the same physical controller (mirror-model ambiguity):
        // keep only the better-fitting side this frame.
        if (result.left != null && result.right != null) {
            double dx = result.left.x - result.right.x;
            double dy = result.left.y - result.right.y;
            double dz = result.left.z - result.right.z;
            if (dx * dx + dy * dy + dz * dz < 0.0036) {
                if (residL <= residR) {
                    result.right = null;
                } else {
                    result.left = null;
                }
                status.append(" dedupe");
            }
        }
        lastStatus = status.toString();
        return result;
    }

    private static Cv10KitReport.HmdPose toHmd(double[] R, double[] t, Cv10KitReport.HmdPose rig) {
        // P_hmd = rigPose ∘ (R, t): rotate controller offset by rig orientation.
        double[] q = quatFromMatrix(R);
        double px = R[0] * 0 + t[0], py = t[1], pz = t[2];
        double rx = rig.qx, ry = rig.qy, rz = rig.qz, rw = rig.qw;
        double ox = px, oy = py, oz = pz;
        double[] rotated = rotateVector(rx, ry, rz, rw, ox, oy, oz);
        double[] combined = quatMultiply(rx, ry, rz, rw, q[0], q[1], q[2], q[3]);
        return Cv10KitReport.HmdPose.of(
                (float) (rig.x + rotated[0]), (float) (rig.y + rotated[1]), (float) (rig.z + rotated[2]),
                (float) combined[0], (float) combined[1], (float) combined[2], (float) combined[3]);
    }

    // ---- blob detection --------------------------------------------------------

    private static List<double[]> detectBlobs(byte[] image, int width, int height) {
        boolean[] seen = new boolean[width * height];
        int[] stack = new int[width * height];
        List<double[]> blobs = new ArrayList<>();
        for (int start = 0; start < image.length; start++) {
            if ((image[start] & 0xff) <= BLOB_THRESHOLD || seen[start]) {
                continue;
            }
            int size = 0;
            double sumW = 0, sumX = 0, sumY = 0;
            int sp = 0;
            stack[sp++] = start;
            seen[start] = true;
            while (sp > 0) {
                int at = stack[--sp];
                int x = at % width;
                int y = at / width;
                int value = image[at] & 0xff;
                double w = Math.max(value - 50, 1);
                sumW += w;
                sumX += (x + 0.5) * w;
                sumY += (y + 0.5) * w;
                size++;
                if (x > 0 && !seen[at - 1] && (image[at - 1] & 0xff) > BLOB_THRESHOLD) {
                    seen[at - 1] = true; stack[sp++] = at - 1;
                }
                if (x < width - 1 && !seen[at + 1] && (image[at + 1] & 0xff) > BLOB_THRESHOLD) {
                    seen[at + 1] = true; stack[sp++] = at + 1;
                }
                if (y > 0 && !seen[at - width] && (image[at - width] & 0xff) > BLOB_THRESHOLD) {
                    seen[at - width] = true; stack[sp++] = at - width;
                }
                if (y < height - 1 && !seen[at + width] && (image[at + width] & 0xff) > BLOB_THRESHOLD) {
                    seen[at + width] = true; stack[sp++] = at + width;
                }
            }
            if (size >= 2 && size <= 600) {
                blobs.add(new double[] {sumX / sumW, sumY / sumW, size});
            }
        }
        blobs.sort((a, b) -> Double.compare(b[2], a[2]));
        if (blobs.size() > MAX_BLOBS) {
            return new ArrayList<>(blobs.subList(0, MAX_BLOBS));
        }
        return blobs;
    }

    // ---- undistortion + rays ---------------------------------------------------

    private double[] undistortRay(int camIndex, double u, double v) {
        Cam cam = cams[camIndex];
        double xd = (u - cam.cx) / cam.fx;
        double yd = (v - cam.cy) / cam.fy;
        double rd = Math.hypot(xd, yd);
        double theta;
        if (rd < 1e-9) {
            theta = 0;
        } else {
            double[] k = cam.kb;
            theta = rd;
            for (int i = 0; i < 30; i++) {
                double t2 = theta * theta;
                double f = theta + k[0] * theta * t2 + k[1] * theta * t2 * t2
                        + k[2] * theta * t2 * t2 * t2 + k[3] * theta * t2 * t2 * t2 * t2 - rd;
                double df = 1 + 3 * k[0] * t2 + 5 * k[1] * t2 * t2
                        + 7 * k[2] * t2 * t2 * t2 + 9 * k[3] * t2 * t2 * t2 * t2;
                theta -= f / df;
            }
        }
        double s = rd < 1e-9 ? 0 : Math.sin(theta) / rd;
        double[] rayCam = new double[] {xd * s, yd * s, Math.cos(theta)};
        return applyR(cam.R, rayCam);
    }

    private double[][] matchAndTriangulate(List<double[]> blobs0, List<double[]> blobs1) {
        int n0 = blobs0.size(), n1 = blobs1.size();
        double[][] rays0 = new double[n0][];
        double[][] rays1 = new double[n1][];
        for (int i = 0; i < n0; i++) rays0[i] = undistortRay(0, blobs0.get(i)[0], blobs0.get(i)[1]);
        for (int i = 0; i < n1; i++) rays1[i] = undistortRay(1, blobs1.get(i)[0], blobs1.get(i)[1]);
        List<double[]> candidates = new ArrayList<>(); // gap, i, j, px,py,pz
        for (int i = 0; i < n0; i++) {
            for (int j = 0; j < n1; j++) {
                double[] hit = intersectRay(cams[0].C, rays0[i], cams[1].C, rays1[j]);
                if (hit == null) continue;
                double gap = hit[3], s = hit[4], t = hit[5];
                if (s < 0.1 || t < 0.1 || 0.5 * (s + t) > 2.0) continue;
                candidates.add(new double[] {gap, i, j, hit[0], hit[1], hit[2]});
            }
        }
        candidates.sort((a, b) -> Double.compare(a[0], b[0]));
        boolean[] used0 = new boolean[n0];
        boolean[] used1 = new boolean[n1];
        List<double[]> points = new ArrayList<>();
        for (double[] cand : candidates) {
            int i = (int) cand[1], j = (int) cand[2];
            if (used0[i] || used1[j]) continue;
            double depth = dist(cand[3], cand[4], cand[5], cams[0].C);
            if (cand[0] > MATCH_GAP_BASE + MATCH_GAP_DEPTH * depth * depth) continue;
            used0[i] = true;
            used1[j] = true;
            points.add(new double[] {cand[3], cand[4], cand[5]});
        }
        return points.toArray(new double[0][]);
    }

    private static double[] intersectRay(double[] C0, double[] d0, double[] C1, double[] d1) {
        double wx = C0[0] - C1[0], wy = C0[1] - C1[1], wz = C0[2] - C1[2];
        double b = d0[0] * d1[0] + d0[1] * d1[1] + d0[2] * d1[2];
        double dd = d0[0] * wx + d0[1] * wy + d0[2] * wz;
        double e = d1[0] * wx + d1[1] * wy + d1[2] * wz;
        double den = 1.0 - b * b;
        if (Math.abs(den) < 1e-12) return null;
        double s = (b * e - dd) / den;
        double t = (e - b * dd) / den;
        double[] p0 = new double[] {C0[0] + d0[0] * s, C0[1] + d0[1] * s, C0[2] + d0[2] * s};
        double[] p1 = new double[] {C1[0] + d1[0] * t, C1[1] + d1[1] * t, C1[2] + d1[2] * t};
        return new double[] {0.5 * (p0[0] + p1[0]), 0.5 * (p0[1] + p1[1]), 0.5 * (p0[2] + p1[2]),
                dist(p0, p1), s, t};
    }

    // ---- clustering + RANSAC registration --------------------------------------

    private static List<double[][]> cluster(double[][] pts) {
        boolean[] used = new boolean[pts.length];
        List<double[][]> out = new ArrayList<>();
        for (int i = 0; i < pts.length; i++) {
            if (used[i]) continue;
            List<double[]> group = new ArrayList<>();
            List<Integer> queue = new ArrayList<>();
            queue.add(i);
            used[i] = true;
            while (!queue.isEmpty()) {
                int cur = queue.remove(queue.size() - 1);
                group.add(pts[cur]);
                for (int j = 0; j < pts.length; j++) {
                    if (!used[j] && dist(pts[cur], pts[j]) < CLUSTER_DIST) {
                        used[j] = true;
                        queue.add(j);
                    }
                }
            }
            out.add(group.toArray(new double[0][]));
        }
        return out;
    }

    private static void buildTripleList(double[][] model, Map<String, List<int[]>> index,
            List<int[]> list, List<double[]> dists) {
        for (List<int[]> triples : index.values()) {
            for (int[] tri : triples) {
                list.add(tri);
                dists.add(sortedDists(model[tri[0]], model[tri[1]], model[tri[2]]));
            }
        }
    }

    private void indexTriples(double[][] model, Map<String, List<int[]>> index) {
        for (int a = 0; a < model.length; a++) {
            for (int b = a + 1; b < model.length; b++) {
                for (int c = b + 1; c < model.length; c++) {
                    double[] ds = sortedDists(model[a], model[b], model[c]);
                    String key = keyOf(ds);
                    index.computeIfAbsent(key, k -> new ArrayList<>()).add(new int[] {a, b, c});
                }
            }
        }
    }

    private static String keyOf(double[] ds) {
        return Math.round(ds[0] * 1000) + "," + Math.round(ds[1] * 1000) + "," + Math.round(ds[2] * 1000);
    }

    private static double[] sortedDists(double[] a, double[] b, double[] c) {
        double[] ds = new double[] {dist(a, b), dist(a, c), dist(b, c)};
        java.util.Arrays.sort(ds);
        return ds;
    }

    private static final class Registration {
        double[] R;
        double[] t;
        int inliers;
        double resid;
        int[] matchObs;
    }

    private Registration register(double[][] obs, double[][] model,
            List<int[]> tripleList, List<double[]> tripleDists) {
        int n = obs.length;
        if (n < 4) return null;
        Registration best = null;
        int[][] perms = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        for (int iter = 0; iter < RANSAC_ITERS; iter++) {
            int a = rng.nextInt(n), b = rng.nextInt(n), c = rng.nextInt(n);
            if (a == b || b == c || a == c) continue;
            double[] ds = sortedDists(obs[a], obs[b], obs[c]);
            List<int[]> candTriples = new ArrayList<>();
            for (int t = 0; t < tripleList.size() && candTriples.size() < 10; t++) {
                double[] md = tripleDists.get(t);
                if (Math.abs(md[0] - ds[0]) < 0.006 && Math.abs(md[1] - ds[1]) < 0.006
                        && Math.abs(md[2] - ds[2]) < 0.006) {
                    candTriples.add(tripleList.get(t));
                }
            }
            if (candTriples.isEmpty()) continue;
            double[][] obsTri = new double[][] {obs[a], obs[b], obs[c]};
            double odab = dist(obs[a], obs[b]), odac = dist(obs[a], obs[c]), odbc = dist(obs[b], obs[c]);
            for (int[] mtri : candTriples) {
                int[] bestPerm = null;
                double bestErr = Double.MAX_VALUE;
                for (int[] perm : perms) {
                    double err = Math.abs(dist(model[mtri[perm[0]]], model[mtri[perm[1]]]) - odab)
                            + Math.abs(dist(model[mtri[perm[0]]], model[mtri[perm[2]]]) - odac)
                            + Math.abs(dist(model[mtri[perm[1]]], model[mtri[perm[2]]]) - odbc);
                    if (err < bestErr) {
                        bestErr = err;
                        bestPerm = perm;
                    }
                }
                double[][] modelTri = new double[][] {
                        model[mtri[bestPerm[0]]], model[mtri[bestPerm[1]]], model[mtri[bestPerm[2]]]};
                double[] Rt = kabsch(modelTri, obsTri);
                if (Rt == null) continue;
                Registration reg = scoreRegistration(Rt, model, obs);
                if (best == null || reg.inliers > best.inliers
                        || (reg.inliers == best.inliers && reg.resid < best.resid)) {
                    best = reg;
                }
                if (best != null && best.inliers >= 10) break;
            }
            if (best != null && best.inliers >= 10) break;
        }
        if (best == null || best.inliers < 4) return null;
        // Refine with inlier assignments.
        for (int round = 0; round < 3; round++) {
            double[] Rt = new double[12];
            System.arraycopy(best.R, 0, Rt, 0, 9);
            System.arraycopy(best.t, 0, Rt, 9, 3);
            Registration refined = refine(Rt, model, obs);
            if (refined == null) break;
            if (refined.inliers >= best.inliers) best = refined;
            else break;
        }
        return best;
    }

    private Registration scoreRegistration(double[] Rt, double[][] model, double[][] obs) {
        Registration reg = new Registration();
        reg.R = java.util.Arrays.copyOfRange(Rt, 0, 9);
        reg.t = java.util.Arrays.copyOfRange(Rt, 9, 12);
        reg.matchObs = new int[model.length];
        java.util.Arrays.fill(reg.matchObs, -1);
        double sumSq = 0;
        int count = 0;
        boolean[] obsUsed = new boolean[obs.length];
        for (int i = 0; i < model.length; i++) {
            double[] pred = applyRt(Rt, model[i]);
            int bestJ = -1;
            double bestD = Double.MAX_VALUE;
            for (int j = 0; j < obs.length; j++) {
                if (obsUsed[j]) continue;
                double d = dist(pred, obs[j]);
                if (d < bestD) { bestD = d; bestJ = j; }
            }
            if (bestJ >= 0 && bestD < INLIER_DIST) {
                obsUsed[bestJ] = true;
                reg.matchObs[i] = bestJ;
                count++;
                sumSq += bestD * bestD;
            }
        }
        reg.inliers = count;
        reg.resid = count > 0 ? Math.sqrt(sumSq / count) : Double.MAX_VALUE;
        return reg;
    }

    private Registration refineFromPrediction(double[] prediction, double[][] model, double[][] obs) {
        if (obs.length < 4) return null;
        List<double[]> modelPts = new ArrayList<>();
        List<double[]> obsPts = new ArrayList<>();
        boolean[] obsUsed = new boolean[obs.length];
        for (double[] mp : model) {
            double[] pred = applyRt(prediction, mp);
            int bestJ = -1;
            double bestD = Double.MAX_VALUE;
            for (int j = 0; j < obs.length; j++) {
                if (obsUsed[j]) continue;
                double d = dist(pred, obs[j]);
                if (d < bestD) { bestD = d; bestJ = j; }
            }
            if (bestJ >= 0 && bestD < 0.030) {
                obsUsed[bestJ] = true;
                modelPts.add(mp);
                obsPts.add(obs[bestJ]);
            }
        }
        if (modelPts.size() < 4) return null;
        double[] Rt = kabsch(modelPts.toArray(new double[0][]), obsPts.toArray(new double[0][]));
        if (Rt == null) return null;
        Registration reg = scoreRegistration(Rt, model, obs);
        if (reg.inliers < 4 || reg.resid >= ACCEPT_RESID) return null;
        double jump = Math.sqrt(
                (reg.t[0] - prediction[9]) * (reg.t[0] - prediction[9])
                + (reg.t[1] - prediction[10]) * (reg.t[1] - prediction[10])
                + (reg.t[2] - prediction[11]) * (reg.t[2] - prediction[11]));
        return jump <= 0.12 ? reg : null;
    }

    private Registration refine(double[] Rt, double[][] model, double[][] obs) {
        List<double[]> modelPts = new ArrayList<>();
        List<double[]> obsPts = new ArrayList<>();
        boolean[] obsUsed = new boolean[obs.length];
        for (double[] mp : model) {
            double[] pred = applyRt(Rt, mp);
            int bestJ = -1;
            double bestD = Double.MAX_VALUE;
            for (int j = 0; j < obs.length; j++) {
                if (obsUsed[j]) continue;
                double d = dist(pred, obs[j]);
                if (d < bestD) { bestD = d; bestJ = j; }
            }
            if (bestJ >= 0 && bestD < INLIER_DIST) {
                obsUsed[bestJ] = true;
                modelPts.add(mp);
                obsPts.add(obs[bestJ]);
            }
        }
        if (modelPts.size() < 4) return null;
        double[] refinedRt = kabsch(modelPts.toArray(new double[0][]), obsPts.toArray(new double[0][]));
        if (refinedRt == null) return null;
        return scoreRegistration(refinedRt, model, obs);
    }

    // ---- rigid transforms -------------------------------------------------------

    private static double[] applyRt(double[] Rt, double[] p) {
        return new double[] {
                Rt[0] * p[0] + Rt[1] * p[1] + Rt[2] * p[2] + Rt[9],
                Rt[3] * p[0] + Rt[4] * p[1] + Rt[5] * p[2] + Rt[10],
                Rt[6] * p[0] + Rt[7] * p[1] + Rt[8] * p[2] + Rt[11]};
    }

    private static double[] applyR(double[] R, double[] p) {
        return new double[] {
                R[0] * p[0] + R[1] * p[1] + R[2] * p[2],
                R[3] * p[0] + R[4] * p[1] + R[5] * p[2],
                R[6] * p[0] + R[7] * p[1] + R[8] * p[2]};
    }

    /** Kabsch: returns [R(9) | t(3)] mapping model points onto observed points. */
    private static double[] kabsch(double[][] model, double[][] obs) {
        int n = model.length;
        if (n < 3) return null;
        double[] mc = centroid(model);
        double[] oc = centroid(obs);
        double[][] H = new double[3][3];
        for (int i = 0; i < n; i++) {
            double[] p = sub(model[i], mc);
            double[] q = sub(obs[i], oc);
            for (int r = 0; r < 3; r++) {
                for (int c = 0; c < 3; c++) {
                    H[r][c] += p[r] * q[c];
                }
            }
        }
        double[] quat = hornQuaternion(H);
        if (quat == null) return null;
        double[] R = quatToMatrix(quat[0], quat[1], quat[2], quat[3]);
        double[] rotated = applyR(R, mc);
        double[] t = sub(oc, rotated);
        double[] Rt = new double[12];
        System.arraycopy(R, 0, Rt, 0, 9);
        System.arraycopy(t, 0, Rt, 9, 3);
        return Rt;
    }

    /** Horn's quaternion method: unit quaternion (x,y,z,w) maximizing alignment. */
    private static double[] hornQuaternion(double[][] H) {
        double sxx = H[0][0], sxy = H[0][1], sxz = H[0][2];
        double syx = H[1][0], syy = H[1][1], syz = H[1][2];
        double szx = H[2][0], szy = H[2][1], szz = H[2][2];
        double[][] N = new double[4][4];
        N[0][0] = sxx + syy + szz;
        N[0][1] = syz - szy;
        N[0][2] = szx - sxz;
        N[0][3] = sxy - syx;
        N[1][0] = N[0][1];
        N[1][1] = sxx - syy - szz;
        N[1][2] = sxy + syx;
        N[1][3] = szx + sxz;
        N[2][0] = N[0][2];
        N[2][1] = N[1][2];
        N[2][2] = -sxx + syy - szz;
        N[2][3] = syz + szy;
        N[3][0] = N[0][3];
        N[3][1] = N[1][3];
        N[3][2] = N[2][3];
        N[3][3] = -sxx - syy + szz;
        double[][] eig = jacobiEigen(N);
        if (eig == null) return null;
        int best = 0;
        for (int i = 1; i < 4; i++) {
            if (eig[1][i] > eig[1][best]) best = i;
        }
        // eig layout: eig[0] = eigenvalues, eig[2+r][best] = eigenvector components.
        double[] q = new double[4];
        for (int r = 0; r < 4; r++) {
            q[r] = eig[2 + r][best];
        }
        double norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (norm < 1e-12 || !Double.isFinite(norm)) return null;
        for (int i = 0; i < 4; i++) q[i] /= norm;
        // Horn eigenvector components are (w,x,y,z); return as (x,y,z,w).
        return new double[] {q[1], q[2], q[3], q[0]};
    }

    /** Cyclic Jacobi eigensolver for a symmetric 4x4. Returns [eigenvalues, pad, v0..v3]. */
    private static double[][] jacobiEigen(double[][] input) {
        int n = 4;
        double[][] a = new double[n][n];
        double[][] v = new double[n][n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(input[i], 0, a[i], 0, n);
            v[i][i] = 1;
        }
        for (int sweep = 0; sweep < 100; sweep++) {
            double off = 0;
            for (int p = 0; p < n; p++) {
                for (int q = p + 1; q < n; q++) {
                    off += a[p][q] * a[p][q];
                }
            }
            if (off < 1e-24) break;
            for (int p = 0; p < n; p++) {
                for (int q = p + 1; q < n; q++) {
                    double apq = a[p][q];
                    if (Math.abs(apq) < 1e-18) continue;
                    double theta = 0.5 * (a[q][q] - a[p][p]) / apq;
                    double t = (theta >= 0 ? 1.0 : -1.0)
                            / (Math.abs(theta) + Math.sqrt(theta * theta + 1));
                    double c = 1.0 / Math.sqrt(t * t + 1);
                    double s = t * c;
                    double tau = s / (1 + c);
                    double h = t * apq;
                    a[p][p] -= h;
                    a[q][q] += h;
                    a[p][q] = 0;
                    a[q][p] = 0;
                    for (int r = 0; r < n; r++) {
                        if (r == p || r == q) continue;
                        double arp = a[r][p], arq = a[r][q];
                        a[r][p] = a[p][r] = arp - s * (arq + tau * arp);
                        a[r][q] = a[q][r] = arq + s * (arp - tau * arq);
                    }
                    for (int r = 0; r < n; r++) {
                        double vrp = v[r][p], vrq = v[r][q];
                        v[r][p] = vrp - s * (vrq + tau * vrp);
                        v[r][q] = vrq + s * (vrp - tau * vrq);
                    }
                }
            }
        }
        double[][] out = new double[6][4];
        for (int i = 0; i < 4; i++) {
            out[0][i] = a[i][i];
            out[1][i] = a[i][i];
            for (int r = 0; r < 4; r++) {
                out[2 + r][i] = v[r][i];
            }
        }
        return out;
    }

    private static double[] quatToMatrix(double x, double y, double z, double w) {
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        if (n < 1e-12) return new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
        x /= n; y /= n; z /= n; w /= n;
        return new double[] {
                1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)};
    }

    private static double[] quatFromMatrix(double[] R) {
        double tr = R[0] + R[4] + R[8];
        double x, y, z, w;
        if (tr > 0) {
            double s = Math.sqrt(tr + 1) * 2;
            w = 0.25 * s;
            x = (R[7] - R[5]) / s;
            y = (R[2] - R[6]) / s;
            z = (R[3] - R[1]) / s;
        } else if (R[0] > R[4] && R[0] > R[8]) {
            double s = Math.sqrt(1 + R[0] - R[4] - R[8]) * 2;
            w = (R[7] - R[5]) / s;
            x = 0.25 * s;
            y = (R[1] + R[3]) / s;
            z = (R[2] + R[6]) / s;
        } else if (R[4] > R[8]) {
            double s = Math.sqrt(1 + R[4] - R[0] - R[8]) * 2;
            w = (R[2] - R[6]) / s;
            x = (R[1] + R[3]) / s;
            y = 0.25 * s;
            z = (R[5] + R[7]) / s;
        } else {
            double s = Math.sqrt(1 + R[8] - R[0] - R[4]) * 2;
            w = (R[3] - R[1]) / s;
            x = (R[2] + R[6]) / s;
            y = (R[5] + R[7]) / s;
            z = 0.25 * s;
        }
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        if (n < 1e-12) return new double[] {0, 0, 0, 1};
        return new double[] {x / n, y / n, z / n, w / n};
    }

    private static double[] quatMultiply(double ax, double ay, double az, double aw,
            double bx, double by, double bz, double bw) {
        return new double[] {
                aw * bx + ax * bw + ay * bz - az * by,
                aw * by - ax * bz + ay * bw + az * bx,
                aw * bz + ax * by - ay * bx + az * bw,
                aw * bw - ax * bx - ay * by - az * bz};
    }

    private static double[] rotateVector(double x, double y, double z, double w,
            double vx, double vy, double vz) {
        double[] R = quatToMatrix(x, y, z, w);
        return applyR(R, new double[] {vx, vy, vz});
    }

    private static double[] centroid(double[][] pts) {
        double[] c = new double[3];
        for (double[] p : pts) {
            c[0] += p[0]; c[1] += p[1]; c[2] += p[2];
        }
        for (int i = 0; i < 3; i++) c[i] /= pts.length;
        return c;
    }

    private static double[] sub(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double dist(double[] a, double[] b) {
        double dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double dist(double x0, double y0, double z0, double[] b) {
        double dx = x0 - b[0], dy = y0 - b[1], dz = z0 - b[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
