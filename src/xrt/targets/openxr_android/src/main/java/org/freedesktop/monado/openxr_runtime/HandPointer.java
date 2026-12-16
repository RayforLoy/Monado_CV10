package org.freedesktop.monado.openxr_runtime;

import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;

/** One HID stream per controller. No position is measured here. */
final class HandPointer {
    record Sample(Rotation orientation, int epoch) {}
    private final double lateral;
    private Rotation sensor, neutral, displayed;
    private long last, heldSince;
    private int epoch;
    private double bx, by, bz, still;
    private double lastUpX, lastUpY, lastUpZ;
    private boolean centered;

    HandPointer(boolean right) {
        // Y700 pitch-up capture: the left sensor rotates around -Y and the right around +Y.
        lateral = right ? 1 : -1;
    }

    Sample update(Cv10KitReport.Hand hand) {
        return step(hand.deviceNs, hand.ax, hand.ay, hand.az, hand.gx, hand.gy, hand.gz,
                (hand.buttons & Cv10KitReport.Hand.STICK_CLICK) != 0);
    }

    synchronized Sample step(long time, double ax, double ay, double az, double gx, double gy, double gz, boolean pressed) {
        double dt = (time - last) * 1e-9;
        last = time;
        double g = Math.sqrt(ax * ax + ay * ay + az * az);
        boolean gravity = g > 8.7 && g < 10.9;
        if (gravity) { lastUpX = ax / g; lastUpY = ay / g; lastUpZ = az / g; }
        if (sensor == null || dt <= 0 || dt > 0.1) {
            heldSince = 0;
            centered = false;
            still = 0;
            sensor = null;
            if (!gravity) return null;
            center(ax / g, ay / g, az / g);
            dt = 0;
        }

        // Estimate zero-rate offset only during sustained stillness.
        double speed2 = gx * gx + gy * gy + gz * gz;
        if (Math.abs(g - 9.81) < 0.45 && speed2 < 0.025 * 0.025) {
            still += dt;
            if (still > 0.25) {
                double weight = -Math.expm1(-dt / 0.6);
                bx += weight * (gx - bx);
                by += weight * (gy - by);
                bz += weight * (gz - bz);
            }
        } else still = 0;
        Rotation delta = Rotation.fromVector((gx - bx) * dt, (gy - by) * dt, (gz - bz) * dt);
        sensor = sensor.multiply(delta).normalized();
        if (gravity && speed2 < 4) {
            Rotation up = sensor.multiply(new Rotation(ax / g, ay / g, az / g, 0)).multiply(sensor.inverse());
            double gain = dt * (1 - Math.abs(g - 9.81) / 1.2);
            // Measured up cross world up. Gravity cannot correct yaw.
            sensor = Rotation.fromVector(-up.z() * gain, 0, up.x() * gain).multiply(sensor).normalized();
        }

        if (!pressed) {
            heldSince = 0;
            centered = false;
        } else if (heldSince == 0) {
            heldSince = time;
        } else if (!centered && time - heldSince >= 700_000_000L && gravity && speed2 < 0.16) {
            center(ax / g, ay / g, az / g);
            centered = true;
        }
        Rotation relative = sensor.multiply(neutral.inverse()).normalized();
        // Filter only the displayed ray. Keep integration, bias and recenter independent.
        if (displayed != null && speed2 < .25 * .25) {
            double motion = Math.min(1, displayed.errorDegrees(relative) / .45);
            double weight = 1 - Math.exp(-dt / .052) * (1 - motion * motion);
            displayed = displayed.interpolate(relative, weight);
        } else {
            displayed = relative;
        }
        return new Sample(displayed, epoch);
    }

    /** Recenter on the latest gravity observation (HOME long-press path). */
    synchronized void recenter() {
        if (sensor == null || neutral == null) return;
        if (lastUpX == 0 && lastUpY == 0 && lastUpZ == 0) return;
        center(lastUpX, lastUpY, lastUpZ);
    }

    private void center(double x, double y, double z) {
        // Project the mirrored lateral sensor axis onto the plane normal to gravity.
        double dot = lateral * y;
        double a = -dot * x, b = lateral - dot * y, c = -dot * z;
        double n = Math.sqrt(a * a + b * b + c * c);
        if (n < 0.15) {
            a = 1 - x * x; b = -x * y; c = -x * z;
            n = Math.sqrt(a * a + b * b + c * c);
        }
        a /= n; b /= n; c /= n;
        neutral = Rotation.fromBasis(new double[] {
                a, b, c, 0, x, y, z, 0, b*z-c*y, c*x-a*z, a*y-b*x, 0}).normalized();
        sensor = neutral;
        displayed = null;
        epoch = (epoch + 1) & 0xffff;
    }
}
