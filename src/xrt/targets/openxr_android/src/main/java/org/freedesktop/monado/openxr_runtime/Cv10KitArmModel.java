// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Java port of the orientation-only arm geometry from cv10_pose_models.c
 * (Huawei's CF20 wrist placement). Given a head pose and a controller
 * orientation it derives a physically plausible wrist position WITHOUT any
 * optical tracking or accelerometer double integration: the hand position
 * follows from arm geometry as the user points / raises / lowers the hand.
 *
 * This is deliberately the same math as the native model used for the
 * non-kit (BLE) controllers, so the kit controllers behave consistently.
 */
package org.freedesktop.monado.openxr_runtime;

final class Cv10KitArmModel {
    private static final float PI = 3.14159265358979323846f;

    /** Torso heading, tracked slowly so quick head turns don't yank the arms. */
    private float torsoX, torsoY, torsoZ, torsoW = 1f;
    private long sampleNs;

    void reset() {
        torsoX = torsoY = torsoZ = 0f;
        torsoW = 1f;
        sampleNs = 0;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.min(hi, Math.max(lo, v));
    }

    private static float angularDistance(float[] a, float[] b) {
        float dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
        return 2f * (float) Math.acos(clamp(Math.abs(dot), 0f, 1f));
    }

    /** Rotates vector v by quaternion q (x,y,z,w). */
    private static float[] rotate(float[] q, float vx, float vy, float vz) {
        float qx = q[0], qy = q[1], qz = q[2], qw = q[3];
        float tx = 2f * (qy * vz - qz * vy);
        float ty = 2f * (qz * vx - qx * vz);
        float tz = 2f * (qx * vy - qy * vx);
        return new float[] {
                vx + qw * tx + (qy * tz - qz * ty),
                vy + qw * ty + (qz * tx - qx * tz),
                vz + qw * tz + (qx * ty - qy * tx)
        };
    }

    private static float[] qmul(float[] a, float[] b) {
        double[] r = Cv10KitPnp.quatMul(
                new double[] {a[0], a[1], a[2], a[3]},
                new double[] {b[0], b[1], b[2], b[3]});
        return new float[] {(float) r[0], (float) r[1], (float) r[2], (float) r[3]};
    }

    private static float[] qconj(float[] q) {
        return new float[] {-q[0], -q[1], -q[2], q[3]};
    }

    private static float[] normalize(float[] q) {
        float n = (float) Math.sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]);
        if (n < 1e-8f) return new float[] {0, 0, 0, 1};
        return new float[] {q[0]/n, q[1]/n, q[2]/n, q[3]/n};
    }

    /** Shortest-rotation quaternion taking unit vector a to unit vector b. */
    private static float[] fromTo(float[] a, float[] b) {
        float dot = a[0]*b[0] + a[1]*b[1] + a[2]*b[2];
        float cx = a[1]*b[2] - a[2]*b[1];
        float cy = a[2]*b[0] - a[0]*b[2];
        float cz = a[0]*b[1] - a[1]*b[0];
        float[] q = new float[] {cx, cy, cz, 1f + dot};
        return normalize(q);
    }

    private void updateTorso(long ns, float[] headQuat, float[] handQuat) {
        if (ns <= sampleNs) return;
        // Facing from head yaw (horizontal forward = rotate(head.q, (0,0,-1))).
        float[] fwd = rotate(headQuat, 0f, 0f, -1f);
        float[] facing = new float[] {0, 0, 0, 1};
        if (fwd[0]*fwd[0] + fwd[2]*fwd[2] > 1e-6f) {
            float yaw = (float) Math.atan2(-fwd[0], -fwd[2]);
            facing = new float[] {0f, (float) Math.sin(yaw * 0.5), 0f, (float) Math.cos(yaw * 0.5)};
        }
        float[] prevTorso = new float[] {torsoX, torsoY, torsoZ, torsoW};
        if (sampleNs == 0) {
            torsoX = facing[0]; torsoY = facing[1]; torsoZ = facing[2]; torsoW = facing[3];
        } else {
            float dt = (ns - sampleNs) * 1e-9f;
            float speed = angularDistance(handQuat, new float[] {0, 0, 0, 1}) / Math.max(dt, 1e-4f);
            float weight = clamp((speed - 0.2f) / 45f, 0f, 0.1f);
            float[] slerped = slerp(prevTorso, facing, weight);
            torsoX = slerped[0]; torsoY = slerped[1]; torsoZ = slerped[2]; torsoW = slerped[3];
        }
        sampleNs = ns;
    }

    private static float[] slerp(float[] a, float[] b, float t) {
        float dot = a[0]*b[0] + a[1]*b[1] + a[2]*b[2] + a[3]*b[3];
        float[] bb = b;
        if (dot < 0f) { bb = new float[] {-b[0], -b[1], -b[2], -b[3]}; dot = -dot; }
        if (dot > 0.9995f) {
            return normalize(new float[] {
                    a[0] + t*(bb[0]-a[0]), a[1] + t*(bb[1]-a[1]),
                    a[2] + t*(bb[2]-a[2]), a[3] + t*(bb[3]-a[3])});
        }
        float theta = (float) Math.acos(clamp(dot, -1f, 1f));
        float sinTheta = (float) Math.sin(theta);
        float wa = (float) Math.sin((1f - t) * theta) / sinTheta;
        float wb = (float) Math.sin(t * theta) / sinTheta;
        return normalize(new float[] {
                a[0]*wa + bb[0]*wb, a[1]*wa + bb[1]*wb,
                a[2]*wa + bb[2]*wb, a[3]*wa + bb[3]*wb});
    }

    /**
     * Derive wrist position from head + hand orientation.
     * @return world position {x,y,z}; caller supplies the head position.
     */
    float[] apply(long ns, float[] headPos, float[] headQuat, boolean right, float[] handQuat) {
        handQuat = normalize(handQuat);
        updateTorso(ns, headQuat, handQuat);
        float[] torso = new float[] {torsoX, torsoY, torsoZ, torsoW};

        // relative = torso^-1 * hand ; pointing = rotate(relative, forward)
        float[] relative = qmul(qconj(torso), handQuat);
        float[] pv = rotate(relative, 0f, 0f, -1f);
        float pn = (float) Math.sqrt(pv[0]*pv[0] + pv[1]*pv[1] + pv[2]*pv[2]);
        float[] pointing = pn < 1e-8f ? new float[] {0f, 0f, -1f}
                : new float[] {pv[0]/pn, pv[1]/pn, pv[2]/pn};

        float extension = clamp((float) Math.asin(clamp(pointing[1], -1f, 1f)) / (PI / 3f), 0f, 1f);
        float[] swing = fromTo(new float[] {0, 0, -1}, pointing);
        float turn = angularDistance(swing, new float[] {0, 0, 0, 1}) / PI;
        float blend = (1f - (float) Math.pow(turn, 6f)) * (0.4f + 0.24f * extension);
        if (swing[3] < 0f) blend = -blend;

        float[] damped = normalize(new float[] {
                swing[0] * blend,
                swing[1] * blend,
                swing[2] * blend,
                swing[3] * blend + 1f - Math.abs(blend)});
        float[] elbow = qmul(qconj(damped), relative);
        float[] elbowWorld = qmul(torso, elbow);

        float side = right ? 1f : -1f;
        float[] elbowOffset = new float[] {
                side * (0.22f - 0.13f * extension),
                -0.75f + 0.20f * extension,
                0.26f - 0.10f * extension
        };
        float[] wristOffset = new float[] {0f, 0f, -0.65f};
        float[] re = rotate(torso, elbowOffset[0], elbowOffset[1], elbowOffset[2]);
        float[] rw = rotate(elbowWorld, wristOffset[0], wristOffset[1], wristOffset[2]);
        return new float[] {
                headPos[0] + re[0] + rw[0],
                headPos[1] + re[1] + rw[1],
                headPos[2] + re[2] + rw[2]
        };
    }
}
