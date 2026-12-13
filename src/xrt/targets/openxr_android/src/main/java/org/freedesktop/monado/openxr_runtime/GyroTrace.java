// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from the Parallax project (GyroTrace.java), GPL-3.0-or-later.
package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Consumer;

/** Samples the predictor at 90 Hz and compares it with the next visual observation. */
final class GyroTrace {
    private static final long PERIOD_NS = 1_000_000_000L / 90;
    private static final long RESET_NS = 20_000_000L;
    private final GyroPose pose;
    private final Consumer<GyroPose.Sample> runtime;
    private final StringBuilder csv = new StringBuilder("device_ns,visual_ns,visual_age_ms,x_m,y_m,z_m,qx,qy,qz,qw,"
            + "locator_x_m,locator_y_m,locator_z_m,locator_qx,locator_qy,locator_qz,locator_qw\n");
    private final StringBuilder comparisons = new StringBuilder("camera_ns,gyro_error_deg,held_error_deg,inliers\n");
    private final ArrayList<Double> gyroErrors = new ArrayList<>();
    private final ArrayList<Double> holdErrors = new ArrayList<>();
    private int samples;
    private long nextTime;

    record Result(int samples, int compared, double gyroP95, double holdP95, String csv, String comparisons) {}

    GyroTrace(byte[] parameters) throws IOException { this(parameters, null); }

    GyroTrace(byte[] parameters, Consumer<GyroPose.Sample> runtime) throws IOException {
        pose = new GyroPose(parameters, runtime != null);
        this.runtime = runtime;
    }

    synchronized void imu(long time, float gx, float gy, float gz) {
        pose.add(time, gx, gy, gz);
        if (nextTime == 0 || time - nextTime > RESET_NS || nextTime - time > RESET_NS) nextTime = time;
        if (time < nextTime) return;
        var sample = pose.sample(nextTime);
        nextTime += PERIOD_NS;
        if (runtime != null) {
            // Do not publish null samples: ParallaxRuntimePose.publish(null)
            // clears the held pose, so every visual-anchor gap toggled the
            // head pose off (visible as flicker). Hold the last pose instead.
            if (sample != null) runtime.accept(sample);
            return;
        }
        if (sample == null) return;
        var q = sample.rotation();
        var locator = sample.locator();
        var imuRotation = locator.rotation();
        csv.append(sample.time()).append(',').append(sample.visualTime()).append(',')
                .append((sample.time() - sample.visualTime()) / 1e6).append(',')
                .append(sample.x()).append(',').append(sample.y()).append(',').append(sample.z()).append(',')
                .append(q.x()).append(',').append(q.y()).append(',').append(q.z()).append(',').append(q.w()).append(',')
                .append(locator.x()).append(',').append(locator.y()).append(',').append(locator.z()).append(',')
                .append(imuRotation.x()).append(',').append(imuRotation.y()).append(',')
                .append(imuRotation.z()).append(',').append(imuRotation.w()).append('\n');
        samples++;
    }

    synchronized void visual(long timestamp, StereoOdometry.Pose observation) {
        var check = pose.correct(timestamp, observation.position(), observation.rotation(), observation.background());
        if (check == null || runtime != null) return;
        gyroErrors.add(check.gyroErrorDegrees());
        holdErrors.add(check.holdErrorDegrees());
        comparisons.append(timestamp).append(',').append(check.gyroErrorDegrees()).append(',')
                .append(check.holdErrorDegrees()).append(',').append(observation.inliers()).append('\n');
    }

    synchronized Result result() {
        return new Result(samples, gyroErrors.size(), percentile95(gyroErrors), percentile95(holdErrors),
                csv.toString(), comparisons.toString());
    }

    private static double percentile95(ArrayList<Double> errors) {
        if (errors.isEmpty()) return Double.NaN;
        var sorted = new ArrayList<>(errors);
        Collections.sort(sorted);
        return sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
    }
}
