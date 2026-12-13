package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** Newest-frame-only processing keeps USB and the head tracker independent of LED fitting. */
final class OpticalHands implements AutoCloseable {
    // Matches the native report freshness window (250 ms): on this host the
    // optical solve plus transport regularly exceeds 130 ms, which starved
    // the ring stream and left models following rotation only.
    private static final long MAX_AGE = 250_000_000L;
    record Position(long ns, Vec ring, int camera0, int camera1) {}
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Track left = new Track(), right = new Track();
    private final StereoHands tracker, resting;
    private final byte[] planeA=new byte[640*480], planeB=new byte[640*480];
    private final Vec midpoint;
    private volatile int frames, both, leftHits, rightHits;
    private volatile long durationUs;
    private volatile String error;
    record Pair(long ns, Vec left, Vec right) {}
    private volatile PlaneFrames plane;
    private volatile PlaneCalibration.Alignment alignment;
    ParallaxRuntimePose runtime;
    void setAlignment(PlaneCalibration.Alignment value) { alignment=value; }

    // A static pair may be illuminated on alternate exposures. Consume each strict
    // optical observation at most once, never use a prediction or a stale reading.
    static final class PlaneFrames {
        private long leftNs, rightNs;
        private Vec l, r;
        volatile int leftCount, rightCount;
        volatile Pair latest;

        void accept(long ns, Vec a, Vec b) {
            if (a!=null) { leftNs=ns; l=a; leftCount++; }
            if (b!=null) { rightNs=ns; r=b; rightCount++; }
            if (l!=null && r!=null && Math.abs(leftNs-rightNs)<=100_000_000L) {
                latest=new Pair(ns,l,r);
                l=r=null;
            }
        }

        Pair read(long now) {
            Pair p=latest;
            return p!=null && now>=p.ns && now-p.ns<=MAX_AGE ? p : null;
        }
    }

    void setPlane(PlaneFrames frames) { plane=frames; }

    private static Vec ring(StereoHands.Fit fit, Vec midpoint) {
        if (fit==null) return null;
        Vec p=fit.center().minus(midpoint);
        return new Vec(p.y(), -p.x(), p.z() - .055);
    }

    OpticalHands(byte[] calibration, byte[] template) throws IOException {
        tracker = new StereoHands(calibration, template);
        resting = new StereoHands(calibration, template, true);
        var cameras = Cv10KitCalibration.locatorCameras(calibration);
        double[] a = cameras[0].tbc, b = cameras[1].tbc;
        midpoint = new Vec((a[4]+b[4])/2, (a[5]+b[5])/2, (a[6]+b[6])/2);
    }

