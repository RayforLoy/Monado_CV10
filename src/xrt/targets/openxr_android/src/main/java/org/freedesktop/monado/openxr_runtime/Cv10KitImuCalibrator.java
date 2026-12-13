// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * OEM per-device IMU calibration for the Java gyro/accel path, matching the
 * stock wrapper (scale/misalignment matrix, transformed bias, gyroToAccel
 * folded into the accel matrix). Invalid calibration degrades to identity.
 * Adapted from the niceqwer55555/cv10 fork's Cv10KitImuCalibrator.
 */
final class Cv10KitImuCalibrator {
    private final double[] gyroM, gyroB, accelM, accelB;
    private final boolean valid;

    Cv10KitImuCalibrator() {
        gyroM = identity();
        gyroB = new double[3];
        accelM = identity();
        accelB = new double[3];
        valid = true;
    }

    Cv10KitImuCalibrator(double[] gyroScale, double[] gyroMis, double[] gyroBias,
                         double[] accelScale, double[] accelMis, double[] accelBias,
                         double[] gyroToAccel) {
        boolean ok = gyroScale != null && gyroMis != null && gyroBias != null
                && accelScale != null && accelMis != null && accelBias != null
                && gyroScale.length == 3 && gyroMis.length == 3 && gyroBias.length == 3
                && accelScale.length == 3 && accelMis.length == 3 && accelBias.length == 3;
        gyroM = ok ? scaleMatrix(gyroScale, gyroMis) : identity();
        double[] accelScaleM = ok ? scaleMatrix(accelScale, accelMis) : identity();
        gyroB = ok ? transformedBias(gyroM, gyroBias) : new double[3];
        accelB = ok ? transformedBias(accelScaleM, accelBias) : new double[3];
        double[] rot = inverseRotation(gyroToAccel);
        accelM = rot != null ? multiply(rot, accelScaleM) : accelScaleM;
        valid = ok && finite(gyroM) && finite(accelM) && finite(gyroB) && finite(accelB)
                && gyroM[0] != 0 && gyroM[4] != 0 && gyroM[8] != 0
                && accelM[0] != 0 && accelM[4] != 0 && accelM[8] != 0;
    }

    boolean valid() { return valid; }

    float[] gyro(float gx, float gy, float gz) {
        return apply(gyroM, gyroB, gx, gy, gz);
    }

    float[] accel(float ax, float ay, float az) {
        return apply(accelM, accelB, ax, ay, az);
    }

    private static float[] apply(double[] m, double[] b, float x, float y, float z) {
        if (!valid(x) || !valid(y) || !valid(z)) return new float[] {x, y, z};
        double cx = m[0] * x + m[1] * y + m[2] * z + b[0];
        double cy = m[3] * x + m[4] * y + m[5] * z + b[1];
        double cz = m[6] * x + m[7] * y + m[8] * z + b[2];
        if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz))
            return new float[] {x, y, z};
        return new float[] {(float) cx, (float) cy, (float) cz};
    }

    private static double[] scaleMatrix(double[] scale, double[] misalign) {
        return new double[] {
                scale[0], scale[0] * misalign[0], scale[0] * misalign[1],
                0, scale[1], scale[1] * misalign[2],
                0, 0, scale[2]
        };
    }

    private static double[] transformedBias(double[] m, double[] bias) {
        double z = -bias[2] / m[8];
        double y = (-bias[1] - m[5] * z) / m[4];
        double x = (-bias[0] - m[1] * y - m[2] * z) / m[0];
        return new double[] {x, y, z};
    }

    private static double[] inverseRotation(double[] q) {
        if (q == null || q.length != 4) return null;
        double norm = q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3];
        if (!Double.isFinite(norm) || norm == 0) return null;
        return rotation(new double[] {-q[0]/norm, -q[1]/norm, -q[2]/norm, q[3]/norm});
    }

    private static double[] rotation(double[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        return new double[] {
                w*w + x*x - y*y - z*z, 2*(x*y - w*z), 2*(x*z + w*y),
                2*(x*y + w*z), w*w - x*x + y*y - z*z, 2*(y*z - w*x),
                2*(x*z - w*y), 2*(y*z + w*x), w*w - x*x - y*y + z*z
        };
    }

    private static double[] multiply(double[] left, double[] right) {
        double[] p = new double[9];
        for (int r = 0; r < 3; r++)
            for (int c = 0; c < 3; c++)
                for (int k = 0; k < 3; k++) p[r*3 + c] += left[r*3 + k] * right[k*3 + c];
        return p;
    }

    private static double[] identity() {
        return new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
    }

    private static boolean finite(double[] a) {
        for (double v : a) if (!Double.isFinite(v)) return false;
        return true;
    }

    private static boolean valid(float v) { return Float.isFinite(v); }
}
