// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.ToDoubleFunction;
import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** All geometry in metres. Only fresh paired optical observations enter the fit. */
final class PlaneCalibration {
    static final long DURATION = 5_000_000_000L;
    record Geometry(double lens, double grip) {}
    // Measured on a CV10 and the original Huawei controllers, buttons tilted upward.
    static final Geometry CV10 = new Geometry(.022, .025);
    record Reading(long ns, Vec left, Vec right, Vec up) {}
    // Level the optical coordinates before correcting the lens-to-grip height.
    // A bias computed along gravity cannot be added to an unlevelled camera Y.
    record Alignment(Rotation level, double left, double right) {
        Vec grip(Vec ring, boolean isRight) {
            Vec p=ring.rotate(level);
            return new Vec(p.x(),p.y()+(isRight ? right : left),p.z());
        }
    }
    static Rotation level(Vec n) {
        return new Rotation(-n.z(), 0, n.x(), 1+n.y()).normalized();
    }
    record Result(double left, double right, Vec up,
                  double changeLeft, double changeRight) {
        Alignment alignment() { return new Alignment(level(up),left,right); }
    }
    record Floor(Vec anchor, Rotation level, Rotation local, double eyeHeight) {
        Vec position(Vec point) {
            Vec relative = point.minus(anchor).rotate(level);
            return relative.plus(new Vec(anchor.x(), eyeHeight, anchor.z()));
        }
        static Floor at(Vec point, Rotation orientation, Vec up, double eyeHeight) {
            Vec n = up.rotate(orientation).unit();
            if (!(n.y() > .65)) throw new IllegalArgumentException("眼镜倾斜过大，请按正常方向放平后重试");
            // Shortest rotation from the measured up axis to world +Y. Do not reset heading.
            Rotation level = PlaneCalibration.level(n);
            return new Floor(point, level, PlaneCalibration.level(up), eyeHeight);
        }
    }

    static double eyeHeight(double cm) {
        if (!(cm>=0 && cm<=250)) throw new IllegalArgumentException("请输入 0～250 厘米");
        return cm/100 + CV10.lens;
    }

    // Floor capture uses independent visual observations. Repeated gyro predictions
    // of the same visual frame must not count as multiple stationary observations.
    static final class FloorSamples {
        private record Sample(Vec point, Rotation rotation, Vec up) {}
        private final ArrayList<Sample> samples=new ArrayList<>();
        private final long start;
        private long first, last;
        FloorSamples(long start) { this.start=start; }
        int count() { return samples.size(); }

        void add(long visualNs, Vec point, Rotation rotation, Vec acceleration, double omega) {
            if (visualNs<=start || visualNs<=last || visualNs-start>DURATION) return;
            if (!(omega>=0 && omega<.12 && Math.abs(acceleration.length()-9.81)<.65)) return;
            Vec up=acceleration.unit();
            if (!(up.y()>.70 && Double.isFinite(point.length()))) return;
            if (samples.isEmpty()) first=visualNs;
            last=visualNs;
            samples.add(new Sample(point,rotation,up));
        }

        Floor finish(double cm) {
            double height=eyeHeight(cm);
            if (count()<10 || last-first<1_500_000_000L || last-start<DURATION-500_000_000L)
                throw new IllegalArgumentException("背景定位不足，请让镜头朝向明亮的门框或家具，再放稳眼镜");
            Sample base=samples.get(count()/2);
            Vec sum=new Vec(0,0,0), vertical=new Vec(0,0,0);
            int stable=0;
            for (Sample s:samples) {
                if (s.point.minus(base.point).length()>.02 ||
                        s.rotation.errorDegrees(base.rotation)>1.5 || s.up.dot(base.up)<.999) continue;
                sum=sum.plus(s.point);
                vertical=vertical.plus(s.up.rotate(s.rotation));
                stable++;
            }
            if (stable*5<count()*4 || samples.get(count()-1).point.minus(base.point).length()>.02)
                throw new IllegalArgumentException("眼镜或背景有移动，请在稳定的平面上重试");
            Vec local=vertical.unit().rotate(base.rotation.inverse());
            return Floor.at(sum.scale(1.0/stable),base.rotation,local,height);
        }
    }

    private final ArrayList<Reading> samples = new ArrayList<>();
    private final long start;
    private long last;

    PlaneCalibration(long start) {
        this.start = start;
        last = start;
    }

    int count() { return samples.size(); }

    void add(long ns, Vec left, Vec right, Vec acceleration, double omega) {
        if (ns <= last || ns - start > DURATION || left == null || right == null || acceleration == null) return;
        if (!(omega >= 0 && omega < .12 && Math.abs(acceleration.length()-9.81) < .65)) return;
        Vec up = acceleration.unit();
        if (!(up.y() > .70 && left.z() < -.16 && right.z() < -.16 &&
                left.length() < 1 && right.length() < 1 && right.x() - left.x() >= .09)) return;
        samples.add(new Reading(ns,left,right,up));
        last = ns;
    }

    private double median(ToDoubleFunction<Reading> value) {
        double[] sorted = new double[samples.size()];
        for (int i=0; i<sorted.length; i++) sorted[i] = value.applyAsDouble(samples.get(i));
        Arrays.sort(sorted);
        return (sorted[(sorted.length-1)/2]+sorted[sorted.length/2])*.5;
    }

    private Vec medianPoint(java.util.function.Function<Reading,Vec> vector) {
        return new Vec(median(r->vector.apply(r).x()), median(r->vector.apply(r).y()),
                median(r->vector.apply(r).z()));
    }

    Result finish(Geometry model) {
        if (count() < 30 || last-samples.get(0).ns < 3_500_000_000L ||
                last-start < DURATION-500_000_000L)
            throw new IllegalArgumentException("有效配对不足，请唤醒手柄并让两只灯环分别位于镜头中线两侧");
        Vec l=medianPoint(Reading::left), r=medianPoint(Reading::right), up=medianPoint(Reading::up).unit();
        int good=0;
        for (Reading s:samples) {
            if (s.left.minus(l).length() <= .012 && s.right.minus(r).length() <= .012 &&
                    s.up.dot(up) > .999) good++;
        }
        if (good*5 < count()*4) throw new IllegalArgumentException("设备有移动，请保持静止后重试");
        double yl=median(s->s.left.dot(up)), yr=median(s->s.right.dot(up));
        if (Math.abs(yl-yr) > .03) throw new IllegalArgumentException("左右灯环高度不同，请检查摆放方式");
        double target = model.grip - model.lens;
        double left = target-yl, right = target-yr;
        if (!(Math.max(Math.abs(left), Math.abs(right)) <= .15))
            throw new IllegalArgumentException("修正量过大，请检查眼镜和手柄是否在同一平面");
        return new Result(left,right,up,target-l.y(),target-r.y());
    }
}