    static final class Track {
        Position previous;
        private Vec lastStep;
        volatile Position latest;
        volatile int rejZ, rejStep, rejWeak;
        void update(StereoHands.Fit fit, long ns, Vec midpoint) {
            update(fit,ns,midpoint,0);
        }
        void update(StereoHands.Fit fit, long ns, Vec midpoint, double turnRate) {
            if (fit == null) return;
            Vec ring = ring(fit,midpoint);
            if (!(ring.z() < -0.16 && ring.length() < 1.1)) { rejZ++; return; }
            Position old = previous;
            if (old != null && ns <= old.ns) return;
            int a = Long.bitCount(fit.leftMask()), b = Long.bitCount(fit.rightMask());
            if (old != null && ns - old.ns <= MAX_AGE &&
                    ring.minus(old.ring).length() > .022 + (ns-old.ns)*3.5e-9) { rejStep++; return; }
            previous = new Position(ns, ring, a, b);
            long gap = old == null ? Long.MAX_VALUE : ns - old.ns;
            if (gap > MAX_AGE) {
                lastStep = null;
                // Strong stereo matches can stand alone. A nearby reappearance may
                // also use the last published point to confirm identity, never its timestamp.
                Position last = latest;
                boolean strong = fit.count() >= 7 && fit.rms() <= 1.2;
                boolean nearby = last != null && ns - last.ns <= 220_000_000L &&
                        ring.minus(last.ring).length() < .04 && fit.count() >= 5 && fit.rms() <= 1.5;
                // Moderate fits (the old nearby thresholds) may also stand
                // alone: on this host reacquisitions after >250ms gaps are
                // usually moderate, and rejecting them left controllers
                // estimated (rotation-only) for seconds at a time.
                boolean moderate = fit.count() >= 5 && fit.rms() <= 1.5;
                if (!strong && !nearby && !moderate) { rejWeak++; return; }
            }
            Position prior = latest;
            if (prior != null && ns - prior.ns <= 220_000_000L) {
                Vec delta = ring.minus(prior.ring);
                double distance = delta.length();
                double dt = Math.min(ns - prior.ns, 50_000_000L) * 1e-9;
                // Small LED fit changes are noisy, especially along depth. Let
                // sustained motion through, but bound the first unconfirmed step.
                double motion = Math.max(0, Math.min(1, (distance - .0035) / .009));
                // Strong stereo fits (same gate as reacquisition above) carry
                // low noise; let them through with a short tau so small
                // translations do not feel thresholded. Weak fits keep the
                // long tau that suppresses LED fit jitter.
                double tau = fit.count() >= 7 && fit.rms() <= 1.2 ? .060 : .235;
                double weight = 1 - Math.exp(-dt / tau) * (1 - motion * motion);
                double support = .20 * distance * distance;
                if (distance > .003 && (gap > MAX_AGE ||
                        (old.ring.minus(prior.ring).dot(delta) < support &&
                                (lastStep == null || lastStep.dot(delta) < support)))) {
                    weight = Math.min(weight, .12 * dt / distance);
                }
                // A stationary grip moves in camera coordinates during a head turn.
                // Prefer the world-space filter when that motion explains the step.
                if (gap<=MAX_AGE && distance < .004 + turnRate*dt*ring.length()*1.5) {
                    double turn = Math.max(0,Math.min(1,(turnRate-.08)/.35));
                    weight += turn*(1-weight);
                }
                ring = prior.ring.plus(delta.scale(weight));
            }
            lastStep = gap > MAX_AGE ? null : previous.ring.minus(old.ring);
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
        // A single bad frame must not latch the optical pipeline off for the
        // rest of the session; skip it and keep solving subsequent frames.
        if (ns <= 0) return;
        worker.execute(() -> {
            long start = System.nanoTime();
            if (start - ns > MAX_AGE) return;
            try {
                PlaneFrames sampling=plane;
                if (sampling!=null) {
                    System.arraycopy(frame.camera0,0,planeA,0,planeA.length);
                    System.arraycopy(frame.camera1,0,planeB,0,planeB.length);
                }
                var pair = tracker.detect(frame.camera0, frame.camera1, frame.frame.deviceNs);
                double turnRate = runtime==null ? 0 : runtime.turnRate();
                left.update(pair.left(), ns, midpoint, turnRate);
                right.update(pair.right(), ns, midpoint, turnRate);
                if (sampling!=null) {
                    var flat=resting.detect(planeA,planeB,frame.frame.deviceNs);
                    sampling.accept(ns,ring(flat.left(),midpoint),ring(flat.right(),midpoint));
                }
                error = null;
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
        var a=alignment;
        Vec grip=a==null ? p.ring : a.grip(p.ring,isRight);
        if (runtime!=null && !runtime.cinema()) {
            var basis = runtime.defaultHandBasis();
            if (a==null && basis!=null) grip=grip.rotate(basis);
            if (ParallaxRuntimePose.trimQuarters!=0)
                grip=grip.rotate(GyroPose.Rotation.fromVector(0,0,-Math.toRadians(ParallaxRuntimePose.trimQuarters*.25)));
        }
        out[17] = (float)grip.x();
        out[18] = (float)grip.y();
        out[19] = (float)grip.z();
        return p.ns;
    }

    String status(long now) {
        if (error != null) return "光学定位已回退 · " + error;
        int n = frames;
        return "左手 " + left.label(now) + "　右手 " + right.label(now)
                + "\n匹配帧数　左 " + leftHits + "　右 " + rightHits + "　双手 " + both + "/" + n + " 帧 · 平均耗时 " + durationUs / Math.max(1,n) / 1000 + " ms"
                + "\n拒收 左 Z/步/弱 " + left.rejZ + "/" + left.rejStep + "/" + left.rejWeak
                + "　右 " + right.rejZ + "/" + right.rejStep + "/" + right.rejWeak;
    }

    public void close() { worker.shutdownNow(); }
}
