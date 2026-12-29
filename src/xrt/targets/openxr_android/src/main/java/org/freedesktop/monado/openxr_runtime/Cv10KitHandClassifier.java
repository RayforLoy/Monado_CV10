// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * Vision-based LEFT/RIGHT hand classifier for the CV10 stereo locator.
 *
 * <p>The kit HID already partitions every report into a left half and a right half
 * ({@code HAND_STRIDE=0x24}), and that partition remains the authoritative handedness
 * source (IMU data always comes from it — this class never falls back to BLE, whose CF20
 * packets carry no handedness field). This classifier adds an INDEPENDENT visual opinion
 * from the AI-detected LED blobs in camera0/camera1, used to:
 *
 * <ul>
 *   <li>cross-check the HID partition (a persistent disagreement is logged as a wiring
 *       / mirror fault), and</li>
 *   <li>pick which calibrated LED rig (left or right) a blob cluster belongs to before
 *       the stereo PnP solve — avoiding the mirrored-association failure mode.</li>
 * </ul>
 *
 * <p>Design: the classification is model-driven. A {@link Model} scores a compact
 * {@link Feature} and returns P(right hand) in [0,1]. The default {@link GeometricModel}
 * needs no training asset: it fuses (a) which hand's calibrated LED rig reprojects the
 * observed blob cluster with the lower residual — a strong, geometry-based signal, and
 * (b) a weak screen-position prior. A real TFLite classifier can be injected via
 * {@link #setModel(Model)} without touching callers or tests. Everything here is pure Java
 * with no Android dependency so the JVM self-test can drive it directly.
 */
final class Cv10KitHandClassifier {
    enum Hand { LEFT, RIGHT, UNKNOWN }

    /** Compact, model-agnostic feature vector for one blob cluster. */
    static final class Feature {
        final float centroidU;      // mean blob x in camera0 pixels
        final float centroidV;      // mean blob y in camera0 pixels
        final float imageWidth;
        final float depthMeters;    // median triangulated depth (>0 when stereo). 0 = unknown
        final float leftRigRms;     // reprojection RMS (px) against left-hand LED rig
        final float rightRigRms;    // reprojection RMS (px) against right-hand LED rig
        final int   blobCount;

        Feature(float centroidU, float centroidV, float imageWidth, float depthMeters,
                float leftRigRms, float rightRigRms, int blobCount) {
            this.centroidU = centroidU;
            this.centroidV = centroidV;
            this.imageWidth = imageWidth;
            this.depthMeters = depthMeters;
            this.leftRigRms = leftRigRms;
            this.rightRigRms = rightRigRms;
            this.blobCount = blobCount;
        }
    }

    static final class Result {
        final Hand hand;
        final float confidence;     // |pRight-0.5|*2 in [0,1]
        final float pRight;
        final String reason;
        Result(Hand hand, float confidence, float pRight, String reason) {
            this.hand = hand;
            this.confidence = confidence;
            this.pRight = pRight;
            this.reason = reason;
        }
        @Override public String toString() {
            return hand + " pRight=" + String.format(java.util.Locale.ROOT, "%.3f", pRight)
                    + " conf=" + String.format(java.util.Locale.ROOT, "%.2f", confidence)
                    + " (" + reason + ")";
        }
    }

    /** Pluggable scorer. Returns P(right hand) in [0,1]; 0.5 means undecided. */
    interface Model {
        float scoreRight(Feature feature);
        String name();
    }

    /**
     * Default model: no training asset required.
     *
     * <p>Signal 1 (strong): relative rig reprojection residual. If the right rig fits the
     * cluster markedly better than the left rig, the blob is a right hand. The residual gap
     * is normalized by the sum so it is robust to absolute pixel scale and to overall blur.
     * Signal 2 (weak): a horizontal position prior — with a forward-looking head, the right
     * hand tends to occupy the right half of the image. It is deliberately down-weighted
     * because users cross their hands and yaw the head.
     */
    static final class GeometricModel implements Model {
        private final float rigWeight;
        private final float positionWeight;
        GeometricModel() { this(4.0f, 0.7f); }
        GeometricModel(float rigWeight, float positionWeight) {
            this.rigWeight = rigWeight;
            this.positionWeight = positionWeight;
        }
        @Override public float scoreRight(Feature f) {
            float eps = 1.0f;
            float rigGap = (f.leftRigRms - f.rightRigRms) /
                    (f.leftRigRms + f.rightRigRms + eps); // >0 => right rig fits better
            float position = f.imageWidth > 0
                    ? (f.centroidU - f.imageWidth * 0.5f) / (f.imageWidth * 0.5f)
                    : 0f; // >0 => right half of image
            float logit = rigWeight * rigGap + positionWeight * position;
            return sigmoid(logit);
        }
        @Override public String name() { return "geometric"; }
    }

    private static float sigmoid(float x) {
        if (x >= 0) {
            float e = (float) Math.exp(-x);
            return 1f / (1f + e);
        }
        float e = (float) Math.exp(x);
        return e / (1f + e);
    }

    private volatile Model model = new GeometricModel();
    private float decisionThreshold = 0.5f;

    void setModel(Model model) { if (model != null) this.model = model; }
    Model getModel() { return model; }
    void setDecisionThreshold(float threshold) {
        this.decisionThreshold = Math.max(0.05f, Math.min(0.95f, threshold));
    }

    /** Classify one compact feature. Never returns UNKNOWN except on invalid input. */
    Result classify(Feature feature) {
        if (feature == null || feature.blobCount < 3) {
            return new Result(Hand.UNKNOWN, 0f, 0.5f, "too-few-blobs");
        }
        float pRight = model.scoreRight(feature);
        if (!Float.isFinite(pRight)) {
            return new Result(Hand.UNKNOWN, 0f, 0.5f, "model-nonfinite");
        }
        Hand hand = pRight >= decisionThreshold ? Hand.RIGHT : Hand.LEFT;
        float confidence = Math.abs(pRight - 0.5f) * 2f;
        return new Result(hand, confidence, pRight, model.name());
    }

    /**
     * Helper: build a feature from raw blobs when the per-rig reprojection RMS values are
     * already known (computed by the caller via PnP against each rig). Kept separate so the
     * classifier core stays dependency-free and trivially testable.
     */
    static Feature feature(float centroidU, float centroidV, float imageWidth, float depthMeters,
                           float leftRigRms, float rightRigRms, int blobCount) {
        return new Feature(centroidU, centroidV, imageWidth, depthMeters,
                leftRigRms, rightRigRms, blobCount);
    }

    /** Split a list of scored clusters into left/right for downstream rig selection. */
    static final class Split {
        final List<Integer> left = new ArrayList<>();
        final List<Integer> right = new ArrayList<>();
        final List<Integer> unknown = new ArrayList<>();
    }

    Split split(List<Result> results) {
        Split split = new Split();
        for (int i = 0; i < results.size(); i++) {
            Hand hand = results.get(i).hand;
            if (hand == Hand.LEFT) split.left.add(i);
            else if (hand == Hand.RIGHT) split.right.add(i);
            else split.unknown.add(i);
        }
        return split;
    }
}
