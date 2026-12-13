// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from the Parallax project (StereoOdometry.java), GPL-3.0-or-later.
package org.freedesktop.monado.openxr_runtime;

import org.opencv.calib3d.Calib3d;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfDMatch;
import org.opencv.core.MatOfDouble;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.MatOfPoint3f;
import org.opencv.core.Point;
import org.opencv.core.Point3;
import org.opencv.core.Size;
import org.opencv.features2d.BFMatcher;
import org.opencv.features2d.SIFT;
import org.opencv.imgproc.Imgproc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Metric poses of the first camera relative to a fixed stereo keyframe. */
final class StereoOdometry implements AutoCloseable {
    record Pose(double[] position, double[] rotation, int inliers, double[] background) {}

    private record Features(Point[] rays, Mat descriptors) implements AutoCloseable {
        @Override
        public void close() { descriptors.release(); }
    }

    private record Camera(Mat k, Mat d, double[] cameraToImu, double focal) implements AutoCloseable {
        @Override
        public void close() {
            k.release();
            d.release();
        }
    }

    private final Camera left;
    private final Camera right;
    private final double[] leftToRight;
    private final Mat firstProjection = Mat.eye(3, 4, CvType.CV_64F);
    private final Mat secondProjection = new Mat(3, 4, CvType.CV_64F);
    private final Mat identity = Mat.eye(3, 3, CvType.CV_64F);
    private final MatOfDouble noDistortion = new MatOfDouble();
    private final SIFT sift = SIFT.create(2300, 3, 0.013, 10, 1.6);
    private final BFMatcher matcher = BFMatcher.create(Core.NORM_L2, false);
    private final org.opencv.imgproc.CLAHE equalize = Imgproc.createCLAHE(2, new Size(8, 8));

    private Point3[] landmarks = new Point3[0];
    private Mat referenceDescriptors;
    private int keyframe = -1;
    private boolean backgroundOnly;

    void useBackgroundOnly() { backgroundOnly = true; }

