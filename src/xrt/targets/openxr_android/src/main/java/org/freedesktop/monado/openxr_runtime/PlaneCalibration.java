// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.ToDoubleFunction;
import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** All geometry in metres. Only simultaneous optical observations enter the fit. */
final class PlaneCalibration {
    static final long DURATION = 5_000_000_000L;
    record Geometry(double lens, double grip) {}
    // Measured on a CV10 and the original Huawei controllers, buttons tilted upward.
    static final Geometry CV10 = new Geometry(.022, .025);
    record Reading(long ns, Vec left, Vec right, Vec up) {}
    record Result(double left, double right, Vec up, double eyeHeight) {}
    record Floor(Vec anchor, Rotation level, double eyeHeight) {
        Vec position(Vec point) {
            Vec relative = point.minus(anchor).rotate(level);
            return relative.plus(new Vec(anchor.x(), eyeHeight, anchor.z()));
        }
        static Floor at(Vec point, Rotation orientation, Vec up, double eyeHeight) {
            Vec n = up.rotate(orientation).unit();
            if (!(n.y() > .65)) throw new IllegalArgumentException("眼镜倾斜过大，请按正常方向放平后重试");
            // Shortest rotation from the measured up axis to world +Y. Do not reset heading.
            Rotation level = new Rotation(-n.z(), 0, n.x(), 1+n.y()).normalized();
            return new Floor(point, level, eyeHeight);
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

    Result finish(double planeHeight, Geometry model) {
        if (!(planeHeight >= 0 && planeHeight <= 2.5)) throw new IllegalArgumentException("平面高度请输入 0～250 厘米");
        if (count() < 30 || last-samples.get(0).ns < 3_500_000_000L ||
                last-start < DURATION-500_000_000L)
            throw new IllegalArgumentException("有效双手画面不足，请唤醒手柄，确认两只灯环都能看到");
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
        return new Result(left,right,up,planeHeight+model.lens);
    }
}
