// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import org.tensorflow.lite.Interpreter;

/**
 * Optional, DIAGNOSTIC-only LED-blob detector for the locator camera.
 *
 * <p>This class deliberately does NOT participate in hand pose. The stock libVR6Dof.so discards
 * its own AI detection result, and hand pose comes from BlobDetection + PnP. This detector only
 * answers one question that helps diagnosis: does the camera actually see any bright LED spots?
 * If it reports zero blobs while the controller is on, the problem is optical (LED not lit / not
 * in the camera's field of view / exposure), not pose solving. If it reports blobs but the hand is
 * still grey, the problem is downstream (IMU / PnP / HiAI-side filter).
 *
 * <p>Everything is best-effort: if TensorFlow Lite is unavailable, the model asset is missing, or
 * inference throws, the detector becomes a no-op and logging stops. Tracking never depends on it.
 *
 * <p>Input: one 640x480 Y8 camera plane (unsigned bytes), downscaled 4x by a 4x4 MAX pool to
 * 160x120 (max preserves small bright LEDs; average would wash them out), normalized to [0,1].
 * Output: 40x30 heatmap; 3x3 non-max suppression yields blob centers.
 *
 * <p>The v2 model fuses two scales internally (shallow stride-4 + deep stride-8 FPN, mirroring
 * the OEM SDmmm1 detector), but keeps the same 1x120x160x1 -> 1x30x40x1 tensor spec. The
 * post-processing below is unchanged single-heatmap 3x3 NMS.
 */
final class Cv10KitBlobDetector implements AutoCloseable {
    private static final String TAG = "CV10_BLOB_DETECT";
    private static final String ASSET = "cv10-kit-sdk/blob_detector.tflite";

    private static final int SRC_W = 640;
    private static final int SRC_H = 480;
    private static final int POOL = 4;
    private static final int IN_W = SRC_W / POOL; // 160
    private static final int IN_H = SRC_H / POOL; // 120
    private static final int OUT_W = 40;
    private static final int OUT_H = 30;

    static final class Blob {
        final float confidence;
        final int x; // heatmap cell x
        final int y; // heatmap cell y
        // Pixel-accurate centre after refining on the raw Y8 plane. The heatmap is only 40x30
        // cells (16 px each), which is too coarse for metric depth from a 30-60 px ring; the
        // raw-image centroid is what keeps the hand position stable.
        float ux, uy;

        Blob(float confidence, int x, int y) {
            this.confidence = confidence;
            this.x = x;
            this.y = y;
            this.ux = x * (SRC_W / OUT_W) + SRC_W / OUT_W / 2f;
            this.uy = y * (SRC_H / OUT_H) + SRC_H / OUT_H / 2f;
        }

        int sourceX() {
            return x * (SRC_W / OUT_W) + SRC_W / OUT_W / 2;
        }

        int sourceY() {
            return y * (SRC_H / OUT_H) + SRC_H / OUT_H / 2;
        }

        /** Refined pixel centre on the raw 640x480 plane. */
        float pixelX() {
            return ux;
        }

        float pixelY() {
            return uy;
        }
    }

    private Interpreter interpreter;
    // Model spec is 1x120x160x1 -> 1x30x40x1 (NHWC). TFLite's Java bindings require
    // both input and output buffers to match that rank; flat arrays fail CONV_2D with
    // "input->dims->size != 4" and Object[] wrappers fail DataType resolution.
    private final float[][][][] input = new float[1][IN_H][IN_W][1];
    private final float[][][][] output = new float[1][OUT_H][OUT_W][1];
    private final float[] heat = new float[OUT_H * OUT_W];
    private long framesRun;
    private long blobsSeen;
    private long lastLogNs;

    private Cv10KitBlobDetector() {}

    /** Returns null when detection cannot be set up; callers must treat null as "unavailable". */
    static Cv10KitBlobDetector create(Context context) {
        Cv10KitBlobDetector detector = new Cv10KitBlobDetector();
        try {
            // TFLite defaults to a single CPU thread. This detector runs on every camera frame
            // (~70 Hz), so spread its convolutions over several big cores instead of pinning
            // one core alongside the ALVR client's decoder/renderer.
            Interpreter.Options options = new Interpreter.Options();
            options.setNumThreads(4);
            detector.interpreter = new Interpreter(loadModel(context), options);
            return detector;
        } catch (Throwable failure) {
            Log.w(TAG, "blob detector unavailable: " + failure);
            detector.close();
            return null;
        }
    }

