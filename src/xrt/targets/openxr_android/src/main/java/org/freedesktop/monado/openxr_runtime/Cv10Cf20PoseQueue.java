// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** Preserves every orientation when the BLE connection delivers several reports together. */
final class Cv10Cf20PoseQueue {
    private static final int CAPACITY = 16;
    // The 20-byte report carries no known device timestamp. The CF20 reports about every 10 ms.
    static final long PERIOD_NS = 10_000_000L;
    static final long MAX_DELAY_NS = 2 * PERIOD_NS;
    static final long MAX_GAP_NS = 50_000_000L;
    // Phone buttons and settings can change without a BLE notification. Bound their refresh and teardown.
    private static final long MAX_WAIT_NS = 20_000_000L;

    private final ArrayDeque<Pose> pending = new ArrayDeque<>(CAPACITY);
    private Cv10ControllerLink.Sample latest;
    private long previousPoseNs;
    private boolean changed;

    private record Pose(long time, Cv10ControllerReport report) {}

    static long estimateTime(long previousPoseNs, long previousArrivalNs, long arrivalNs) {
        if (previousPoseNs == 0 || arrivalNs - previousArrivalNs > MAX_GAP_NS) return arrivalNs;
        // Never extrapolate into the future or let delayed delivery shift the clock indefinitely.
        return Math.min(arrivalNs, Math.max(arrivalNs - MAX_DELAY_NS, previousPoseNs + PERIOD_NS));
    }

    synchronized void add(Cv10ControllerLink.Sample sample) {
        if (!sample.report.orientationValid || (latest != null && sample.arrivalNs - latest.arrivalNs > MAX_GAP_NS)) {
            pending.clear();
            previousPoseNs = 0;
        }
        if (sample.report.orientationValid) {
            previousPoseNs = estimateTime(previousPoseNs, latest == null ? 0 : latest.arrivalNs, sample.arrivalNs);
            if (pending.size() == CAPACITY) pending.removeFirst();
            pending.addLast(new Pose(previousPoseNs, sample.report));
        }
        latest = sample;
        changed = true;
        notifyAll();
    }

    /** Index zero carries the count, index one carries the newest pose's reconstructed time. */
    synchronized Cv10ControllerLink.Sample awaitAndDrain(long[] times, float[] quaternions)
            throws InterruptedException {
        if (!changed) {
            long deadline = System.nanoTime() + MAX_WAIT_NS;
            long remaining = MAX_WAIT_NS;
            while (!changed && remaining > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
                remaining = deadline - System.nanoTime();
            }
        }
        changed = false;
        times[0] = pending.size();
        times[1] = previousPoseNs;
        int i = 0;
        while (!pending.isEmpty()) {
            Pose pose = pending.removeFirst();
            times[2 + i] = pose.time();
            Cv10ControllerReport report = pose.report();
            quaternions[4 * i] = report.x;
            quaternions[4 * i + 1] = report.y;
            quaternions[4 * i + 2] = report.z;
            quaternions[4 * i + 3] = report.w;
            ++i;
        }
        return latest;
    }

    synchronized void clear() {
        pending.clear();
        latest = null;
        previousPoseNs = 0;
        changed = true;
        notifyAll();
    }
}
