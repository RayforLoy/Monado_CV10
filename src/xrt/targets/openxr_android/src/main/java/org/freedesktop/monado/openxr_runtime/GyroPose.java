package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Advances the last stereo orientation on the locator clock using its head gyroscope. */
final class GyroPose {
    private static final int HISTORY = 1024;
    private static final long MAX_IMU_GAP_NS = 20_000_000L;
    private static final long MAX_VISUAL_AGE_NS = 250_000_000L;
    private static final int LEFT_CAMERA_TO_IMU = 0x08 + 0xa8;
    private static final int CAMERA_DELAY = 0x4e0;

    record Rotation(double x, double y, double z, double w) {
        private static final Rotation IDENTITY = new Rotation(0, 0, 0, 1);

        static Rotation fromVector(double x, double y, double z) {
            double angle = Math.sqrt(x * x + y * y + z * z);
            double scale = angle < 1e-9 ? 0.5 : Math.sin(angle * 0.5) / angle;
            return new Rotation(x * scale, y * scale, z * scale, Math.cos(angle * 0.5));
        }

        static Rotation fromBasis(double[] m) {
            double trace = m[0] + m[5] + m[10];
            if (trace > 0) {
                double s = 2 * Math.sqrt(trace + 1);
                return new Rotation((m[9] - m[6]) / s, (m[2] - m[8]) / s, (m[4] - m[1]) / s, s / 4);
            }
            if (m[0] > m[5] && m[0] > m[10]) {
                double s = 2 * Math.sqrt(1 + m[0] - m[5] - m[10]);
                return new Rotation(s / 4, (m[1] + m[4]) / s, (m[2] + m[8]) / s, (m[9] - m[6]) / s);
            }
            if (m[5] > m[10]) {
                double s = 2 * Math.sqrt(1 + m[5] - m[0] - m[10]);
                return new Rotation((m[1] + m[4]) / s, s / 4, (m[6] + m[9]) / s, (m[2] - m[8]) / s);
            }
            double s = 2 * Math.sqrt(1 + m[10] - m[0] - m[5]);
            return new Rotation((m[2] + m[8]) / s, (m[6] + m[9]) / s, s / 4, (m[4] - m[1]) / s);
        }

        Rotation multiply(Rotation b) {
            return new Rotation(w * b.x + x * b.w + y * b.z - z * b.y,
                    w * b.y - x * b.z + y * b.w + z * b.x,
                    w * b.z + x * b.y - y * b.x + z * b.w,
                    w * b.w - x * b.x - y * b.y - z * b.z);
        }

        Rotation inverse() { return new Rotation(-x, -y, -z, w); }

        Rotation normalized() {
            double n = Math.sqrt(x * x + y * y + z * z + w * w);
            return new Rotation(x / n, y / n, z / n, w / n);
        }

        Rotation interpolate(Rotation b, double fraction) {
            double s = dot(b) < 0 ? -fraction : fraction;
            double a = 1 - fraction;
            return new Rotation(a * x + s * b.x, a * y + s * b.y, a * z + s * b.z,
                    a * w + s * b.w).normalized();
        }

        double errorDegrees(Rotation b) {
            return Math.toDegrees(2 * Math.acos(Math.min(1, Math.abs(dot(b)))));
        }

        private double dot(Rotation b) { return x * b.x + y * b.y + z * b.z + w * b.w; }
    }

    record LocatorPose(double x, double y, double z, Rotation rotation, Rotation gyro) {
        LocatorPose(double x, double y, double z, Rotation rotation) {
            this(x,y,z,rotation,rotation);
        }
    }
    record Sample(long time, long visualTime, double x, double y, double z, Rotation rotation, LocatorPose locator) {}
    record Comparison(double gyroErrorDegrees, double holdErrorDegrees) {}

    private final long[] times = new long[HISTORY];
    private final Rotation[] rotations = new Rotation[HISTORY];
    private final double[] cameraToImu = new double[12];
    private final Rotation cameraBasis;
    private final boolean smoothVisual;
    private final long cameraShift;
    private int start;
    private int count;
    private long lastTime;
    private double lastX, lastY, lastZ;
    private double biasX, biasY, biasZ;
    private Rotation integrated = Rotation.IDENTITY;
    private Rotation visualRotation;
    private Rotation lastMeasuredRotation;
    private Rotation anchorGyro;
    private long visualTime;
    private double px, py, pz;
    private double imuX, imuY, imuZ;

    GyroPose(byte[] calibration) throws IOException { this(calibration, false); }

