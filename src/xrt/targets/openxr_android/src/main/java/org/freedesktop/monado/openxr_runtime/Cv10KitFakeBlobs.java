// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Synthetic LED-blob generator for validating the software PnP chain without hardware.
 *
 * <p>Given a known ("ground truth") hand pose and a 3D LED rig, it projects the LEDs into the
 * camera to produce exactly the kind of 2D pixels that {@link Cv10KitBlobDetector} would emit.
 * Optional pixel noise, random drop-out and shuffling emulate a real noisy, partially occluded
 * detection. Feeding these through {@link Cv10KitPnp} and comparing to the ground truth gives a
 * closed-loop, hardware-free check that the solver and its association logic are correct.
 *
 * <p>This class has no Android dependency and is also used at runtime when the system property
 * {@code cv10.pnp_fake=1} is set, so the whole reporting chain can be exercised on a device
 * that has no kit attached.
 */
final class Cv10KitFakeBlobs {
    private Cv10KitFakeBlobs() {}

    /**
     * A plausible hand-rig LED layout: two concentric rings on the grip face plus a pointer LED.
     * Coordinates are metres in a right-handed rig frame with +Z out of the grip face.
     */
    static double[][] syntheticLedRig() {
        List<double[]> leds = new ArrayList<>();
        double[][] rings = {
                {0.018, 0.028, 6},  // inner ring
                {0.034, 0.048, 10}  // outer ring
        };
        for (double[] ring : rings) {
            double rx = ring[0], ry = ring[1];
            int count = (int) ring[2];
            for (int i = 0; i < count; i++) {
                double a = 2 * Math.PI * i / count;
                leds.add(new double[] {rx * Math.cos(a), ry * Math.sin(a), 0.004});
            }
        }
        leds.add(new double[] {0, 0, 0.012}); // trigger/pointer LED
        return leds.toArray(new double[0][]);
    }

    /**
     * Project the LED rig through a ground-truth pose into pixels.
     *
     * @return interleaved {u0,v0,u1,v1,...} in the same order as {@code leds}
     */
    static double[] project(double[][] leds, Cv10KitPnp.Pose truth, Cv10KitPnp.Intrinsics k) {
        double[] out = new double[2 * leds.length];
        for (int i = 0; i < leds.length; i++) {
            double[] uv = Cv10KitPnp.project(truth, leds[i][0], leds[i][1], leds[i][2], k);
            out[2 * i] = uv == null ? -1 : uv[0];
            out[2 * i + 1] = uv == null ? -1 : uv[1];
        }
        return out;
    }

    /** Result of {@link #corruptWithIndices}: noisy pixels plus their ground-truth LED indices. */
    static final class Corrupted {
        final double[] pixels; // u0,v0,u1,v1,... (shuffled)
        final int[] ledIndex;  // ledIndex[i] = which LED produced pixels[i]
        Corrupted(double[] pixels, int[] ledIndex) { this.pixels = pixels; this.ledIndex = ledIndex; }
    }

    /**
     * Emulate a noisy detector: add Gaussian pixel noise, drop a fraction of the blobs, drop
     * points that fell behind the camera, and shuffle the survivors. The returned LED indices
     * model the information the OEM SDK has via fixed LED indices/normals — the realistic case
     * where correspondence is known and only the pixels are noisy.
     */
    static Corrupted corruptWithIndices(double[] pixels, Random rng, double noiseSigma,
                                        double dropFraction) {
        List<double[]> xy = new ArrayList<>();
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < pixels.length / 2; i++) {
            double u = pixels[2 * i], v = pixels[2 * i + 1];
            if (u < 0 || v < 0 || rng.nextDouble() < dropFraction) continue;
            xy.add(new double[] {u + rng.nextGaussian() * noiseSigma,
                                 v + rng.nextGaussian() * noiseSigma});
            idx.add(i);
        }
        for (int i = xy.size() - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            double[] tmp = xy.get(i); xy.set(i, xy.get(j)); xy.set(j, tmp);
            int ti = idx.get(i); idx.set(i, idx.get(j)); idx.set(j, ti);
        }
        double[] out = new double[2 * xy.size()];
        int[] indices = new int[xy.size()];
        for (int i = 0; i < xy.size(); i++) {
            out[2 * i] = xy.get(i)[0];
            out[2 * i + 1] = xy.get(i)[1];
            indices[i] = idx.get(i);
        }
        return new Corrupted(out, indices);
    }

    /**
     * Emulate a noisy detector without correspondence information (worst case): noise, drop-out,
     * behind-camera removal and a shuffle. Needed only for the automatic-association fallback.
     */
    static double[] corrupt(double[] pixels, Random rng, double noiseSigma, double dropFraction) {
        return corruptWithIndices(pixels, rng, noiseSigma, dropFraction).pixels;
    }

    /** Build a ground-truth pose from a rotation vector and translation. */
    static Cv10KitPnp.Pose truth(double wx, double wy, double wz, double tx, double ty, double tz) {
        return new Cv10KitPnp.Pose(
                Cv10KitPnp.quatFromRotationVector(wx, wy, wz),
                new double[] {tx, ty, tz}, 0, 0, 0);
    }

    /** A deliberately wrong seed, to prove the solver actually converges from a prior. */
    static Cv10KitPnp.Pose wrongSeed(double[] truthT) {
        double[] q = Cv10KitPnp.quatFromRotationVector(0.25, -0.2, 0.15);
        return new Cv10KitPnp.Pose(q,
                new double[] {truthT[0] + 0.09, truthT[1] - 0.07, truthT[2] + 0.12}, 0, 0, 0);
    }

    /** Angle in degrees between two quaternions (0 = identical). */
    static double angleDeg(double[] a, double[] b) {
        double[] inv = { -b[0], -b[1], -b[2], b[3] };
        double[] rel = Cv10KitPnp.quatMul(a, inv);
        double w = Math.min(1.0, Math.abs(rel[3]));
        return 2 * Math.toDegrees(Math.acos(w));
    }

    /** Euclidean distance between two translation vectors. */
    static double translationError(double[] a, double[] b) {
        return Math.sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1])
                + (a[2] - b[2]) * (a[2] - b[2]));
    }
}
