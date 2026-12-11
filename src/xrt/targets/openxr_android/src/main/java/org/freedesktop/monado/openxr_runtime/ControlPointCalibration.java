// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.Arrays;
import java.util.StringJoiner;

/** An immutable displacement field in left-eye checkerboard coordinates. */
final class ControlPointCalibration {
    static final int MAX_OFFSET = 80; // Tenths of a percent of the checkerboard dimension.
    static final int MAX_FILE_BYTES = 1024;
    static final float CHART_ASPECT = 1.5f;
    static final ControlPointCalibration FACTORY = blank(5);
    private static final String FILE_HEADER = "CV10-CALIBRATION/1";
    private static final double OFFSET_SCALE = 0.001;

    record Preview(ControlPointCalibration field, int point) {}

    final int side;
    private final int[] offsets;
    private final boolean empty;

    private ControlPointCalibration(int side, int[] offsets) {
        this.side = side;
        this.offsets = offsets;
        boolean any = false;
        for (int offset : offsets) any |= offset != 0;
        empty = !any;
    }

    private static boolean validSide(int side) { return side == 3 || side == 5; }

    private static ControlPointCalibration blank(int side) {
        return new ControlPointCalibration(side, new int[side * side * 2]);
    }

    int center() { return side * side / 2; }
    boolean isEmpty() { return empty; }
    int offset(int point, int axis) { return offsets[point * 2 + axis]; }
    int[] nativeOffsets() { return empty ? null : offsets.clone(); }
    int mirrorPoint(int point) { return point + side - 1 - 2 * (point % side); }

    // The gradient bound stays below one in both grid sizes, so the inverse converges.
    private static int neighborStep(int side) { return 260 / (side - 1); }

    ControlPointCalibration mirrored() {
        if (empty) return this;
        int[] reflected = new int[offsets.length];
        for (int point = 0; point < side * side; point++) {
            int target = mirrorPoint(point) * 2;
            reflected[target] = -offset(point, 0);
            reflected[target + 1] = offset(point, 1);
        }
        return new ControlPointCalibration(side, reflected);
    }

    ControlPointCalibration withPoint(int point, int horizontal, int vertical) {
        int x = point % side, y = point / side;
        int[] neighbors = {x > 0 ? point - 1 : -1, x + 1 < side ? point + 1 : -1,
                y > 0 ? point - side : -1, y + 1 < side ? point + side : -1};
        int u = boundedOffset(0, horizontal, neighbors);
        int v = boundedOffset(1, vertical, neighbors);
        if (u == offset(point, 0) && v == offset(point, 1)) return this;
        int[] next = offsets.clone();
        next[point * 2] = u;
        next[point * 2 + 1] = v;
        return new ControlPointCalibration(side, next);
    }

    private int boundedOffset(int axis, int requested, int[] neighbors) {
        int low = -MAX_OFFSET, high = MAX_OFFSET, step = neighborStep(side);
        for (int neighbor : neighbors) {
            if (neighbor < 0) continue;
            int value = offset(neighbor, axis);
            low = Math.max(low, value - step);
            high = Math.min(high, value + step);
        }
        return Math.max(low, Math.min(high, requested));
    }

    ControlPointCalibration resize(int newSide) {
        if (!validSide(newSide)) throw new IllegalArgumentException("Grid size");
        if (side == newSide) return this;
        int[] sampled = new int[newSide * newSide * 2];
        double[] value = new double[2];
        int steps = newSide - 1;
        for (int y = 0; y < newSide; y++) {
            for (int x = 0; x < newSide; x++) {
                displacement(x / (double) steps, y / (double) steps, value);
                int index = (y * newSide + x) * 2;
                sampled[index] = (int) Math.round(value[0] / OFFSET_SCALE);
                sampled[index + 1] = (int) Math.round(value[1] / OFFSET_SCALE);
            }
        }
        return new ControlPointCalibration(newSide, sampled);
    }

    String encode() {
        StringJoiner values = new StringJoiner(",");
        for (int offset : offsets) values.add(Integer.toString(offset));
        return FILE_HEADER + "\n" + side + "\n" + values + "\n";
    }

    static ControlPointCalibration decode(String saved) {
        if (saved.length() > MAX_FILE_BYTES) throw invalidProfile();
        String[] lines = saved.trim().split("\\R");
        if (lines.length != 3 || !FILE_HEADER.equals(lines[0])) throw invalidProfile();
        return parseField(Integer.parseInt(lines[1]), lines[2]);
    }

    static ControlPointCalibration decodeLegacy(String saved) {
        return saved.isEmpty() ? FACTORY : parseField(5, saved);
    }

    private static ControlPointCalibration parseField(int side, String values) {
        if (!validSide(side)) throw invalidProfile();
        String[] tokens = values.split(",", -1);
        if (tokens.length != side * side * 2) throw invalidProfile();
        int[] offsets = new int[tokens.length];
        int step = neighborStep(side);
        for (int i = 0; i < offsets.length; i++) {
            int value = Integer.parseInt(tokens[i]);
            if (value < -MAX_OFFSET || value > MAX_OFFSET
                    || (i / 2) % side > 0 && Math.abs(value - offsets[i - 2]) > step
                    || i / 2 >= side && Math.abs(value - offsets[i - 2 * side]) > step) throw invalidProfile();
            offsets[i] = value;
        }
        return new ControlPointCalibration(side, offsets);
    }

    private static IllegalArgumentException invalidProfile() {
        return new IllegalArgumentException("Invalid CV10 calibration");
    }

    /** Converts a nominal display ray to the source coordinates of the adjusted grid. */
    void inverse(double u, double v, double[] result) {
        double x = u, y = v;
        for (int step = 0; step < 56; step++) {
            displacement(x, y, result);
            double nextX = u - result[0], nextY = v - result[1];
            boolean converged = Math.max(Math.abs(nextX - x), Math.abs(nextY - y)) < 1e-7;
            x = nextX;
            y = nextY;
            if (converged) break;
        }
        result[0] = x;
        result[1] = y;
    }

    void displacement(double u, double v, double[] result) {
        double x = unit(u) * (side - 1), y = unit(v) * (side - 1);
        int column = Math.min((int) x, side - 2), row = Math.min((int) y, side - 2);
        double tx = smooth(x - column), ty = smooth(y - row);
        int top = (row * side + column) * 2, bottom = top + side * 2;
        for (int axis = 0; axis < 2; axis++) {
            double a = mix(offsets[top + axis], offsets[top + axis + 2], tx);
            double b = mix(offsets[bottom + axis], offsets[bottom + axis + 2], tx);
            result[axis] = mix(a, b, ty) * OFFSET_SCALE;
        }
    }

    private static double unit(double x) { return Math.min(1, Math.max(0, x)); }
    private static double smooth(double x) { return x * x * (3 - 2 * x); }
    private static double mix(double a, double b, double t) { return a + (b - a) * t; }

    @Override public boolean equals(Object other) {
        return this == other || other instanceof ControlPointCalibration calibration
                && side == calibration.side && Arrays.equals(offsets, calibration.offsets);
    }

    @Override public int hashCode() { return Arrays.hashCode(offsets); }
}
