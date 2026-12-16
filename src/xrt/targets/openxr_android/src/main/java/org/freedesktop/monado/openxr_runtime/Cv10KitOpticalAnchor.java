// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Turns low-rate optical hand fixes into a world-space grip target without leaking the head's
 * rotation or SLAM position drift into the controller.
 *
 * <p>The camera exposes the hand in the CAMERA/head frame: camP(t) = R(Q(t))^-1 * (P_hand -
 * P_head(t)). The previous code rotated camP by the CURRENT head pose (System.nanoTime's latest)
 * and added the CURRENT SLAM head position in pnpToHmd(). Two leaks resulted once visual SLAM
 * turned on and started converging/drifting:
 *
 * <ul>
 *   <li>the fix was solved from an image exposed tens of ms earlier, so "now" rotation differs
 *       from the exposure rotation -> spurious per-frame hand motion while the head turns;</li>
 *   <li>adding P_head(t) but latching the first "zero" world position made any SLAM position
 *       drift propagate straight into the published controller.</li>
 * </ul>
 *
 * <p>The fix rotates camP by the head pose at EXPOSURE into a (relative) world frame:
 * R(Q(t)) * camP(t) = P_hand - P_head(t). With a world-still hand this is constant regardless of
 * head yaw. We never add the SLAM head position, so its drift cannot enter. The first fix latches
 * zero; later fixes publish {@code grip + (rotated(t) - zero)}. Real hand motion relative to the
 * head still shows up; head rotation and SLAM translation drift do not.
 *
 * <p>Pure Java, no Android/native deps so the JVM self-test exercises the exact runtime code.
 */
final class Cv10KitOpticalAnchor {
    // Depth mapping from the historical pnpToHmd(): raw disparity depth (~0.10 m) is too short
    // for a held controller, so map it around a plausible grip depth and clamp.
    private static final double RAW_CENTRE = 0.10, GRIP_CENTRE = 0.32, DEPTH_GAIN = 2.0;
    private static final double MIN_GRIP_Z = 0.22, MAX_GRIP_Z = 0.55;

    private final float[] grip = new float[3];
    private final float[] zeroWorld = new float[3];  // first fix, rotated by its exposure pose
    private final float[] target = new float[3];
    private final float[] lastWorld = new float[3];
    private boolean latched;
    private boolean hasLast;

    void setGrip(float[] g) {
        System.arraycopy(g, 0, grip, 0, 3);
        if (latched) { target[0] = grip[0]; target[1] = grip[1]; target[2] = grip[2]; }
    }

    void reset() { latched = false; hasLast = false; }

    /** Head-frame point from a P3P translation (depth remap + camera->head axis convention). */
    static float[] cameraPointFromPnp(double[] t) {
        double tx = t[0], ty = t[1], tz = t[2];
        double absZ = Math.abs(tz);
        double mapped = GRIP_CENTRE + (absZ - RAW_CENTRE) * DEPTH_GAIN;
        mapped = Math.max(MIN_GRIP_Z, Math.min(MAX_GRIP_Z, mapped));
        tz = tz < 0 ? -mapped : mapped;
        // Camera +Z forward / +Y down; head -Z forward / +Y up.
        return new float[]{(float) tx, (float) -ty, (float) -tz};
    }

    /**
     * Publish a new optical fix.
     *
     * @param camPoint head/camera-frame point from {@link #cameraPointFromPnp(double[])}
     * @param qHeadAtExposure head orientation {x,y,z,w} at the CAMERA EXPOSURE time (not "now")
     * @return the world-space target on the latched grip
     */
    float[] observe(float[] camPoint, float[] qHeadAtExposure) {
        float[] worldRel = rotate(qHeadAtExposure, camPoint);
        if (!latched) {
            System.arraycopy(worldRel, 0, zeroWorld, 0, 3);
            System.arraycopy(worldRel, 0, lastWorld, 0, 3);
            latched = true;
            hasLast = true;
            System.arraycopy(grip, 0, target, 0, 3);
            return target;
        }
        // Reject a single-frame optical teleport (bad triangulate / reflection).
        if (hasLast) {
            double jump = 0;
            for (int i = 0; i < 3; i++) { double d = worldRel[i] - lastWorld[i]; jump += d * d; }
            if (Math.sqrt(jump) > 0.40) return target;
        }
        System.arraycopy(worldRel, 0, lastWorld, 0, 3);
        hasLast = true;
        target[0] = grip[0] + (worldRel[0] - zeroWorld[0]);
        target[1] = grip[1] + (worldRel[1] - zeroWorld[1]);
        target[2] = grip[2] + (worldRel[2] - zeroWorld[2]);
        return target;
    }

    float[] target() { return target; }
    boolean isLatched() { return latched; }

    static float[] rotate(float[] q, float[] v) {
        float qx=q[0],qy=q[1],qz=q[2],qw=q[3];
        float vx=v[0],vy=v[1],vz=v[2];
        float tx=2f*(qy*vz-qz*vy), ty=2f*(qz*vx-qx*vz), tz=2f*(qx*vy-qy*vx);
        return new float[]{vx+qw*tx+(qy*tz-qz*ty), vy+qw*ty+(qz*tx-qx*tz), vz+qw*tz+(qx*ty-qy*tx)};
    }
}