    private static MappedByteBuffer loadModel(Context context) throws IOException {
        try (InputStream in = context.getAssets().open(ASSET)) {
            java.io.File tmp = java.io.File.createTempFile("cv10_blob", ".tflite");
            tmp.deleteOnExit();
            try (FileChannel out = new java.io.FileOutputStream(tmp).getChannel()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(ByteBuffer.wrap(buf, 0, n));
            }
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "r")) {
                return raf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
            }
        }
    }

    boolean isAvailable() {
        return interpreter != null;
    }

    /**
     * Refines each coarse heatmap peak to a pixel-accurate centroid on the raw Y8 plane. The
     * model only reports 16 px cells; a controller ring at arm's length is 30-60 px across, so
     * using cell centres made the fitted ring radius (and therefore the depth) jump by tens of
     * percent. The LED is the brightest compact spot in a small window, so an intensity-weighted
     * centroid recovers its true centre.
     */
    static void refine(byte[] y8, List<Blob> blobs) {
        if (y8 == null || y8.length < SRC_W * SRC_H || blobs == null) return;
        final int half = 10;
        for (Blob b : blobs) {
            int cx = b.sourceX(), cy = b.sourceY();
            int x0 = Math.max(1, cx - half), x1 = Math.min(SRC_W - 2, cx + half);
            int y0 = Math.max(1, cy - half), y1 = Math.min(SRC_H - 2, cy + half);
            int max = 0;
            for (int y = y0; y <= y1; y++) {
                int row = y * SRC_W;
                for (int x = x0; x <= x1; x++) {
                    int v = y8[row + x] & 0xff;
                    if (v > max) max = v;
                }
            }
            if (max < 150) continue; // too dim to refine; keep the coarse centre
            int threshold = Math.max(150, max - 24);
            double sx = 0, sy = 0, sw = 0;
            for (int y = y0; y <= y1; y++) {
                int row = y * SRC_W;
                for (int x = x0; x <= x1; x++) {
                    int v = y8[row + x] & 0xff;
                    if (v < threshold) continue;
                    double w = v - threshold + 1;
                    sx += w * x;
                    sy += w * y;
                    sw += w;
                }
            }
            if (sw > 0) {
                b.ux = (float) (sx / sw);
                b.uy = (float) (sy / sw);
            }
        }
    }

    /**
     * Raw-pixel LED spot detector for the locator's short-exposure (LED) frames.
     *
     * <p>The 16 px heatmap cannot resolve individual controller LEDs at arm's length: four to
     * six LEDs land in one cell, so a real LED ring appears as only 3-5 blobs and the circle fit
     * (radius -> depth) is ill-conditioned. On the dark LED frames the raw plane contains each
     * LED as a compact saturated spot on an almost black background, so a local-maximum scan
     * recovers every visible LED at full resolution.
     *
     * <p>Only call this on dark frames (mean intensity below ~15). A bright room frame contains
     * many specular highlights, so the caller keeps using the heatmap model there.
     *
     * @param threshold raw grey level a spot must reach
     * @return LED spots with pixel-accurate centres, possibly empty
     */
    static List<Blob> detectSpots(byte[] y8, int threshold) {
        List<Blob> out = new ArrayList<>();
        if (y8 == null || y8.length < SRC_W * SRC_H) return out;
        final int radius = 3;       // 7x7 local maximum
        final int suppressSq = 100; // merge lobes of the same saturated LED (10 px)
        // x, y, peak value of accepted spots.
        List<float[]> peaks = new ArrayList<>();
        for (int y = radius; y < SRC_H - radius; y++) {
            int row = y * SRC_W;
            for (int x = radius; x < SRC_W - radius; x++) {
                int v = y8[row + x] & 0xff;
                if (v < threshold) continue;
                boolean peak = true;
                for (int dy = -radius; dy <= radius && peak; dy++) {
                    int base = row + dy * SRC_W;
                    for (int dx = -radius; dx <= radius; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        if ((y8[base + x + dx] & 0xff) > v) {
                            peak = false;
                            break;
                        }
                    }
                }
                if (!peak) continue;
                boolean merged = false;
                for (int i = 0; i < peaks.size(); i++) {
                    float[] p = peaks.get(i);
                    float dx = p[0] - x, dy = p[1] - y;
                    if (dx * dx + dy * dy < suppressSq) {
                        if (v > p[2]) {
                            p[0] = x;
                            p[1] = y;
                            p[2] = v;
                        }
                        merged = true;
                        break;
                    }
                }
                if (!merged) peaks.add(new float[] {x, y, v});
            }
        }
        for (float[] p : peaks) {
            int x = (int) p[0], y = (int) p[1];
            // Reject large saturated areas (lamps, paper, screens): a controller LED core is
            // only a few pixels across. Count the compact core above the threshold.
            int coreCount = 0;
            for (int dy = -2; dy <= 2; dy++) {
                int base = (y + dy) * SRC_W;
                for (int dx = -2; dx <= 2; dx++) {
                    if ((y8[base + x + dx] & 0xff) >= 240) coreCount++;
                }
            }
            if (coreCount > 40) continue;
            // Intensity-weighted centroid of the core: the LED bloom is symmetric, and the
            // raw-pixel centre is what keeps the ring radius (and depth) stable.
            double sx = 0, sy = 0, sw = 0;
            for (int dy = -2; dy <= 2; dy++) {
                int base = (y + dy) * SRC_W;
                for (int dx = -2; dx <= 2; dx++) {
                    int v = y8[base + x + dx] & 0xff;
                    if (v < threshold) continue;
                    double w = v - threshold + 1;
                    sx += w * (x + dx);
                    sy += w * (y + dy);
                    sw += w;
                }
            }
            if (sw <= 0) continue;
            Blob blob = new Blob(1f, Math.round((float) (sx / sw)) / (SRC_W / OUT_W),
                    Math.round((float) (sy / sw)) / (SRC_H / OUT_H));
            blob.ux = (float) (sx / sw);
            blob.uy = (float) (sy / sw);
            out.add(blob);
        }
        return out;
    }

    /**
     * Detect bright blobs in one camera plane. Best-effort; never throws.
     *
     * @param y8 unsigned grayscale plane, at least SRC_W*SRC_H bytes (640x480)
     * @param threshold confidence threshold in [0,1]
     * @return detected blobs (possibly empty), or null when unavailable/failed
     */
    synchronized List<Blob> detect(byte[] y8, float threshold) {
        if (interpreter == null || y8 == null || y8.length < SRC_W * SRC_H) return null;
        try {
            // 4x4 MAX pool + normalize. Reading as unsigned via & 0xff.
            for (int by = 0; by < IN_H; by++) {
                int row = by * POOL * SRC_W;
                for (int bx = 0; bx < IN_W; bx++) {
                    int col = bx * POOL;
                    int m = 0;
                    for (int dy = 0; dy < POOL; dy++) {
                        int base = row + dy * SRC_W + col;
                        for (int dx = 0; dx < POOL; dx++) {
                            int v = y8[base + dx] & 0xff;
                            if (v > m) m = v;
                        }
                    }
                    input[0][by][bx][0] = m / 255.0f;
                }
            }
            interpreter.run(input, output);
            framesRun++;
            for (int y = 0; y < OUT_H; y++) {
                for (int x = 0; x < OUT_W; x++) heat[y * OUT_W + x] = output[0][y][x][0];
            }
            List<Blob> peaks = nms(heat, threshold);
            blobsSeen += peaks.size();
            return peaks;
        } catch (Throwable failure) {
            Log.w(TAG, "inference failed: " + failure);
            return null;
        }
    }

    /** 3x3 non-max suppression on the heatmap. */
    private static List<Blob> nms(float[] heat, float threshold) {
        boolean[] isPeak = new boolean[heat.length];
        for (int y = 0; y < OUT_H; y++) {
            for (int x = 0; x < OUT_W; x++) {
                float v = heat[y * OUT_W + x];
                if (v < threshold) continue;
                boolean peak = true;
                for (int dy = -1; dy <= 1 && peak; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int ny = y + dy, nx = x + dx;
                        if (ny < 0 || ny >= OUT_H || nx < 0 || nx >= OUT_W) continue;
                        if (heat[ny * OUT_W + nx] > v) {
                            peak = false;
                            break;
                        }
                    }
                }
                isPeak[y * OUT_W + x] = peak;
            }
        }
        List<Blob> peaks = new ArrayList<>();
        for (int y = 0; y < OUT_H; y++) {
            for (int x = 0; x < OUT_W; x++) {
                int i = y * OUT_W + x;
                if (isPeak[i]) peaks.add(new Blob(heat[i], x, y));
            }
        }
        return peaks;
    }

    /** Periodic summary log; called by the tracking loop with the current frame index. */
    void maybeLog(long frameNumber, long nowNs) {
        if (lastLogNs == 0 || nowNs - lastLogNs > 2_000_000_000L) {
            lastLogNs = nowNs;
            Log.i(TAG, "frames=" + framesRun + " totalBlobs=" + blobsSeen
                    + " lastFrame=" + frameNumber + " (diagnostic only; not fed to pose)");
        }
    }

    @Override
    public void close() {
        if (interpreter != null) {
            try {
                interpreter.close();
            } catch (Throwable ignored) {
            }
            interpreter = null;
        }
    }
}
