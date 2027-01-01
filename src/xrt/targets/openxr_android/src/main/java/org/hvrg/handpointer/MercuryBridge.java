package org.hvrg.handpointer;

/**
 * JNI facade over the native Mercury hand pipeline (Gate 2 Step 2).
 *
 * Same output layout as {@link NativeBridge}, so Cv10HandTrackingService can
 * swap backends without changing its sample/driver contract. Selected through
 * the "hvrg_hand_backend" global setting (adb shell settings put global
 * hvrg_hand_backend mercury); default remains MediaPipe.
 */
public final class MercuryBridge {
    /** Must match hvrg::MercuryHandPipeline::kOutSize / OutIndex. */
    public static final int OUT_SIZE = NativeBridge.OUT_SIZE;

    static {
        System.loadLibrary("mercury_hand_jni");
    }

    /**
     * Creates a Mercury tracker from modelsDir (the two ONNX models) and the
     * CV10 locator calibration file. sidePinch enables the optional side-view
     * adaptive pinch gate (global setting hvrg_pinch_side). Returns 0 on failure.
     */
    public static native long nativeCreate(String modelsDir, String calibrationPath, boolean sidePinch);

    /**
     * Parses a CV10 locator calibration file and checks its stereo baseline.
     * Returns the baseline in metres (> 0) when valid, or a negative code:
     * -1 unreadable, -2 parse error, -3 implausible baseline.
     */
    public static native float nativeValidateCalibration(String calibrationPath);

    /**
     * Processes one raw 615,680-byte CV10 frame at timestampNs (System.nanoTime
     * domain). Returns 1 when a bright frame was processed, 0 when skipped
     * (dark frame), -1 on error.
     */
    public static native int nativeProcess(long handle, byte[] frame, float[] out, long timestampNs);

    public static native void nativeDestroy(long handle);

    private MercuryBridge() {
    }
}
