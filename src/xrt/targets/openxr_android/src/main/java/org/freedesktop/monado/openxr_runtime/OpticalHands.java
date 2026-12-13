package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** Newest-frame-only processing keeps USB and the head tracker independent of LED fitting. */
final class OpticalHands implements AutoCloseable {
    private static final long MAX_AGE = 130_000_000L;
    record Position(long ns, Vec ring, int camera0, int camera1) {}
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Track left = new Track(), right = new Track();
    private final StereoHands tracker;
    private final Vec midpoint;
    private volatile int frames, both, leftHits, rightHits;
    private volatile long durationUs;
    private volatile String error;
    record Pair(long ns, Vec left, Vec right) {}
    private volatile Pair observed;

    Pair observation(long now) {
        Pair p=observed;
        return p!=null && now>=p.ns && now-p.ns<=MAX_AGE ? p : null;
    }

    OpticalHands(byte[] calibration, byte[] template) throws IOException {
        tracker = new StereoHands(calibration, template);
        var cameras = Cv10KitCalibration.locatorCameras(calibration);
        double[] a = cameras[0].tbc, b = cameras[1].tbc;
        midpoint = new Vec((a[4]+b[4])/2, (a[5]+b[5])/2, (a[6]+b[6])/2);
    }

    static final class Track {
        Position previous;
        volatile Position latest;
        void update(StereoHands.Fit fit, long ns, Vec midpoint) {
            if (fit == null) return;
            Vec p = fit.center().minus(midpoint);
            // Worn Y700 capture: +Y right, -X up, -Z forward. Nominal eye-to-camera offset.
            Vec ring = new Vec(p.y(), -p.x(), p.z() - 0.055);
            if (!(ring.z() < -0.16 && ring.length() < 1.1)) return;
            Position old = previous;
            if (old != null && ns <= old.ns) return;
            int a = Long.bitCount(fit.leftMask()), b = Long.bitCount(fit.rightMask());
            if (old != null && ns - old.ns <= MAX_AGE &&
                    ring.minus(old.ring).length() > .022 + (ns-old.ns)*3.5e-9) return;
            previous = new Position(ns, ring, a, b);
            long gap = old == null ? Long.MAX_VALUE : ns - old.ns;
            if (gap > MAX_AGE) {
                // Strong stereo matches can stand alone. A nearby reappearance may
                // also use the last published point to confirm identity, never its timestamp.
                Position last = latest;
                boolean strong = fit.count() >= 7 && fit.rms() <= 1.2;
                boolean nearby = last != null && ns - last.ns <= 220_000_000L &&
                        ring.minus(last.ring).length() < .04 && fit.count() >= 5 && fit.rms() <= 1.5;
                if (!strong && !nearby) return;
            } else {
                double dt = gap * 1e-9;
                Position prior = latest;
                if (prior != null && prior.ns == old.ns) {
                    // Smooth stationary noise in seconds, not frames. Follow deliberate
                    // motion immediately once the accumulated displacement exceeds 12 mm.
                    Vec delta = ring.minus(prior.ring);
                    double motion = Math.max(0, Math.min(1, (delta.length() - .003) / .009));
                    double weight = 1 - Math.exp(-dt / .085) * (1 - motion * motion);
                    ring = prior.ring.plus(delta.scale(weight));
                }
            }
            latest = new Position(ns, ring, a, b);
        }

        Position read(long now) {
            Position p = latest;
            return p != null && now >= p.ns && now - p.ns <= MAX_AGE ? p : null;
        }

        String label(long now) {
            Position p = read(now);
            return p == null ? "估算" : "光学 " + p.camera0 + "/" + p.camera1 + " 灯";
        }
    }

    void submit(Cv10KitReport.StereoFrame frame, long ns) {
        if (ns <= 0 || error != null) return;
        worker.execute(() -> {
            long start = System.nanoTime();
            if (start - ns > MAX_AGE) return;
            try {
                var pair = tracker.detect(frame.camera0, frame.camera1, frame.frame.deviceNs);
                left.update(pair.left(), ns, midpoint);
                right.update(pair.right(), ns, midpoint);
                Position a=left.latest, b=right.latest;
                if (a!=null && b!=null && a.ns==ns && b.ns==ns &&
                        pair.left().count()>=5 && pair.right().count()>=5)
                    observed = new Pair(ns,a.ring,b.ring);
                else observed = null;
                if (pair.left() != null) leftHits++;
                if (pair.right() != null) rightHits++;
                if (pair.left() != null && pair.right() != null) both++;
                durationUs += (System.nanoTime() - start)/1000;
                frames++;
            } catch (RuntimeException failure) {
                error = failure.toString();
            }
        });
    }

    long read(boolean isRight, long now, float[] out) {
        Position p = (isRight ? right : left).read(now);
        if (p == null) return 0;
        out[17] = (float)p.ring.x();
        out[18] = (float)p.ring.y();
        out[19] = (float)p.ring.z();
        return p.ns;
    }

    String status(long now) {
        if (error != null) return "光学定位已回退 · " + error;
        int n = frames;
        return "左手 " + left.label(now) + "　右手 " + right.label(now)
                + "\n匹配帧数　左 " + leftHits + "　右 " + rightHits + "　双手 " + both + "/" + n + " 帧 · 平均耗时 " + durationUs / Math.max(1,n) / 1000 + " ms";
    }

    public void close() { worker.shutdownNow(); }
}