    GyroPose(byte[] calibration, boolean smoothVisual) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(calibration).order(ByteOrder.LITTLE_ENDIAN);
        this.smoothVisual = smoothVisual;
        double delay = data.getDouble(CAMERA_DELAY);
        if (!Double.isFinite(delay) || Math.abs(delay) > 0.15) {
            throw new IOException("定位器相机与 IMU 的标定时差无效。");
        }
        cameraShift = Math.round(-delay * 1e9);
        for (int i = 0; i < cameraToImu.length; i++) {
            cameraToImu[i] = data.getDouble(LEFT_CAMERA_TO_IMU + i * 8);
            if (!Double.isFinite(cameraToImu[i])) throw new IOException("定位器相机与 IMU 外参无效。");
        }
        cameraBasis = Rotation.fromBasis(cameraToImu).normalized();
    }

    synchronized void add(long time, float gx, float gy, float gz) {
        if (time <= 0 || !Float.isFinite(gx) || !Float.isFinite(gy) || !Float.isFinite(gz)) return;
        double x = cameraToImu[0] * gx + cameraToImu[4] * gy + cameraToImu[8] * gz;
        double y = cameraToImu[1] * gx + cameraToImu[5] * gy + cameraToImu[9] * gz;
        double z = cameraToImu[2] * gx + cameraToImu[6] * gy + cameraToImu[10] * gz;
        long dt = time - lastTime;
        if (lastTime != 0 && dt <= 0 && dt >= -MAX_IMU_GAP_NS) return;
        if (lastTime == 0 || dt <= 0 || dt > MAX_IMU_GAP_NS) {
            start = count = 0;
            anchorGyro = null;
            visualTime = 0;
            integrated = Rotation.IDENTITY;
        } else {
            double halfDt = dt * 0.5e-9;
            integrated = integrated.multiply(Rotation.fromVector((x + lastX - 2*biasX) * halfDt,
                    (y + lastY - 2*biasY) * halfDt, (z + lastZ - 2*biasZ) * halfDt)).normalized();
        }
        if (count == HISTORY) {
            start = slot(1);
            count--;
        }
        int index = slot(count++);
        times[index] = lastTime = time;
        rotations[index] = integrated;
        lastX = x;
        lastY = y;
        lastZ = z;
    }

    Comparison correct(long cameraTime, double[] position, double[] rotationVector) {
        return correct(cameraTime, position, rotationVector, null);
    }

    synchronized Comparison correct(long cameraTime, double[] position, double[] rotationVector, double[] background) {
        long timestamp = cameraTime + cameraShift;
        if (timestamp <= visualTime) return null;
        Rotation gyro = at(timestamp);
        if (gyro == null) return null;
        Rotation measured = Rotation.fromVector(rotationVector[0], rotationVector[1], rotationVector[2]);
        // A short visual outage need not reset the gyro alignment. This prediction
        // is only for correcting a new frame, never for publishing stale tracking.
        Sample prior = smoothVisual && background != null && timestamp - visualTime <= 1_000_000_000L
                && anchorGyro != null ? predict(timestamp, gyro) : sample(timestamp);
        Comparison comparison = prior == null ? null : new Comparison(prior.rotation().errorDegrees(measured),
                lastMeasuredRotation.errorDegrees(measured));
        if (smoothVisual && prior != null) {
            // Keep the gyroscope response and blend each delayed visual correction over several frames.
            double weight = -Math.expm1(-(timestamp - visualTime) / 180_000_000.0);
            if (background != null) {
                // Sparse, nearly planar scenes can trade rotation for translation in PnP.
                // Let the gyro carry head turns. Correct drift slowly using the visual residual.
                double elapsed = Math.min(timestamp - visualTime, 80_000_000L);
                double gain = -Math.expm1(-elapsed / 680_000_000.0);
                double maxCorrection = timestamp - visualTime > MAX_VISUAL_AGE_NS ? .035 : .15;
                double limit = maxCorrection / Math.max(.001, comparison.gyroErrorDegrees());
                Rotation fused = prior.rotation().interpolate(measured, Math.min(gain, limit));
                double[] refined = solveCenter(background, fused, position);
                if (refined == null) return null;
                // Integrate persistent, small local visual errors as gyro bias.
                // A fixed per-frame angle cap alone cannot cancel drift at low camera rates.
                if (timestamp - visualTime < 150_000_000L && comparison.gyroErrorDegrees() < 3 &&
                        anchorGyro.inverse().errorDegrees(gyro) < 2) {
                    Rotation error = measured.inverse().multiply(prior.rotation());
                    double k = Math.copySign(2 * .65 * elapsed * 1e-9, error.w());
                    biasX = clampBias(biasX + k*error.x());
                    biasY = clampBias(biasY + k*error.y());
                    biasZ = clampBias(biasZ + k*error.z());
                }
                position = refined;
                visualRotation = fused;
            } else {
                visualRotation = prior.rotation().interpolate(measured, weight);
            }
        } else {
            visualRotation = measured;
        }
        lastMeasuredRotation = measured;
        visualTime = timestamp;
        anchorGyro = gyro.inverse();
        px = position[0];
        py = position[1];
        pz = position[2];
        // T_B0_Bt = T_B_C * T_C0_Ct * inverse(T_B_C). Hold the body position until the next image.
        Rotation body = locatorRotation(background == null ? measured : visualRotation);
        Rotation lever = new Rotation(cameraToImu[3], cameraToImu[7], cameraToImu[11], 0);
        Rotation rotatedLever = body.multiply(lever).multiply(body.inverse());
        imuX = cameraToImu[0] * px + cameraToImu[1] * py + cameraToImu[2] * pz + lever.x() - rotatedLever.x();
        imuY = cameraToImu[4] * px + cameraToImu[5] * py + cameraToImu[6] * pz + lever.y() - rotatedLever.y();
        imuZ = cameraToImu[8] * px + cameraToImu[9] * py + cameraToImu[10] * pz + lever.z() - rotatedLever.z();
        return comparison;
    }

    private static double clampBias(double value) {
        return Math.max(-.035, Math.min(.035, value));
    }

    // Each inlier is (world X,Y,Z, normalized u,v). Rotate into camera axes.
    // If C is the camera center in those axes, Cx-u*Cz = X-u*Z and similarly for y.
    // Eliminate Cx,Cy by weighted centering, then solve the remaining scalar equation.
    static double[] solveCenter(double[] points, Rotation q, double[] initial) {
        if (points.length < 40 || points.length % 5 != 0) return null;
        Rotation inv = q.inverse();
        Rotation c = inv.multiply(new Rotation(initial[0],initial[1],initial[2],0)).multiply(q);
        double x = c.x(), y = c.y(), z = c.z();
        double[] local = points.clone();
        for (int i=0; i<points.length; i+=5) {
            Rotation p = inv.multiply(new Rotation(points[i],points[i+1],points[i+2],0)).multiply(q);
            local[i]=p.x(); local[i+1]=p.y(); local[i+2]=p.z();
        }
        for (int pass=0; pass<3; pass++) {
            double sw=0, su=0, sv=0, sa=0, sb=0, quadratic=0, cross=0;
            int support=0;
            for (int i=0; i<local.length; i+=5) {
                double depth=local[i+2]-z;
                if (!(depth > .15)) continue;
                double u=local[i+3], v=local[i+4];
                double a=local[i]-u*local[i+2], b=local[i+1]-v*local[i+2];
                double error = Math.hypot(a-x+u*z,b-y+v*z)/depth;
                if (error < .016) support++;
                // One least-squares pass followed by robust reweighting in angular units.
                double w = (pass==0 ? 1 : Math.min(1,.005/Math.max(1e-9,error))) / (depth*depth);
                sw+=w; su+=w*u; sv+=w*v; sa+=w*a; sb+=w*b;
                quadratic+=w*(u*u+v*v); cross+=w*(u*a+v*b);
            }
            if (sw <= 0) return null;
            double spread = quadratic-(su*su+sv*sv)/sw;
            if (!(spread > .0016*sw)) return null;
            if (pass==2 && (support<8 || support*10<points.length)) return null;
            z=((su*sa+sv*sb)/sw-cross)/spread;
            x=(sa+su*z)/sw;
            y=(sb+sv*z)/sw;
        }
        Rotation p=q.multiply(new Rotation(x,y,z,0)).multiply(inv);
        double dx=p.x()-initial[0], dy=p.y()-initial[1], dz=p.z()-initial[2];
        if (!(dx*dx+dy*dy+dz*dz < .25*.25)) return null;
        return new double[]{p.x(),p.y(),p.z()};
    }

    synchronized Sample sample(long time) {
        if (anchorGyro == null || time < visualTime || time - visualTime > MAX_VISUAL_AGE_NS) return null;
        Rotation gyro = at(time);
        if (gyro == null) return null;
        return predict(time, gyro);
    }

    private Sample predict(long time, Rotation gyro) {
        Rotation camera = visualRotation.multiply(anchorGyro.multiply(gyro)).normalized();
        return new Sample(time, visualTime, px, py, pz, camera,
                new LocatorPose(imuX, imuY, imuZ, locatorRotation(camera), locatorRotation(gyro)));
    }

    private Rotation locatorRotation(Rotation camera) {
        return cameraBasis.multiply(camera).multiply(cameraBasis.inverse()).normalized();
    }

    private Rotation at(long timestamp) {
        if (count == 0 || timestamp < times[start] || timestamp > lastTime) return null;
        int low = 0;
        int high = count - 1;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (times[slot(middle)] < timestamp) low = middle + 1;
            else high = middle;
        }
        int next = slot(low);
        if (times[next] == timestamp) return rotations[next];
        int previous = slot(low - 1);
        double fraction = (double) (timestamp - times[previous]) / (times[next] - times[previous]);
        return rotations[previous].interpolate(rotations[next], fraction);
    }

    private int slot(int offset) { return (start + offset) & (HISTORY - 1); }
}