    StereoOdometry(byte[] parameters) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(parameters).order(ByteOrder.LITTLE_ENDIAN);
        verifyCamera(data, 0x08);
        verifyCamera(data, 0x138);
        left = readCamera(data, 0x08);
        right = readCamera(data, 0x138);
        leftToRight = relativeTransform(left.cameraToImu(), right.cameraToImu());
        secondProjection.put(0, 0, leftToRight);
    }

    int landmarkCount() { return landmarks.length; }
    int keyframe() { return keyframe; }

    /** Drop the reference map so the next considerKeyframe builds a fresh one.
     * Without this, re-keyframing required beating the stale landmark count,
     * which kept the dead map alive forever after the viewpoint changed. */
    void resetMap() {
        if (referenceDescriptors != null) {
            referenceDescriptors.release();
            referenceDescriptors = null;
        }
        landmarks = new Point3[0];
        keyframe = -1;
    }

    void considerKeyframe(int index, byte[] leftPixels, byte[] rightPixels) {
        try (Features a = features(leftPixels, left); Features b = features(rightPixels, right);
             var scope = new Mats()) {
            var matches = match(a.descriptors(), b.descriptors(), 0.75);
            if (matches.size() <= Math.max(7, landmarks.length)) return;
            Point[] leftRays = new Point[matches.size()];
            Point[] rightRays = new Point[matches.size()];
            for (int i = 0; i < matches.size(); i++) {
                var match = matches.get(i);
                leftRays[i] = a.rays()[match.queryIdx];
                rightRays[i] = b.rays()[match.trainIdx];
            }
            Mat leftPoints = scope.own(new MatOfPoint2f(leftRays));
            Mat rightPoints = scope.own(new MatOfPoint2f(rightRays));
            Mat homogeneous = scope.own(new Mat());
            Calib3d.triangulatePoints(firstProjection, secondProjection, leftPoints, rightPoints, homogeneous);
            var validPoints = new ArrayList<Point3>();
            var validDescriptors = new ArrayList<Mat>();
            for (int i = 0; i < matches.size(); i++) {
                double w = homogeneous.get(3, i)[0];
                if (Math.abs(w) < 1e-9) continue;
                double x = homogeneous.get(0, i)[0] / w;
                double y = homogeneous.get(1, i)[0] / w;
                double z = homogeneous.get(2, i)[0] / w;
                double rightDepth = leftToRight[8] * x + leftToRight[9] * y
                        + leftToRight[10] * z + leftToRight[11];
                // Hands held near the face can otherwise dominate the fixed visual reference.
                if (backgroundOnly && x*x + y*y + z*z < 0.65*0.65) continue;
                if (z > 0.15 && z < 6 && rightDepth > 0.15 && epipolarError(leftRays[i], rightRays[i]) < 2) {
                    validPoints.add(new Point3(x, y, z));
                    validDescriptors.add(scope.own(a.descriptors().row(matches.get(i).queryIdx)));
                }
            }
            if (validPoints.size() <= Math.max(7, landmarks.length)) return;
            Mat descriptors = new Mat();
            try {
                Core.vconcat(validDescriptors, descriptors);
            } catch (RuntimeException error) {
                descriptors.release();
                throw error;
            }
            if (referenceDescriptors != null) referenceDescriptors.release();
            referenceDescriptors = descriptors;
            landmarks = validPoints.toArray(new Point3[0]);
            keyframe = index;
        }
    }

    Pose pose(byte[] pixels) {
        if (referenceDescriptors == null) return null;
        try (Features current = features(pixels, left); var scope = new Mats()) {
            var matches = match(referenceDescriptors, current.descriptors(), 0.78);
            if (backgroundOnly) {
                // One observed keypoint cannot support multiple independent landmarks.
                boolean[] used = new boolean[current.rays().length];
                matches.sort((a,b) -> Float.compare(a.distance,b.distance));
                matches.removeIf(m -> {
                    if (used[m.trainIdx]) return true;
                    used[m.trainIdx] = true;
                    return false;
                });
            }
            if (matches.size() < 8) return null;
            Point3[] model = new Point3[matches.size()];
            Point[] observation = new Point[matches.size()];
            for (int i = 0; i < matches.size(); i++) {
                var match = matches.get(i);
                model[i] = landmarks[match.queryIdx];
                observation[i] = current.rays()[match.trainIdx];
            }
            MatOfPoint3f p3 = scope.own(new MatOfPoint3f(model));
            MatOfPoint2f p2 = scope.own(new MatOfPoint2f(observation));
            Mat rotation = scope.own(new Mat());
            Mat translation = scope.own(new Mat());
            Mat inliers = scope.own(new Mat());
            boolean solved = Calib3d.solvePnPRansac(p3, p2, identity, noDistortion, rotation, translation,
                    false, 300, (float) (2.8 / left.focal()), 0.995, inliers, Calib3d.SOLVEPNP_EPNP);
            if (!solved || inliers.rows() < 8) return null;
            Mat basis = scope.own(new Mat());
            Calib3d.Rodrigues(rotation, basis);
            double[] r = new double[9], t = new double[3], axis = new double[3], p = new double[3];
            basis.get(0, 0, r);
            translation.get(0, 0, t);
            rotation.get(0, 0, axis);
            for (int i = 0; i < 3; i++) {
                p[i] = -(r[i] * t[0] + r[3 + i] * t[1] + r[6 + i] * t[2]);
                axis[i] = -axis[i];
                if (!Double.isFinite(p[i]) || !Double.isFinite(axis[i])) return null;
            }
            double[] background = null;
            if (backgroundOnly) {
                // Preserve the RANSAC consensus only. Do not retain images or native Mats.
                int[] indices = new int[inliers.rows()];
                inliers.get(0, 0, indices);
                background = new double[5 * indices.length];
                int at = 0;
                for (int i : indices) {
                    background[at++] = model[i].x;
                    background[at++] = model[i].y;
                    background[at++] = model[i].z;
                    background[at++] = observation[i].x;
                    background[at++] = observation[i].y;
                }
            }
            return new Pose(p, axis, inliers.rows(), background);
        }
    }

    private Features features(byte[] pixels, Camera camera) {
        Mat descriptors = new Mat();
        try (var scope = new Mats()) {
            Mat gray = scope.own(new Mat(Cv10KitReport.CAMERA_HEIGHT, Cv10KitReport.CAMERA_WIDTH, CvType.CV_8UC1));
            gray.put(0, 0, pixels);
            equalize.apply(gray, gray);
            var keypoints = scope.own(new org.opencv.core.MatOfKeyPoint());
            sift.detectAndCompute(gray, scope.own(new Mat()), keypoints, descriptors);
            var keys = keypoints.toArray();
            Point[] pixelsFound = new Point[keys.length];
            for (int i = 0; i < keys.length; i++) pixelsFound[i] = keys[i].pt;
            if (keys.length == 0) return new Features(pixelsFound, descriptors);
            MatOfPoint2f rays = scope.own(new MatOfPoint2f());
            Calib3d.fisheye_undistortPoints(scope.own(new MatOfPoint2f(pixelsFound)),
                    rays, camera.k(), camera.d());
            return new Features(rays.toArray(), descriptors);
        } catch (RuntimeException failure) {
            descriptors.release();
            throw failure;
        }
    }

    private List<org.opencv.core.DMatch> match(Mat query, Mat train, double ratio) {
        var candidates = new ArrayList<MatOfDMatch>();
        var selected = new ArrayList<org.opencv.core.DMatch>();
        if (query.empty() || train.rows() < 2) return selected;
        try {
            matcher.knnMatch(query, train, candidates, 2);
            for (var candidate : candidates) {
                var pair = candidate.toArray();
                if (pair.length == 2 && pair[0].distance < ratio * pair[1].distance) selected.add(pair[0]);
            }
        } finally {
            candidates.forEach(Mat::release);
        }
        return selected;
    }

    private double epipolarError(Point a, Point b) {
        double[] m = leftToRight;
        double x = m[0] * a.x + m[1] * a.y + m[2];
        double y = m[4] * a.x + m[5] * a.y + m[6];
        double z = m[8] * a.x + m[9] * a.y + m[10];
        double u = m[7] * z - m[11] * y;
        double v = m[11] * x - m[3] * z;
        double w = m[3] * y - m[7] * x;
        return Math.abs(u * b.x + v * b.y + w) / Math.hypot(u, v) * right.focal();
    }

    private static void verifyCamera(ByteBuffer data, int offset) throws IOException {
        // Parallax units report model 2; this kit reports model 1 for both fields.
        // The equidistant distortion coefficients used below are identical either way
        // (validated against stereo LED epipolar geometry on this hardware).
        int undistortion = data.getInt(offset + 0x60);
        int distortion = data.getInt(offset + 0x64);
        if ((undistortion != 1 && undistortion != 2) || (distortion != 1 && distortion != 2)) {
            throw new IOException("双目算法目前需要 CV10 的相机模型 2。");
        }
    }

    private static Camera readCamera(ByteBuffer data, int offset) {
        double fx = data.getDouble(offset + 0x40);
        Mat k = new Mat(3, 3, CvType.CV_64F);
        k.put(0, 0, fx, 0, data.getDouble(offset + 0x50),
                0, data.getDouble(offset + 0x48), data.getDouble(offset + 0x58), 0, 0, 1);
        Mat d = new Mat(4, 1, CvType.CV_64F);
        d.put(0, 0, data.getDouble(offset + 0x68), data.getDouble(offset + 0x70),
                data.getDouble(offset + 0x98), data.getDouble(offset + 0xa0));
        double[] transform = new double[12];
        for (int i = 0; i < transform.length; i++) transform[i] = data.getDouble(offset + 0xa8 + 8 * i);
        return new Camera(k, d, transform, fx);
    }

    private static double[] relativeTransform(double[] a, double[] b) {
        double[] relative = new double[12];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                relative[4 * i + j] = b[i] * a[j] + b[4 + i] * a[4 + j] + b[8 + i] * a[8 + j];
            }
            relative[4 * i + 3] = b[i] * (a[3] - b[3]) + b[4 + i] * (a[7] - b[7])
                    + b[8 + i] * (a[11] - b[11]);
        }
        return relative;
    }

    @Override
    public void close() {
        firstProjection.release();
        secondProjection.release();
        identity.release();
        noDistortion.release();
        if (referenceDescriptors != null) referenceDescriptors.release();
        left.close();
        right.close();
        sift.clear();
        matcher.clear();
        equalize.clear();
    }

    private static final class Mats implements AutoCloseable {
        private final List<Mat> mats = new ArrayList<>();

        <T extends Mat> T own(T mat) {
            mats.add(mat);
            return mat;
        }

        @Override
        public void close() { mats.forEach(Mat::release); }
    }
}
