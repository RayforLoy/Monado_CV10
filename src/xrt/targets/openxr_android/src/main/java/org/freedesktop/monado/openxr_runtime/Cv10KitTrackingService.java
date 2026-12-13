// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraAccessException;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicReference;

/** User-started camera access for the runtime's optional locator tracking. */
public final class Cv10KitTrackingService extends Service
        implements Cv10KitCamera.Frames, Cv10KitV4l2.Frames {
    private static final String CHANNEL = "cv10_locator_tracking";
    static final String STOP = "cv10.locator.STOP";
    static final String EXTRA_HANDS = "cv10.locator.EXTRA_HANDS";
    private static final int NOTIFICATION = 610;
    private static final long STALE_NS = 250_000_000L;
    // Huawei VrPoseState::predictPose / PredictDisplayPose: extrapolate the tracked pose to the
    // photon (display) time. 15 ms sits between the sample-app 10 ms default and the 32 ms
    // camera-to-IMU skew measured in vrglass.xml, enough to cut the remaining visible lag.
    // The tracking loop processes camera frames (TFLite blob detection) inline with HID reads,
    // so a hand IMU sample is typically 50-90 ms old by the time its pose is published. The
    // gyro is accurate over that short window, so extrapolate rotation to close the gap — this
    // is what makes the pose feel as responsive as a 3DoF controller. 70 ms matches the measured
    // median age; longer would overshoot when the loop is idle and the sample is fresh.
    private static final long PREDICT_NS = 70_000_000L;
    // Measured CV10_TIME_DIAG capture-to-solve is ~86 ms. Optical fixes are now timestamped at
    // the camera frame, so the translation must be extrapolated by that whole age to reach the
    // display time. Rotation stays at 15 ms: gyro prediction over 86 ms would over-shoot.
    private static final long PREDICT_POS_NS = 80_000_000L;
    private static final long INPUT_TIMEOUT_NS = 5_000_000_000L;
    // Gravity-compensated linear-acceleration floor (m/s^2) fed to the hand VIO filter. The
    // stationary attitude-error floor measures ~0.1-0.2, real hand translation 0.6-4, so 0.30
    // keeps the filter still when the hand rests without discarding lateral movement. Live-tunable
    // with "setprop debug.cv10.accel_floor <m/s^2>".
    private static final float ACCEL_RESIDUAL_FLOOR = 0.30f;
    private static volatile float accelResidualFloor = ACCEL_RESIDUAL_FLOOR;
    // A VIO filter that only ever receives a forced-zero acceleration and no optical fixes holds
    // its position exactly, yet still publishes a "fresh" pose every HID sample — so freshness
    // cannot distinguish "the hand is moving" from "the filter is frozen". Measure the actual
    // displacement over this window instead; below VIO_MOVE_MIN the arm model is re-enabled so
    // the hand still responds to being moved.
    private static final long VIO_MOVE_WINDOW_NS = 300_000_000L;
    private static final float VIO_MOVE_MIN = 0.015f;
    private static final long VIO_MOVE_HOLD_NS = 400_000_000L;
    // How long an optical fix (LED ring / PnP / stereo solve) counts as a live translation
    // source. While it is this fresh the published position is exactly the optical position and
    // the arm-model delta is dropped (rotating the wrist must not swing a wrist that optics
    // already placed). Once it ages out, the arm delta is re-enabled and — because every
    // accepted fix re-latches the arm zero — it starts from 0 at that optical position instead
    // of jumping by an already-saturated offset.
    private static final long OPTICAL_FRESH_NS = 150_000_000L;
    // Snapshot of the VIO filter state at the moment of the last accepted optical fix. The
    // published position is the OPTICAL truth plus (current VIO position - this snapshot),
    // bounded to VIO_INCREMENT_LIMIT. Only the filter's displacement since that fix is trusted:
    // this kit's accelerometer double-integrates to ~1 m of error within a second (measured:
    // published x walked 0.36 -> 1.40 m while the decoded optical point stayed at (-0.05,0.13)
    // and the pose then tripped the runaway reset), so the filter's ABSOLUTE position must never
    // reach the pose. Inside a 150 ms window the same integration error is a few millimetres,
    // which is exactly the interpolation the 15 fps optical track needs.
    private static volatile float[] vioFixSnapLeft, vioFixSnapRight;
    private static final float VIO_INCREMENT_LIMIT = 0.25f;
    // Final published-position stage. Below PUBLISH_FREE_JUMP the frame-to-frame change is real
    // hand travel and is followed 1:1 (up to the 30 ms noise filter). Above it the pose is
    // assumed to be a source switch and is rate-limited to PUBLISH_MAX_SPEED so it cannot
    // teleport.
    private static final double PUBLISH_FREE_JUMP = 0.08;
    // 1.2 m/s: the fastest a hand is expected to travel. Anything faster is a source artefact and
    // is spread out instead of being allowed through in one frame.
    private static final double PUBLISH_MAX_SPEED = 1.2;
    // Ring-track displacement integrated per hand. PnP solves almost never succeed on this kit
    // (measured: 7 runaway diagnostics but ~6 +OPTICAL frames in 140 s), so the ONLY real
    // translation signal available at 15-45 fps is OpticalTrack.position() — the ring centre in
    // the camera frame. Its absolute value lives in a different frame than the grip anchor, but
    // its DISPLACEMENT does not: a rigid camera on the head turns a displacement into the same
    // world displacement up to rotation. Integrating that displacement onto a fixed grip anchor
    // therefore adds true left/right, up/down and forward/back response with no calibration
    // constant, and cannot drift (it is bounded by TRACK_OFF_LIMIT).
    private static final long TRACK_ACC_GAP_NS = 1_200_000_000L;
    // A single-frame ring displacement larger than this is a re-acquisition jump (the circle fit
    // landed on another blob cluster), not hand travel: 0.10 m per camera frame would be 4 m/s.
    private static final float TRACK_ACC_MAX_STEP = 0.10f;
    // Total travel the ring may contribute around the grip anchor. A hand held out stays within
    // this box; anything beyond is accumulated error and is clamped.
    private static final float TRACK_OFF_LIMIT = 0.60f;
    // Real PnP fixes are rare but absolute: they re-centre the anchor so the integrated ring
    // offset cannot wander off the physical grip. Each fix moves the anchor by this fraction of
    // the error, capped per fix, so a bad solve can never teleport the hand.
    private static final float ANCHOR_FIX_GAIN = 0.5f;
    private static final float ANCHOR_FIX_MAX_STEP = 0.25f;
    // The controller used to be completely unbounded relative to the head: a wrong stereo
    // depth or a run of PnP fixes with a bad scale walked the grip anchor metres away, and the
    // controller ended up outside any physically reachable envelope. Keep it inside a sphere
    // around the head, measured in the grip-relative frame (head travel only), so walking
    // around still works. A resting hand already sits ~0.54 m from the eyes and a fully
    // extended arm reaches ~0.7 m, so 0.60 soft / 0.75 hard leaves normal motion untouched.
    private static final float ARM_REACH_SOFT = 0.60f;
    private static final float ARM_REACH_HARD = 0.75f;
    private static final float ARM_REACH_PULL = 0.25f;

    private static volatile Thread trackingWorker;
    // Set when the stock optical hand tracker itself cannot start on this device. sixDofCapable()
    // then reports false so the runtime falls back to the USB-IMU 3DoF path. A stock SLAM module
    // that cannot create a session does not set this: the hands are tracked without head SLAM,
    // fed with the locator's own IMU orientation as the head pose.
    private static volatile boolean handsUnavailable;
    private static volatile String status = "OpenXR locator tracking is stopped.";
    private static volatile TimedPose latest;
    private static volatile ParallaxRuntimePose parallaxPoseShared;
    private static volatile boolean trackingHands;
    private static volatile HandInput leftInput, rightInput;
    private static volatile TimedPose leftPose, rightPose;
    // Software-PnP pose (second-level fallback, below a valid SDK pose but above the fixed grip).
    private static volatile TimedPose pnpLeftPose, pnpRightPose;
    // Per-hand IMU orientation. The stock SDK is skipped on non-NPU hosts (no_stock_sdk=1),
    // so without these the kit grips would share one fixed head-anchored rotation. Each hand's
    // own acc/gyro (from its half of the kit HID report) is integrated independently, giving the
    // left and right controllers their own live orientation with no camera, NPU or BLE required.
    private static final RigOrientation leftHandImu = new RigOrientation();
    private static final RigOrientation rightHandImu = new RigOrientation();
    private static volatile long leftImuNs, rightImuNs;
    // Calibration data needed by the software PnP, captured once the kit is opened.
    private static volatile double[][] leftLedRig, rightLedRig;
    private static volatile Cv10KitPnp.Intrinsics pnpIntrinsics;
    // OEM per-device IMU calibration (same fields the PC XML carries), captured from HID once
    // the kit is opened and applied to the Java Mahony path. One per rig: head (locator) and
    // each hand. Null until calibration is parsed; null => raw pass-through.
    private static volatile Cv10KitCalibration.ImuCalibration headImuCal;
    // Debug-only pose replay: debug.cv10.inject=<csv> feeds a recorded 6DoF trajectory into
    // readHand() so the OpenXR hand path and 3D launcher can be exercised without physical
    // controllers. The CSV is "# t_ms rx ry rz lx ly lz" (metres, world/head frame).
    private static volatile boolean injectChecked;
    private static volatile float[][] injectSamples;
    private static volatile long[] injectTimesNs;
    private static volatile long injectStartNs;
    private static long lastInjectLogNs;
    // Camera1's own intrinsics for stereo triangulation; both CV10 modules are not guaranteed
    // to share a focal length, and ring depth is sensitive to a 1 % focal error.
    private static volatile Cv10KitPnp.Intrinsics pnpIntrinsics1;
    // Camera0 -> locator/head body transform from the per-unit Tbc. Without it, a camera-frame
    // hand position was published as if the camera looked down the head's forward axis.
    private static volatile double[] cameraToBodyQ, cameraToBodyT;
    // Body -> head/OpenXR axes. The locator IMU is mounted sideways (body +X points down and
    // +Y points right), so treating body XYZ as head XYZ rotated every hand by ~90 deg.
    private static volatile double[][] bodyToHeadR;
    // Stereo geometry (camera1 relative to camera0) from the two cameras' Tbc. Enables genuine
    // stereo depth for hand translation instead of the monocular scale guess.
    private static volatile Cv10KitStereoPnp.RelativePose stereoRel;
    private static long lastStereoDiagNs;
    // Lightweight VIO fusion: per-hand IMU high-rate prediction corrected by low-rate optical
    // (P3P/stereo) position updates. Replaces the old hard "PnP position + IMU rotation" splice.
    private static final Cv10KitVioFusion leftVio = new Cv10KitVioFusion();
    private static final Cv10KitVioFusion rightVio = new Cv10KitVioFusion();
    private static volatile TimedPose vioLeftPose, vioRightPose;
    // Anti-drift optical anchoring: rotate each camera-frame hand fix by the head pose at the
    // CAMERA EXPOSURE time (not "now") into a relative world frame, never adding SLAM's drifting
    // head position. Stops the controller sliding once visual SLAM kicks in (see
    // Cv10KitOpticalAnchor and tools/pnp-selftest/OpticalDriftSelfTest.java).
    private static final Cv10KitOpticalAnchor leftOpticalAnchor = new Cv10KitOpticalAnchor();
    private static final Cv10KitOpticalAnchor rightOpticalAnchor = new Cv10KitOpticalAnchor();
    // Orientation-only arm geometry (port of the native CF20 arm model): derives a stable wrist
    // position from head + hand rotation, with no optical input and no IMU double integration.
    // cv10.use_arm_model=0 restores the raw VIO/PnP translation.
    private static final Cv10KitArmModel leftArm = new Cv10KitArmModel();
    private static final Cv10KitArmModel rightArm = new Cv10KitArmModel();
    // World-space grip anchor, captured ONCE per session. syntheticGripPose() is head-locked
    // (it rotates the grip offset by the current head orientation), so calling it every frame
    // made the controllers follow head yaw instead of staying put in the world. Latch it.
    private static volatile float[] gripAnchorLeft, gripAnchorRight;
    // True once an untracked hand's anchor was placed from the OTHER hand's optical position.
    // The fixed +/-0.20,-0.22,-0.45 grip put an untracked hand 27 cm behind a tracked one
    // (measured z=-0.406 vs -0.139), which the user sees as one controller floating away.
    private static boolean leftAnchorFromOther, rightAnchorFromOther;
    // First arm-model wrist per hand. The arm geometry starts from each hand's live IMU pose,
    // so left/right wrists would otherwise begin at different heights. Capture that first
    // posture and place both hands at a symmetric, visible grip afterwards.
    private static volatile float[] armWristZeroLeft, armWristZeroRight;
    private static long armWristZeroAtNsLeft, armWristZeroAtNsRight;
    // Last time each arm zero was eased toward the current wrist. Re-centering the zero while
    // the hand rests keeps the published pose from parking at a startup-posture offset.
    private static long armZeroEaseNsLeft, armZeroEaseNsRight;
    // Set when an optical fix is accepted: the next arm-model frame re-latches its zero onto the
    // current wrist, so the arm displacement it adds starts from exactly 0 at the optical
    // position. Without this the arm delta was measured against a zero latched minutes earlier,
    // so the moment the ring dropped out the published pose jumped by the full clamp (up to
    // 6 cm per axis, ~10 cm total) — the "it suddenly leaps away" report.
    private static volatile boolean armZeroResetPendingLeft, armZeroResetPendingRight;
    // Fast, lightly smoothed optical translation. The VIO filter is deliberately conservative
    // and adds visible lag; for the arm-model wrist we use the raw optical solve directly with
    // only a 50 ms low-pass, which keeps motion responsive without letting noise jump.
    private static volatile float[] smoothedDeltaLeft, smoothedDeltaRight;
    private static long smoothedDeltaAtNsLeft, smoothedDeltaAtNsRight;
    // Arm-model wrist delta is derived from the hand IMU quaternion. Fast controller rotation
    // makes the arm geometry swing ±0.8 m in one frame and the hard clamp saturates, so the
    // wrist teleports. Low-pass it (150 ms) before adding to the world base.
    private static volatile float[] smoothedArmLeft, smoothedArmRight;
    private static long smoothedArmAtNsLeft, smoothedArmAtNsRight;
    // Last optical position per hand, used as the world anchor while the ring is briefly out of
    // view. Without it the published pose snapped back to the head-anchored grip (about 25 cm
    // away) whenever a fix expired, which the user saw as the controller flickering between two
    // places.
    private static volatile float[] opticalBaseLeft, opticalBaseRight;
    private static long opticalBaseAtNsLeft, opticalBaseAtNsRight;
    // Head position at the moment the first hand pose was produced. Every hand position is
    // expressed RELATIVE to this point. Before this reference existed the PnP path published
    // `head absolute position + camera point`, and with no visual SLAM the native fallback head
    // sits at a ~1.08 m eye height, so a hand solved by PnP landed at y=+0.86 while the optical
    // track (grip-relative metres) put the other hand at y=-0.12. A hand that switched between
    // the two sources jumped ~1 m vertically and then stayed there — the "controller hangs in
    // the air and will not move" report. Deltas keep headset travel (the hand follows the user
    // walking) without injecting the absolute eye height.
    private static volatile float headRefX, headRefY, headRefZ;
    private static volatile boolean headRefSet;
    // Reference sample of the fused VIO position, refreshed every VIO_MOVE_WINDOW_NS, so the
    // published-pose path can tell a filter that is really translating from one that is frozen
    // on a forced-zero acceleration (see VIO_MOVE_MIN).
    private static volatile float[] vioMoveRefLeft, vioMoveRefRight;
    // Last ACCEPTED raw optical position per hand (not the published one). The deadband must
    // compare against this so slow hand travel can accumulate past the gate; see the optical
    // branch in readHand().
    private static volatile float[] lastRawOpticalLeft, lastRawOpticalRight;
    private static long vioMoveRefAtNsLeft, vioMoveRefAtNsRight;
    private static long vioMoveAtNsLeft, vioMoveAtNsRight;
    // Final position low-pass shared by the optical and fallback paths, so switching anchors is a
    // short glide instead of a teleport.
    private static volatile float[] publishedPosLeft, publishedPosRight;
    private static long publishedPosAtNsLeft, publishedPosAtNsRight;
    // Ring displacement integrated since the last accepted ring sample (see trackOffset()).
    private static volatile float[] trackOffLeft, trackOffRight;
    private static volatile float[] trackLastLeft, trackLastRight;
    private static long trackLastNsLeft, trackLastNsRight;
    // Pixel-space owner of the single visible ring. Both controllers are usually powered, but
    // the camera often fits only ONE ring per frame (the other handle is edge-on or its LEDs
    // are blinking). The old nearest-track rule handed that ring to each hand on alternating
    // frames, so both published positions chased the same moving spot and the user saw drift on
    // both controllers. A real ring moves smoothly in the image, so the last owned pixel centre
    // identifies which controller it is; the world position (depth) is too noisy for this.
    private static int ringOwner = -1;  // 0 = left, 1 = right, -1 = unassigned
    private static float ringOwnerU, ringOwnerV;
    private static long ringOwnerNs;
    /** The glasses re-enumerate USB when the controllers power on/off; reopen instead of dying. */
    private static final int USB_RETRY_MAX = 5;
    private static final long USB_RETRY_DELAY_MS = 1200L;
    private static volatile boolean trackingRetry;
    private static volatile int usbRetryCount;
    // Last time the VIO base was eased back toward the grip anchor while the hand was at rest.
    private static long lastHomeEaseNsLeft, lastHomeEaseNsRight;
    // Latest PnP quality per hand. Low-quality solves (often false blobs from screen
    // reflections) must not drag the wrist translation away from the last good fix.
    private static volatile float lastOpticalQualityLeft, lastOpticalQualityRight;
    // Finite-difference velocity from successive optical fixes (slow-translation fix C). The
    // Kalman position gain is deliberately low, so we also feed the measured hand velocity into
    // the VIO velocity state; otherwise a constant-speed hand (~0 accel) reads as stationary and
    // ZUPT damps its velocity, leaving the controller hundreds of ms behind. Stored in the SAME
    // clock as fuseHandOptical's nowNs (camera exposure time) so dt is well defined.
    private static volatile float[] lastOpticalTargetLeft, lastOpticalTargetRight;
    private static long lastOpticalTargetNsLeft, lastOpticalTargetNsRight;
    private static long lastPosDiagNs;
    private static long lastDepthDiagNs;
    private static long lastArmBaseLogNs;
    private static long lastImuAccelDiagNsL, lastImuAccelDiagNsR;
    private static long lastAccelRawDiagNs;
    private static long lastUpdateHandDiagL, lastUpdateHandDiagR;
    private static long lastWorldAccelDiagNs;
    private static long lastMagDiagNs;
    private static long lastTimeDiagNs;
    private static long lastGyroDiagNs;
    private static long lastHandSeenNsLeft, lastHandSeenNsRight;
    // Huawei VrControllerManager::SetHelmetPoseOffset -> Controller::getRotationOffset:
    // the headset's yaw change is fed back into the controller orientation so the controller
    // stays aligned with the re-centred world. The CF20 path already does this with values[8];
    // the kit path had yaw forced to 0, which makes kit controllers drift away from reality.
    private static float lastHeadYaw = Float.NaN;
    private static volatile float kitYawOffsetLeft, kitYawOffsetRight;
    // HID calibration gives IMU -> physical handle rotation. The raw IMU frame is rotated
    // ~131 deg (left) / 180 deg (right) from the handle, so its forward axis does not point
    // where the trigger does. Apply this quaternion to every hand orientation we publish.
    // The kit's raw IMU orientation already pointed the trigger forward in practice. The
    // vrglass.xml IMU->LED extrinsic (131 deg / 180 deg) is a PnP rig transform, not an aim
    // correction, and applying it broke the forward direction. Keep identity unless a real
    // HID calibration is available.
    private static volatile float[] leftImuToHandle = new float[] {0f, 0f, 0f, 1f};
    private static volatile float[] rightImuToHandle = new float[] {0f, 0f, 0f, 1f};
    // OEM per-hand IMU->handle rotations from the Huawei PC assistant's vrglass-handler.xml
    // (extrinsicThi). More authoritative than the HID imuToHandle field.
    private static final float[] LEFT_OEM_THI = {0.001290412318f, -0.9120455477f,
            -0.002399960269f, -0.4100798629f};
    private static final float[] RIGHT_OEM_THI = {0.9043901153f, -0.004242637503f,
            0.4266808416f, -0.001994676038f};
    // Each hand IMU keeps its own power-on yaw reference, unrelated to the world the runtime
    // publishes (that world is defined by the head IMU). Publishing it unaligned left the model
    // pointing to an arbitrary direction - often backwards - and, because the arm model derives
    // the wrist from this orientation, could park the hand behind the view. Latch the yaw that
    // puts the hand's forward axis on the head's forward when the hand first has a valid pose,
    // the same recenter a 3DoF controller applies at startup.
    private static float leftHandYawAlign, rightHandYawAlign;
    private static boolean leftHandYawAligned, rightHandYawAligned;
    // Manual recenter: a new debug.cv10.recenter epoch rotates each hand's published yaw so
    // it points along the current head forward. Used when the 6-axis IMUs drift in yaw.
    private static float leftRecenterYaw, rightRecenterYaw;
    private static long lastRecenterEpoch;
    // Highest trigger/grip samples seen per hand. The HID's full-press range is undocumented
    // (kit-6dof-protocol.md marks it as unsampled), so normalize against the largest value
    // observed. Start at the measured full scale instead of zero: the raw field is a small
    // short (0..4) scaled by 25, so a rising peak from 0 made the first touch read as a full
    // press. 100 = 4 raw steps, the value every full pull reaches in the device captures.
    private static final float KIT_ANALOG_FULL_SCALE = 100f;
    private static volatile float leftTriggerPeak = KIT_ANALOG_FULL_SCALE, rightTriggerPeak = KIT_ANALOG_FULL_SCALE;
    private static volatile float leftGripPeak = KIT_ANALOG_FULL_SCALE, rightGripPeak = KIT_ANALOG_FULL_SCALE;
    // Raw HID units (25 * signed sample). The device captures show trigger/grip only ever take
    // 0..4 raw steps (= 0..100) and that the old 100/500 deadzones sat at or above the whole
    // range, so trigger and squeeze were permanently 0 over USB -- ALVR saw no pull at all.
    // The value must therefore be scaled to the real 0..100 span:
    //   trigger: one raw step of deadzone drops the 0/1 resting jitter but keeps the travel.
    //   grip:    raw 3 is the resting grip of a hand merely holding the handle (motion4 holds
    //            it at 3 for the whole capture); raw 4 is the real squeeze. Threshold above 3
    //            so a held controller does not read as squeezed, at the cost of the 1..3 steps
    //            which are only ever seen mid-squeeze and still reach 4 at the end.
    // The trigger full-press direction is not documented; kitAnalog() uses the magnitude.
    private static final float KIT_TRIGGER_DEADZONE = 25f;
    private static final float KIT_GRIP_DEADZONE = 75f;
    private static long lastKitInputLogNs;
    // Full-pose calibration: the first valid pose of each hand (captured after the gravity and
    // yaw alignment) defines the standard orientation the render model is drawn in — pointing
    // forward, upright. Storing its inverse makes the published pose identity at that moment and
    // preserves every relative rotation afterwards, so the model matches the controller the user
    // is actually holding when the session starts.
    private static float[] leftHandZeroInv, rightHandZeroInv;
    private static boolean leftHandZeroed, rightHandZeroed;
    // Rest attitude latched by the explicit hand calibration (debug.cv10.hand_calibrate=1).
    // Published orientations are expressed relative to this pose, so a handle lying flat is
    // rendered flat no matter how its IMU is mounted.
    private static volatile float[] leftHandRestCal, rightHandRestCal;
    // The native device only starts forwarding the rendered head orientation once the session
    // runs; latching the yaw alignment before that used an identity head and did nothing.
    private static volatile long lastHeadQuatNs;
    // Arrival time of the newest locator camera frame. When the camera is closed/stopped the
    // arm-model fallback must not keep using a stale close-range optical base.
    private static volatile long lastCameraFrameNs;
    private static long lastArmDiagNs;
    private static boolean leftHandClockBroken, rightHandClockBroken;
    // Vision-based left/right classification of AI-detected LED clusters. Independent visual
    // opinion that cross-checks the authoritative HID hand partition (never a BLE fallback).
    private static final Cv10KitHandClassifier handClassifier = new Cv10KitHandClassifier();
    private static long lastClassifyDiagNs;

    // ---- Absolute optical hand tracking (camera -> head -> world) --------------------
    // The previous path only used optical motion RELATIVE to a latched zero, solved both hands
    // from the same blob set, and mounted the result on a synthetic grip, so the absolute hand
    // position (where the controller really is) never reached OpenXR and left/right shared one
    // measurement. Each hand now owns one LED-ring cluster, gets a metric position from the
    // ring geometry, and is placed absolutely in the frame the runtime publishes the head in.
    private static final OpticalTrack leftOptical = new OpticalTrack();
    private static final OpticalTrack rightOptical = new OpticalTrack();
    private static final StaticMask staticMask = new StaticMask();
    private static volatile Tunables tune = new Tunables();
    private static long lastTuneNs;
    private static long lastOpticalDiagNs;
    private static long lastEllipseDiagNs;
    private static long lastRingDiagNs;
    private static long lastAssignDiagNs;
    private static long lastBlobCapDiagNs;
    private static long lastStereoDepthDiagNs;

    /** First sighting of a ring for a hand that is not tracking yet; needs one repeat to acquire. */
    private static final class PendingFix {
        boolean valid;
        float x, y, z;
        long atNs;
    }
    private static final PendingFix pendingLeftFix = new PendingFix();
    private static final PendingFix pendingRightFix = new PendingFix();
    // Head orientation history pushed by the native device: the very relation the app is
    // rendered with. Camera-frame measurements are rotated into world space with the entry
    // nearest to their exposure time.
    private static final int HEAD_HISTORY = 64;
    private static final long[] headTimeNs = new long[HEAD_HISTORY];
    private static final float[] headQuat = new float[4 * HEAD_HISTORY];
    private static volatile int headHistoryNext;
    // Blob heatmap is 40x30 cells of 16 px.
    private static final int CELL_W = 40, CELL_H = 30;
    // LED-ring cells are linked when they are at most this far apart (in cells). The heatmap is
    // 16 px/cell; a single ring's dots can be 3-4 cells apart at close range, while two separate
    // rings that merge are rejected by the circle-fit residual in ringFix().
    private static final float LINK_CELLS = 4.0f;
    // Two 16-LED rings fit within this budget. Above it the frame is room lighting noise,
    // and the exhaustive circle RANSAC would block the tracking worker (O(n^3)).
    private static final int MAX_SPOT_BLOBS = 56;

    /** Runtime-tunable parameters, reloaded every second from the debug.cv10.* properties. */
    private static final class Tunables {
        boolean absolute = true;   // debug.cv10.absolute=0 restores the old relative path
        // The locator image is upright: text on the desk and monitor reads normally in the raw
        // Y8 dumps. The old 180 default mirrored the optical position left/right and up/down,
        // which also swapped the hands and made the controllers flicker between mirrored spots.
        int camRoll = 0;           // image rotation against the head frame
        float minConf = 0.8f;      // LED cells below this confidence are ignored
        // Controller LED ring radius in metres, from the factory 16-LED rig in
        // vrglass-handler.xml (mean radius 0.0485 m about the rig centroid). The old 0.087 was
        // back-solved from an assumed 30 cm hand distance, so every monocular depth was ~1.8x
        // too far. The PnP solve over the same rig and the stereo triangulation both put the
        // ring at ~0.6x the old depth, which confirms the factory scale. Override with
        // debug.cv10.ring_radius when a different kit/controller is used.
        float ringRadius = 0.049f;
        // The locator only exposes the LEDs on some short-exposure frames, and a tilted ring
        // often fits on one frame in three or less, so a fix gap of several seconds is normal.
        // 400 ms dropped the published optical pose between fixes and parked the controller on
        // the arm model. The arm model's wrist swing then glided the controller back and forth
        // every time the ring returned ("it always floats"), so hold the last true optical
        // position for 3 s instead.
        int holdMs = 3000;         // keep the last optical fix this long before 3DoF fallback
        float depthScale = 1.0f;   // manual correction of the ring-size depth
        // Number of initial fixes whose median seeds the frozen monocular depth, and the gap
        // after which a fix is a re-acquisition (and reseeds). Both are tuned offline by
        // tools/cv10-capture/autotune.py from real captures.
        int depthWindow = 5;
        int trackGapMs = 1000;
        // Stereo depth is on: camera1's disparity gives the real distance instead of the
        // partial-arc ring-size guess. Per-ring LED matching is tried first (does not need a
        // camera1 ring fit), then ring-centre triangulation, then a raw-cloud solve when
        // camera0 has no ring fit. All paths are gated by shape RMS and a wide mono-depth band.
        // debug.cv10.stereo_depth=0 restores the old monocular lock.
        boolean stereoDepth = true;
        // debug.cv10.hand_calibrate=1 latches the current (flat) attitude as the hand rest pose.
        boolean handCalibrate = false;
        // Extra pitch (degrees) applied after the rest calibration, per hand. The two IMUs are
        // mounted mirror-image (their accelerometer X signs are opposite on a flat desk), so a
        // single shared angle cannot make both meshes lie flat.
        float handCalPitch = 0f;
        // Tuned on device 2026-12-06: left pitch 0 / roll -90 / yaw 0;
        // right pitch -1 / roll -145 / yaw 0 on top of the inverse factory extrinsic.
        float handCalPitchLeft = 0f;
        float handCalPitchRight = -1f;
        // Model-space roll offset (about the handle's forward axis). Corrects an IMU axis
        // mapping where a physical pitch is rendered as yaw.
        float handCalRoll = 0f;
        float handCalRollLeft = -90f;
        float handCalRollRight = -145f;
        // Model-space yaw offset (about the handle's own up axis). Used to correct an axis
        // mapping that is still rotated 90 deg after the extrinsic.
        float handCalYaw = 0f;
        float handCalYawLeft = 0f;
        float handCalYawRight = 0f;
        // Debug-only per-hand display offsets in the published head/world frame (metres).
        // Used by tools/cv10-tune to place the rendered controller interactively.
        float posXLeft = 0f, posYLeft = 0f, posZLeft = 0f;
        float posXRight = 0f, posYRight = 0f, posZRight = 0f;
        // Debug: park the hands at the fixed head-locked arm anchor, ignoring optical position.
        // OFF by default: controllers are TRUE 6DoF (optical translation follows the real hand)
        // and stay drift-free via Cv10KitOpticalAnchor (exposure-time pose, no SLAM position).
        // Set debug.cv10.lock_position=1 to force the head-locked 3DoF-style fallback (e.g. while
        // tuning orientation, or if a device has no usable optical fix at all).
        boolean lockPosition = false;
        // Debug.cv10.recenter epoch (milliseconds). A new value re-aligns both hand yaws.
        long recenterEpoch = 0;
        // Factory per-hand IMU->handle extrinsic. The raw hand IMU axes are not the handle
        // axes; applying the calibrated extrinsic is the principled fix for a pitch->yaw axis
        // swap. 1 = apply as calibrated, 2 = apply its inverse (the right-hand calibration
        // looked ~180 deg about X when used directly). Verified on device: mode 2 is correct.
        boolean useImuExtrinsic = true;
        boolean imuExtrinsicInverse = true;
        // 0 = HID imuToHandle, 1 = OEM extrinsicThi, 2 = its inverse. Lets the device confirm
        // which direction matches the SteamVR controller model.
        int oemExtrinsic = 0;
        // Diagnostic log period for CV10_HAND_POSE / CV10_OPTICAL. The phone default is the
        // usual 2 s; unattended debugging sets 100-200 ms so drift_check.py has enough samples
        // to measure a resting controller without a human watching the lenses.
        int poseLogMs = 2000;
        // Mahony accelerometer gain (1/s) for the tilt (pitch/roll) correction. The old code
        // used 2*dt, i.e. 0.002 at 1 kHz — three orders of magnitude below the usual 0.5..2 —
        // so pitch and roll were pure gyro integration. Measured at rest: 24 deg of roll and
        // 6 deg of pitch in 45 s, monotonic. tune with debug.cv10.tilt_kp (0 disables).
        float tiltKp = 1.2f;
        // Weaker gain while the hand is moving: the accelerometer cannot separate gravity from
        // the hand's own linear acceleration, and feeding that in tilts the attitude.
        float tiltKpMoving = 0.30f;
        // +1 applies the correction about (vEst x vMeas); -1 flips it. Kept adjustable because
        // the sign depends on the quaternion multiplication order used below.
        int tiltSign = 1;
        // Self-calibrating geomagnetic yaw fusion (OEM ComplementaryFilter::GpeAhrs equivalent).
        // ON by default: the OEM PC stack always fuses the compass to kill the ~18 deg/min
        // gyro-only yaw drift, so the handheld runtime does the same. Set debug.cv10.mag_yaw=0
        // to disable; flip debug.cv10.mag_yaw_sign if the device convention is reversed.
        boolean magYawFusion = true;
        // Yaw correction sign (+1/-1) and gains, tunable on device without a rebuild — the yaw
        // sign depends on the quaternion convention just like tiltSign.
        float magYawSign = -1f;
        float magYawStillRad = 0.05f;   // gyro magnitude below which correction is trusted
        float magYawMaxRate = 0.25f;    // cap on correction rate (rad/s)
        int magYawWarmup = 600;         // samples before hard/soft-iron estimate is usable
        // Apply the OEM per-device IMU calibration (bias/scale/misalign from HID) to the Java
        // Mahony path, matching what libVR6Dof/libarvr_slam already do internally. ON by default;
        // set debug.cv10.imu_cal=0 to fall back to the raw HID values.
        boolean imuCalibrate = true;
        // Debug-only vertical sign check: negates the published hand Y. Used to determine
        // whether the arm-model/optical mix is inverted relative to the physical hand.
        boolean invertY = false;
        // The kit parser converts the vendor stick Y to "up positive" (1 - raw). If the vendor
        // public layer actually leaves it down-positive, this flips the published axis without
        // a rebuild: adb shell setprop debug.cv10.stick_y_invert 1.
        boolean stickYInvert = false;
        // Vertical zero: the locator IMU sits above the eye origin by a few cm, but the previous
        // -16 cm was compensating for an inverted camera Y. With the correct vertical the
        // physical offset is small; tune with debug.cv10.hand_y_offset if needed.
        float handYOffset = 0.0f;
    }

    /** Reads a system property; empty when unavailable (JVM self-test, no override set). */
    private static String systemProperty(String name) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Object value = props.getMethod("get", String.class).invoke(null, name);
            if (value != null) return (String) value;
        } catch (Throwable ignored) {
            // fall through to the shell tool
        }
        try {
            Process process = new ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[128];
            int read;
            while ((read = process.getInputStream().read(buffer)) > 0) out.write(buffer, 0, read);
            process.waitFor();
            return out.toString("UTF-8").trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static float property(String name, float fallback) {
        try {
            return Float.parseFloat(systemProperty(name).trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Tunables loadTunables() {
        Tunables t = new Tunables();
        try {
            t.absolute = !"0".equals(systemProperty("debug.cv10.absolute").trim());
            t.camRoll = (int) property("debug.cv10.cam_roll", t.camRoll);
            t.minConf = property("debug.cv10.min_conf", t.minConf);
            t.ringRadius = property("debug.cv10.ring_radius", t.ringRadius);
            t.tiltKp = property("debug.cv10.tilt_kp", t.tiltKp);
            t.tiltKpMoving = property("debug.cv10.tilt_kp_moving", t.tiltKpMoving);
            t.tiltSign = (int) property("debug.cv10.tilt_sign", t.tiltSign);
            t.magYawFusion = !"0".equals(systemProperty("debug.cv10.mag_yaw").trim());
            t.magYawSign = property("debug.cv10.mag_yaw_sign", t.magYawSign);
            t.magYawStillRad = property("debug.cv10.mag_yaw_still", t.magYawStillRad);
            t.magYawMaxRate = property("debug.cv10.mag_yaw_rate", t.magYawMaxRate);
            t.magYawWarmup = (int) property("debug.cv10.mag_yaw_warmup", t.magYawWarmup);
            t.imuCalibrate = !"0".equals(systemProperty("debug.cv10.imu_cal").trim());
            t.holdMs = (int) property("debug.cv10.hold_ms", t.holdMs);
            t.depthScale = property("debug.cv10.depth_scale", t.depthScale);
            t.handYOffset = property("debug.cv10.hand_y_offset", t.handYOffset);
            t.depthWindow = (int) property("debug.cv10.depth_window", t.depthWindow);
            t.trackGapMs = (int) property("debug.cv10.track_gap_ms", t.trackGapMs);
            // rc.109 ships stereo depth ON by default (Tunables.stereoDepth = true, and the
            // comment above promises "=0 restores the old monocular lock"). Read it the same
            // way as `absolute`: only an explicit "0" disables it. The previous "1".equals(...)
            // returned false whenever the property was unset — which is every real device —
            // so maybeReloadTunables() silently switched the whole stereo depth chain off one
            // second after start and forward/back motion was never followed.
            t.stereoDepth = !"0".equals(systemProperty("debug.cv10.stereo_depth").trim());
            t.handCalibrate = "1".equals(systemProperty("debug.cv10.hand_calibrate").trim());
            t.handCalPitch = property("debug.cv10.hand_cal_pitch", t.handCalPitch);
            t.handCalPitchLeft = property("debug.cv10.hand_cal_pitch_l", t.handCalPitch);
            t.handCalPitchRight = property("debug.cv10.hand_cal_pitch_r", t.handCalPitch);
            t.handCalRoll = property("debug.cv10.hand_cal_roll", t.handCalRoll);
            t.handCalRollLeft = property("debug.cv10.hand_cal_roll_l", t.handCalRoll);
            t.handCalRollRight = property("debug.cv10.hand_cal_roll_r", t.handCalRoll);
            t.handCalYaw = property("debug.cv10.hand_cal_yaw", t.handCalYaw);
            t.handCalYawLeft = property("debug.cv10.hand_cal_yaw_l", t.handCalYaw);
            t.handCalYawRight = property("debug.cv10.hand_cal_yaw_r", t.handCalYaw);
            t.posXLeft = property("debug.cv10.pos_x_l", 0f);
            t.posYLeft = property("debug.cv10.pos_y_l", 0f);
            t.posZLeft = property("debug.cv10.pos_z_l", 0f);
            t.posXRight = property("debug.cv10.pos_x_r", 0f);
            t.posYRight = property("debug.cv10.pos_y_r", 0f);
            t.posZRight = property("debug.cv10.pos_z_r", 0f);
            // Default is TRUE 6DoF (camera-driven optical translation follows the real hand).
            // Only an explicit property overrides it; an empty property keeps the field default
            // so the device does not silently fall back to head-locked position.
            String lockPosProp = systemProperty("debug.cv10.lock_position").trim();
            if (!lockPosProp.isEmpty()) {
                t.lockPosition = "1".equals(lockPosProp);
            }
            try {
                t.recenterEpoch = Long.parseLong(systemProperty("debug.cv10.recenter").trim());
            } catch (Throwable ignored) {
                t.recenterEpoch = 0;
            }
            String extrinsic = systemProperty("debug.cv10.imu_extrinsic").trim();
            if (!extrinsic.isEmpty()) {
                t.useImuExtrinsic = "1".equals(extrinsic) || "2".equals(extrinsic);
                t.imuExtrinsicInverse = "2".equals(extrinsic);
            }
            try {
                t.oemExtrinsic = (int) property("debug.cv10.oem_extrinsic", 0f);
            } catch (Throwable ignored) {
                t.oemExtrinsic = 0;
            }
            t.poseLogMs = (int) property("debug.cv10.pose_log_ms", t.poseLogMs);
            // Live-tunable linear-acceleration floor (see ACCEL_RESIDUAL_FLOOR). The rest value
            // depends on this unit's accelerometer bias, so it must be adjustable on device
            // without a rebuild: setprop debug.cv10.accel_floor <m/s^2>.
            accelResidualFloor = property("debug.cv10.accel_floor", accelResidualFloor);
            if (!(accelResidualFloor > 0f) || accelResidualFloor > 4f) accelResidualFloor = 0.30f;
            t.invertY = "1".equals(systemProperty("debug.cv10.invert_y").trim());
            t.stickYInvert = "1".equals(systemProperty("debug.cv10.stick_y_invert").trim());
            if (t.poseLogMs < 50) t.poseLogMs = 50;
        } catch (Throwable ignored) {
            // keep defaults
        }
        return t;
    }

    /**
     * Reload the runtime tunables once per second. This MUST run from the tracking loop and not
     * only from measureOpticalHands(): when debug.cv10.absolute is 0 the optical path never
     * runs, so a later "setprop debug.cv10.absolute 1" was never picked up and the controllers
     * stayed in the fixed-position 3DoF fallback until the process restarted.
     */
    private static void maybeReloadTunables(long now) {
        if (now - lastTuneNs <= 1_000_000_000L) return;
        lastTuneNs = now;
        Tunables fresh = loadTunables();
        // Re-centre already-published / frozen hand positions when the vertical zero is tuned
        // live. Without this the hand whose ring is currently out of view keeps its old world Y
        // and appears to float after the offset is changed (the base is a latched world position,
        // calculated with the previous offset).
        float dy = fresh.handYOffset - tune.handYOffset;
        if (Math.abs(dy) > 1e-6f) {
            if (opticalBaseLeft != null) opticalBaseLeft[1] += dy;
            if (opticalBaseRight != null) opticalBaseRight[1] += dy;
            if (publishedPosLeft != null) publishedPosLeft[1] += dy;
            if (publishedPosRight != null) publishedPosRight[1] += dy;
        }
        if (fresh.handCalibrate && !tune.handCalibrate) {
            // 0 -> 1 edge: latch the controllers' current flat rest attitude for both hands.
            calibrateHandRest(false);
            calibrateHandRest(true);
        }
        tune = fresh;
        if (fresh.recenterEpoch != 0 && fresh.recenterEpoch != lastRecenterEpoch) {
            lastRecenterEpoch = fresh.recenterEpoch;
            recenterHands();
        }
    }

    /**
     * Per-hand filter for the optical fixes. The controller LEDs blink, so fixes arrive in short
     * bursts with gaps in between, and each fix only becomes available ~90 ms after its
     * exposure. A constant-velocity alpha-beta filter estimates the hand velocity so the
     * published position can be extrapolated from the exposure time to the display time.
     */
    private static final class OpticalTrack {
        // The ring geometry is computed from 16 px heatmap cells, so consecutive fixes carry a
        // few centimetres of noise. A 3 m/s velocity cap turned that noise into ~0.5 m of
        // extrapolated overshoot; cap at a realistic hand speed and extrapolate only briefly.
        private static final float SPEED_LIMIT = 1.2f;
        // 80 ms: the ring position is INTEGRATED into the hand offset (see trackOffset), so any
        // lag here becomes a permanent under-read of fast travel. The old 120 ms lost ~12 cm on
        // a 1 m/s hand.
        private static final float SMOOTH_SECONDS = 0.08f;
        // Fixes are sparse, so the velocity estimate between them is noisy. The old 80 ms /
        // 10 cm extrapolation turned that noise into a visible glide after every fix; 40 ms /
        // 4 cm removes the overshoot while keeping the pose responsive.
        private static final long MAX_EXTRAPOLATE_NS = 40_000_000L;
        private static final float MAX_EXTRAPOLATE_METERS = 0.04f;
        // A ring fit below this apparent radius is a fragment (2-3 LEDs or a reflection). The
        // real ring measures ~95 px on this kit and the bad depth re-locks came from 15-28 px.
        private static final float MIN_RING_RADIUS_PX = 40f;
        // The controller is held 10-70 cm from the head. A solve outside that is mis-scaled.
        private static final float MIN_OPTICAL_DEPTH = 0.10f;
        private static final float MAX_OPTICAL_DEPTH = 0.70f;
        // Largest change of the locked distance in a single fix when the ring is re-acquired.
        private static final float DEPTH_RELOCK_STEP = 0.05f;
        // A fix whose distance differs from the lock by more than this is not adopted on its
        // own; it only becomes a candidate that the NEXT fix has to corroborate.
        private static final float DEPTH_WILD_DEV = 0.08f;
        // A stereo-triangulated depth is a direct measurement (0.12 m baseline, matched LED
        // pairs), while the monocular radius depth is only good to ~40 %. When the two
        // disagreed the lock PING-PONGED: the log showed `candidate -0.393 vs lock -0.190`
        // corroborated on one frame, then the opposite on the next, walking 0.05 m each time
        // and rescaling the lateral axis with it. The owner felt that as the controller
        // creeping away and snapping back. While a stereo lock is this recent, monocular
        // fixes contribute their DIRECTION only and never move the locked distance.
        private static final long STEREO_TRUST_NS = 3_000_000_000L;
        // Even a genuinely re-acquired distance glides: at most one relock per this interval,
        // so a repeating wrong candidate can not walk the lock 0.05 m per fix.
        private static final long RELOCK_MIN_INTERVAL_NS = 500_000_000L;
        private float px, py, pz, vx, vy, vz;
        private long lastMeasureNs;
        private boolean valid;
        private int cells;
        // Monocular depth is derived from the fitted ring radius, which alternates between
        // different visible LED subsets (measured 72 vs 94 px frame to frame = ~8 cm depth).
        // Filter depth much more slowly than the lateral direction; otherwise the controller
        // visibly grows/shrinks and bobs up and down while the hand is still.
        private float depthSmooth;
        private int depthSamples;
        private long lastDepthNs;
        // Candidate distance seen after a long ring dropout; adopted only when the next fix
        // agrees with it (see measure()).
        private float depthCand;
        private long depthCandNs;
        // Last fix whose depth came from the camera0/camera1 disparity.
        private long lastStereoNs;
        private long lastRelockNs;
        // Throttles the "a fragment fix is bearing-only" note (2 s).
        private long lastFragLogNs;

        /** A recent fix (not just the hold after the ring was lost). */
        boolean valid(long now) {
            return valid && now - lastMeasureNs <= tune.holdMs * 1_000_000L;
        }

        boolean live(long now) {
            return valid && now - lastMeasureNs <= 150_000_000L;
        }

        /** Seen within the last two seconds; keeps a hand assigned across sparse fix gaps. */
        boolean recent(long now) {
            return valid && now - lastMeasureNs <= 2_000_000_000L;
        }

        int cells() { return cells; }

        void reset() {
            valid = false;
            lastMeasureNs = 0;
            vx = vy = vz = 0;
            // Deliberately keep depthSmooth/depthBuf/depthSamples: losing the ring for a moment
            // (or moving the controller) must NOT reseed the distance from a new, possibly
            // closer, ring fit. That reseed is what made the controller come closer and grow
            // after every movement. Only a stereo fix or a hand-offline resetDepth() changes it.
        }

        /** Forget the locked distance; called only when the controller itself goes offline. */
        void resetDepth() {
            depthSmooth = 0f;
            depthSamples = 0;
            lastDepthNs = 0;
            depthCand = 0f;
            depthCandNs = 0;
            lastStereoNs = 0;
            lastRelockNs = 0;
        }

        void measure(float x, float y, float z, long atNs, int cellCount, boolean stereoDepth,
                float radiusPx) {
            // A monocular fit whose apparent radius is a handful of pixels is a fragment, not a
            // ring, and its radius-derived distance is worthless — drop it before it can touch
            // the locked distance. A STEREO fix is different: its distance comes from the
            // disparity, not from the radius, so the floor must not apply at all. 20 % of the
            // device fixes carry r=0 (the ellipse fit failed, the disparity solve did not) and
            // the previous halved floor of 20 px still threw them away, which froze the hand for
            // as long as the radius kept failing.
            float radiusFloor = stereoDepth ? 0f : MIN_RING_RADIUS_PX;
            if (!(radiusPx >= radiusFloor)) return;
            // Physical depth prior: the controller is held between ~10 cm and ~70 cm from the
            // head. Anything outside that is a mis-scaled solve (the monocular depth comes from
            // the fitted radius), and letting it re-seed the lock moved a published hand from
            // 0.08 m to 0.62 m in one fix.
            if (!(Math.abs(z) >= MIN_OPTICAL_DEPTH && Math.abs(z) <= MAX_OPTICAL_DEPTH)) return;
            // The monocular ring radius alternates between visible-LED subsets, so it cannot
            // define distance frame to frame. Lock the depth on the FIRST validated fix and
            // let only a stereo-triangulated fix change it; the ring centre still drives the
            // lateral direction, so the hand follows sideways motion.
            //
            // The old code accumulated up to 5 fixes for a median. On device the second
            // controller's ring is edge-on and only fits every 1-2 s, so for tens of seconds
            // each sparse fix pulled the median to the OTHER depth cluster (measured 0.28 m
            // <-> 0.36 m) and that hand visibly bounced front/back while the first stayed
            // solid. One ellipse-major-axis fix is stable enough; do not keep re-seeding it.
            // Re-acquisition: after the ring has been out of view for more than a second, the
            // hand may deliberately be at a very different distance (arm extended vs close to
            // the face). Keeping the old locked depth parked the controller at the old spot
            // forever. But the raw radius depth is only good to ~+/-15 cm on this kit, so a
            // single fix must NOT be able to redefine it: the shipped code re-locked on one
            // fix, and the log shows five re-locks in 40 s at 0.080 / 0.184 / 0.254 / 0.415 /
            // 0.624 m for the same hand — each one rescaled the ring point along its ray and
            // published a 0.2 m step (the remaining "it jumps far away"). Now a new distance is
            // adopted only when TWO consecutive fixes agree on it (6 cm), and even then the
            // lock moves at most DEPTH_RELOCK_STEP per fix so the pose glides instead of
            // teleporting.
            // A ring fit is only allowed to define the DISTANCE when it is a real ring: 8+ of the
            // 18 cells and a radius the ellipse fit can trust. Measured on device, 89 % of the
            // camera0 fits are 5-7 cell fragments with radii from 19 to 95 px for a hand that did
            // not move, and the depth derived from those radii is what has been dragging every
            // published position around.
            boolean wellFormed = cellCount >= 8 && radiusPx >= 60f;
            if (depthSamples == 0) {
                // Seed from whatever the first validated fix says. A fragment seeds too: a wrong
                // seed only puts the hand at the wrong distance along its own ray, and the
                // alternative (no seed) left the hand stuck at the fixed grip anchor.
                depthSmooth = z;
                depthCand = 0f;
                if (stereoDepth) lastStereoNs = atNs;
            } else if (stereoDepth) {
                // Disparity depth is a direct measurement, so it is the authoritative scale and
                // must NOT have to survive the wild-deviation vote (that vote compares it with
                // the monocular lock and rejects exactly the correction it is supposed to make).
                depthCand = 0f;
                float dtD = lastDepthNs > 0 && atNs > lastDepthNs
                        ? (atNs - lastDepthNs) * 1e-9f : 0.03f;
                // 350 ms follows a deliberate push/pull (0.3-0.5 m/s) without letting one
                // noisy pairing teleport the depth. 3 cm per fix: the log shows a single wrong
                // pairing reaching 0.43 m against a 0.19 m lock, and at 8 cm per fix that walked
                // the published hand 25 cm in half a second.
                float alphaD = 1f - (float) Math.exp(-dtD / 0.35f);
                float step = alphaD * (z - depthSmooth);
                if (step > 0.03f) step = 0.03f;
                else if (step < -0.03f) step = -0.03f;
                depthSmooth += step;
                lastStereoNs = atNs;
            } else if (lastStereoNs > 0 && atNs >= lastStereoNs
                    && atNs - lastStereoNs <= STEREO_TRUST_NS) {
                // Monocular fix inside the stereo trust window: keep the measured distance,
                // take only the ring centre's direction from this fix (see the scale below).
                depthCand = 0f;
            } else if (!wellFormed) {
                // Fragment fit: 5-7 of the 18 cells. That is the worst case for a circle fit — a
                // short arc collapses the fitted radius, so the SAME ring reads 26 px (0.44 m)
                // on one frame and 69 px (0.17 m) on the next. Measured over 88 s on device the
                // radius alternated between 19 and 95 px while the hand was barely moving, and
                // because the published hand integrates position DELTAS, every one of those
                // scale corrections was consumed as real travel: with the controller held still
                // the left offset walked 0.26 m along world z in 6 s. 89 % of the camera0 fits
                // are fragments, so this path is the common case, not the exception.
                // A fragment therefore contributes its BEARING only.
                depthCand = 0f;
                if (atNs - lastFragLogNs > 2_000_000_000L) {
                    lastFragLogNs = atNs;
                    Log.i("CV10_DEPTH", "hold fragment cells=" + cellCount + " r="
                            + String.format(java.util.Locale.ROOT, "%.0f", radiusPx) + "px z="
                            + String.format(java.util.Locale.ROOT, "%.3f", z) + " d="
                            + String.format(java.util.Locale.ROOT, "%.3f", depthSmooth));
                }
            } else if (Math.abs(z - depthSmooth) > DEPTH_WILD_DEV) {
                // The fix disagrees with the locked distance by a lot. The direction it carries
                // may still be real travel (arm extended), but the radius-derived scale is not
                // trustworthy. Adopting it directly is what produced the last teleports: the
                // published hand moved from 0.08 m to 0.62 m of depth in one fix, and because
                // the lateral axis is rescaled by (lockedDepth / thisDepth), a shallow solve
                // amplified a 0.3 m lateral offset into 1.29 m. So: record it as a candidate and
                // skip the fix entirely until a second fix agrees.
                boolean corroborated = depthCand != 0f && atNs > depthCandNs
                        && Math.abs(z - depthCand) < 0.06f;
                depthCand = z;
                depthCandNs = atNs;
                Log.i("CV10_DEPTH", "depth candidate " + String.format(java.util.Locale.ROOT,
                        "%.3f", z) + " vs lock " + String.format(java.util.Locale.ROOT, "%.3f",
                        depthSmooth) + (corroborated ? " corroborated" : " pending")
                        + " r=" + String.format(java.util.Locale.ROOT, "%.0f", radiusPx) + "px"
                        + " after " + (atNs - lastMeasureNs) / 1_000_000 + "ms");
                if (!corroborated) return;
                // A repeating (not real) candidate would otherwise walk the lock 0.05 m per
                // fix forever; one glide step per half second is enough for a real re-acquire.
                if (lastRelockNs != 0 && atNs >= lastRelockNs
                        && atNs - lastRelockNs < RELOCK_MIN_INTERVAL_NS) return;
                // Two consecutive fixes agree: the hand really is at a new distance. Move the
                // lock toward it in bounded steps so the published pose glides instead of
                // teleporting.
                float step = z - depthSmooth;
                if (step > DEPTH_RELOCK_STEP) step = DEPTH_RELOCK_STEP;
                else if (step < -DEPTH_RELOCK_STEP) step = -DEPTH_RELOCK_STEP;
                depthSmooth += step;
                depthCand = 0f;
                lastRelockNs = atNs;
                Log.i("CV10_DEPTH", "relock depth=" + String.format(java.util.Locale.ROOT,
                        "%.3f", depthSmooth) + " target=" + String.format(java.util.Locale.ROOT,
                        "%.3f", z));
            } else {
                // Well-formed ring (8+ cells, radius the fit can trust): follow it, but slowly.
                // 900 ms rather than the stereo 350 ms because the radius still quantises at
                // ~1 px = 1 cm, and 2 cm per fix stops a single bad frame from becoming travel.
                float dtM = lastDepthNs > 0 && atNs > lastDepthNs
                        ? (atNs - lastDepthNs) * 1e-9f : 0.03f;
                float alphaM = 1f - (float) Math.exp(-dtM / 0.9f);
                float stepM = alphaM * (z - depthSmooth);
                if (stepM > 0.02f) stepM = 0.02f;
                else if (stepM < -0.02f) stepM = -0.02f;
                depthSmooth += stepM;
            }
            lastDepthNs = atNs;
            if (depthSamples < 1_000_000) depthSamples++;
            // NOTE: the absolute path feeds WORLD positions, where forward is NEGATIVE z.
            // The old guard `z > 1e-4` therefore never fired: the locked depth and the lateral
            // re-scale were dead code, and every fix's ring-radius noise moved the hand in
            // depth (the "always floats" report). Scale with the signed ratio so the sign
            // cancels for negative z.
            if (Math.abs(z) > 1e-4f) {
                float scale = depthSmooth / z;
                x *= scale;
                y *= scale;
                z = depthSmooth;
            }
            boolean continuing = valid && atNs > lastMeasureNs
                    && atNs - lastMeasureNs <= tune.trackGapMs * 1_000_000L;
            if (!continuing) {
                // The circle fit already rejected scattered screen clusters, and fixes are sparse
                // (the firmware auto exposure only shows the LEDs in some frames), so requiring
                // two consecutive fixes made the hand never acquire at all. Accept the first
                // validated ring and rely on the innovation gate and position smoothing below.
                px = x;
                py = y;
                pz = z;
                vx = vy = vz = 0;
                lastMeasureNs = atNs;
                valid = true;
                cells = cellCount;
                return;
            }
            {
                float dt = (atNs - lastMeasureNs) * 1e-9f;
                float ix = x - (px + vx * dt), iy = y - (py + vy * dt), iz = z - (pz + vz * dt);
                float jump = (float) Math.sqrt(ix * ix + iy * iy + iz * iz);
                // Reject a ring fix that teleported to a different blob cluster. The gate scales
                // with the fix interval: a hand cannot move faster than ~1.2 m/s, so a 30 ms fix
                // may only move ~4 cm. The old flat 0.35 m gate let a ring whose apparent radius
                // (and therefore depth) changed between exposures jump tens of centimetres while
                // the controller was only rotating in place.
                float maxJump = 0.04f + 1.2f * dt;
                if (jump > maxJump) return;
                float a = 1f - (float) Math.exp(-dt / SMOOTH_SECONDS);
                float b = a * a / (2f - a);
                px += vx * dt + a * ix;
                py += vy * dt + a * iy;
                pz += vz * dt + a * iz;
                vx += (b / dt) * ix;
                vy += (b / dt) * iy;
                vz += (b / dt) * iz;
                float speed = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
                if (speed > SPEED_LIMIT) {
                    vx *= SPEED_LIMIT / speed;
                    vy *= SPEED_LIMIT / speed;
                    vz *= SPEED_LIMIT / speed;
                }
            }
            lastMeasureNs = atNs;
            valid = true;
            cells = cellCount;
        }

        /** Position at {@code now}: the last fix propagated with the estimated velocity. */
        float[] position(long now) {
            float ahead = Math.max(0f, Math.min(now - lastMeasureNs, MAX_EXTRAPOLATE_NS)) * 1e-9f;
            float dx = vx * ahead, dy = vy * ahead, dz = vz * ahead;
            float distance = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (distance > MAX_EXTRAPOLATE_METERS) {
                float scale = MAX_EXTRAPOLATE_METERS / distance;
                dx *= scale;
                dy *= scale;
                dz *= scale;
            }
            return new float[] {px + dx, py + dy, pz + dz};
        }

        float speed() {
            return (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        }
    }

    /**
     * Blobs that stay in the same cell are room lights or screen reflections, not controller
     * LEDs. The detector runs on every camera frame (~45 fps), so counting every frame masked a
     * real LED cell after only ~0.18 s of the controller lingering, after which optical fixes
     * became rare and the hand fell back to drifting IMU dead reckoning. Update the counters at
     * ~10 Hz instead, and forget one hit per update: a fixed reflection is hit on every update
     * and stays masked, while a cell unmasks ~1.6 s after the controller leaves it.
     */
    private static final class StaticMask {
        private static final int WINDOW = 16;
        private static final long UPDATE_NS = 100_000_000L;

        private final int[] hits = new int[CELL_W * CELL_H];
        private final boolean[] seen = new boolean[CELL_W * CELL_H];
        private long lastUpdateNs;

        void reset() {
            java.util.Arrays.fill(hits, 0);
            lastUpdateNs = 0;
        }

        void update(java.util.List<Cv10KitBlobDetector.Blob> blobs, float minConf) {
            if (blobs == null) return;
            long now = System.nanoTime();
            if (lastUpdateNs != 0L && now - lastUpdateNs < UPDATE_NS) return;
            lastUpdateNs = now;
            java.util.Arrays.fill(seen, false);
            for (Cv10KitBlobDetector.Blob b : blobs) {
                int index = b.y * CELL_W + b.x;
                if (b.confidence >= minConf && index >= 0 && index < hits.length) {
                    hits[index] = Math.min(hits[index] + 1, WINDOW);
                    seen[index] = true;
                }
            }
            // Forget cells that were not hit this update so a controller that moved away can be
            // seen again; a fixed reflection is hit every update and stays masked.
            for (int i = 0; i < hits.length; i++) {
                if (!seen[i] && hits[i] > 0) hits[i]--;
            }
        }

        boolean isStatic(Cv10KitBlobDetector.Blob b) {
            int index = b.y * CELL_W + b.x;
            return index >= 0 && index < hits.length && hits[index] >= WINDOW;
        }
    }

    /** One LED-ring observation, in the camera frame (OpenCV axes, metres). */
    private static final class RingFix {
        final float x, y, z, u, v, uprightX, radiusPx;
        final int cells;
        // Depth came from the camera0/camera1 disparity instead of the ring's apparent size.
        final boolean stereo;
        // The LED spots that produced this circle. PnP over these points replaces the
        // monocular ring-size depth (which is only accurate to ~40 % on this kit).
        final java.util.List<Cv10KitBlobDetector.Blob> points;

        RingFix(float x, float y, float z, float u, float v, float uprightX, float radiusPx,
                int cells, boolean stereo, java.util.List<Cv10KitBlobDetector.Blob> points) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.u = u;
            this.v = v;
            this.uprightX = uprightX;
            this.radiusPx = radiusPx;
            this.cells = cells;
            this.stereo = stereo;
            this.points = points;
        }

        /** Same ring, with the position replaced by a disparity-triangulated one. */
        RingFix withPosition(double nx, double ny, double nz, double camRoll) {
            double roll = Math.toRadians(camRoll);
            float upright = (float) (nx * Math.cos(roll) + ny * Math.sin(roll));
            return new RingFix((float) nx, (float) ny, (float) nz, u, v, upright, radiusPx,
                    cells, true, points);
        }

        /**
         * Same ring centre with only the depth replaced by a stereo measurement. The lateral
         * direction comes from the ring centre, which is measured much more accurately than
         * the LED cloud centroid; scaling it by the new depth keeps the ray unchanged.
         */
        RingFix withDepth(float nz) {
            float scale = Math.abs(z) > 1e-4f ? nz / z : 1f;
            return new RingFix(x * scale, y * scale, nz, u, v, uprightX * scale, radiusPx,
                    cells, true, points);
        }
    }

    /**
     * Metric position of one controller from its LED ring. The ring is a known-radius circle, so
     * its apparent size gives the depth (no fragile blob-to-LED correspondence, no synthetic
     * scale) and its centre gives the direction. A least-squares circle fit rejects screen and
     * reflection clusters: their dots scatter across the image instead of lying on one circle,
     * which previously produced "rings" that teleported the hand around the room.
     */
    private static RingFix ringFix(java.util.List<Cv10KitBlobDetector.Blob> group,
                                   Cv10KitPnp.Intrinsics k, Tunables t) {
        int n = group.size();
        if (n < 4) return null;
        float mu = 0, mv = 0;
        for (Cv10KitBlobDetector.Blob b : group) {
            mu += b.pixelX();
            mv += b.pixelY();
        }
        mu /= n;
        mv /= n;
        float longest = 0;
        for (int i = 0; i < n; i++) {
            float ui = group.get(i).pixelX(), vi = group.get(i).pixelY();
            for (int j = 0; j < i; j++) {
                float du = ui - group.get(j).pixelX(), dv = vi - group.get(j).pixelY();
                longest = Math.max(longest, (float) Math.sqrt(du * du + dv * dv));
            }
        }
        // Kasa least-squares circle fit in centroid-relative coordinates.
        double sxx = 0, sxy = 0, syy = 0, sx = 0, sy = 0;
        double sx3 = 0, sy3 = 0, sxy2 = 0, sx2y = 0, sx2y2 = 0;
        for (Cv10KitBlobDetector.Blob b : group) {
            double x = b.pixelX() - mu, y = b.pixelY() - mv;
            sxx += x * x; sxy += x * y; syy += y * y;
            sx += x; sy += y;
            sx3 += x * x * x; sy3 += y * y * y;
            sxy2 += x * y * y; sx2y += x * x * y;
            sx2y2 += x * x + y * y;
        }
        double a11 = sxx, a12 = sxy, a13 = sx;
        double a21 = sxy, a22 = syy, a23 = sy;
        double a31 = sx,  a32 = sy,  a33 = n;
        double b1 = -(sx3 + sxy2), b2 = -(sx2y + sy3), b3 = -sx2y2;
        double det = a11 * (a22 * a33 - a23 * a32) - a12 * (a21 * a33 - a23 * a31)
                + a13 * (a21 * a32 - a22 * a31);
        if (Math.abs(det) < 1e-6) return null;
        double d = (b1 * (a22 * a33 - a23 * a32) - a12 * (b2 * a33 - a23 * b3)
                + a13 * (b2 * a32 - a22 * b3)) / det;
        double e = (a11 * (b2 * a33 - a23 * b3) - b1 * (a21 * a33 - a23 * a31)
                + a13 * (a21 * b3 - b2 * a31)) / det;
        double f = (a11 * (a22 * b3 - b2 * a32) - a12 * (a21 * b3 - b2 * a31)
                + b1 * (a21 * a32 - a22 * a31)) / det;
        double cx = -d * 0.5, cy = -e * 0.5;
        double r2 = cx * cx + cy * cy - f;
        if (r2 <= 0) return null;
        double fittedR = Math.sqrt(r2);
        double residual = 0;
        for (Cv10KitBlobDetector.Blob b : group) {
            double x = b.pixelX() - mu, y = b.pixelY() - mv;
            double dr = Math.hypot(x - cx, y - cy) - fittedR;
            residual += dr * dr;
        }
        residual = Math.sqrt(residual / n);
        float u = (float) (mu + cx), v = (float) (mv + cy);
        float spanRadius = longest * 0.5f;
        // A short, nearly straight arc has no well-defined circle: the fit wanders far from the
        // observed span. Keep only fits consistent with the actual dot extent, and require the
        // dots to sit on the circle within the 16 px heatmap quantisation.
        // A short arc has an ill-conditioned circle: its fitted radius (which sets the depth)
        // swings with the visible LEDs, making the hand jump forwards and backwards. Require the
        // dots to span at least ~53 % of the diameter (>= ~106 deg of arc) and, now that the
        // blob centres are refined on the raw image, keep the residual tight.
        if (fittedR < 12 || fittedR < 0.55 * spanRadius || fittedR > 1.25 * spanRadius) return null;
        if (residual > Math.max(3.0, 0.12 * fittedR)) return null;
        if (u < 8 || u > Cv10KitReport.CAMERA_WIDTH - 8 || v < 8 || v > Cv10KitReport.CAMERA_HEIGHT - 8) {
            return null;
        }
        float radiusPx = (float) fittedR;
        double focal = 0.5 * (k.fx + k.fy);
        float z = (float) (focal * t.ringRadius * t.depthScale / radiusPx);
        // A controller held in the hand is ~13-40 cm from the locator in normal use. With
        // R=0.049 the old 26 cm floor rejected every genuine close ring (the device log showed
        // 75 px rings at ~15 cm), so the optical path never acquired. The upper bound still
        // drops the 60-100 px "rings" that two controllers' dots form when fitted together.
        if (z < 0.10f || z > 0.9f) return null;
        float x = (float) ((u - k.cx) / k.fx) * z;
        float y = (float) ((v - k.cy) / k.fy) * z;
        double roll = Math.toRadians(t.camRoll);
        float uprightX = (float) (x * Math.cos(roll) + y * Math.sin(roll));
        return new RingFix(x, y, z, u, v, uprightX, radiusPx, n, false, group);
    }

    private static boolean handOnline(boolean right, long now) {
        HandInput input = right ? rightInput : leftInput;
        // The kit HID stream is bursty (read() can block up to 50 ms, and frames alternate with
        // long-exposure camera work). The old 250 ms window marked an otherwise alive hand
        // offline between bursts, which made the optical ring unassignable (L=none R=none even
        // while a valid ring was in view). 1 s matches the hand-usable window in readHand().
        return input != null && now - input.arrivalNs <= 1_000_000_000L;
    }

    private static float distance(float[] a, float[] b) {
        float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * Coarse mean of one Y8 plane. The CV10 locator alternates a short (LED) exposure with a
     * long (room) exposure; the short one is nearly black apart from the controller LEDs.
     */
    private static int frameMean(byte[] y8) {
        if (y8 == null || y8.length == 0) return 0;
        long sum = 0;
        int n = 0;
        for (int i = 0; i < y8.length; i += 16) {
            sum += y8[i] & 0xff;
            n++;
        }
        return (int) (sum / n);
    }

    /**
     * Drop spots that sit in an implausibly dense row or column: a ceiling LED strip or a
     * bright screen edge puts 30-180 dots on one "dark" frame, while a controller's 16-LED
     * ring spreads at most three or four dots into any 8 px band. Without this the circle
     * RANSAC's O(n^3) enumeration locks the tracking worker for seconds on a cluttered frame.
     */
    private static java.util.ArrayList<Cv10KitBlobDetector.Blob> removeDenseLines(
            java.util.List<Cv10KitBlobDetector.Blob> blobs) {
        if (blobs == null) return new java.util.ArrayList<>();
        if (blobs.size() < 16) return new java.util.ArrayList<>(blobs);
        final int bin = 8;
        int[] rowHits = new int[Cv10KitReport.CAMERA_HEIGHT / bin + 1];
        int[] colHits = new int[Cv10KitReport.CAMERA_WIDTH / bin + 1];
        for (Cv10KitBlobDetector.Blob b : blobs) {
            rowHits[(int) (b.pixelY() / bin)]++;
            colHits[(int) (b.pixelX() / bin)]++;
        }
        java.util.ArrayList<Cv10KitBlobDetector.Blob> out = new java.util.ArrayList<>();
        for (Cv10KitBlobDetector.Blob b : blobs) {
            int row = (int) (b.pixelY() / bin);
            int col = (int) (b.pixelX() / bin);
            if (rowHits[row] > 14 || colHits[col] > 14) continue;
            out.add(b);
        }
        return out;
    }

    /**
     * Head pose the runtime publishes ({@code x,y,z,qx,qy,qz,qw}) for a measurement exposed at
     * {@code atNs}. With head SLAM that is the SLAM pose; without it the head sits at the origin
     * and only the 3DoF orientation from the native USB-IMU history is available.
     */
    private static float[] headPoseAt(long atNs, long now) {
        TimedPose head = latest;
        if (fresh(head, now)) {
            Cv10KitReport.HmdPose p = head.pose;
            return new float[] {p.x, p.y, p.z, p.qx, p.qy, p.qz, p.qw};
        }
        int best = -1;
        long bestGap = Long.MAX_VALUE;
        for (int i = 0; i < HEAD_HISTORY; i++) {
            long time = headTimeNs[i];
            if (time == 0) continue;
            long gap = Math.abs(time - atNs);
            if (gap < bestGap) {
                bestGap = gap;
                best = i;
            }
        }
        if (best < 0 || now - headTimeNs[best] > 2 * STALE_NS) return new float[] {0, 0, 0, 0, 0, 0, 1};
        return new float[] {0, 0, 0, headQuat[4 * best], headQuat[4 * best + 1],
                headQuat[4 * best + 2], headQuat[4 * best + 3]};
    }

    /**
     * Head orientation at a specific measurement time, from the native render-frame quaternion
     * history. Unlike headPoseAt() this NEVER returns the fresh SLAM "latest" pose and never
     * uses its (drifting) position — it is strictly the closest orientation sampled at/before
     * {@code atNs}, which is what a camera frame exposed at that instant must be rotated by.
     * Falls back to the oldest available sample if the history has not caught up yet, and to
     * identity if there is no history at all.
     */
    private static float[] headQuatAtExposure(long atNs) {
        int best = -1;
        long bestGap = Long.MAX_VALUE;
        for (int i = 0; i < HEAD_HISTORY; i++) {
            long time = headTimeNs[i];
            if (time == 0 || time > atNs) continue; // only use poses sampled at or before exposure
            long gap = atNs - time;
            if (gap < bestGap) { bestGap = gap; best = i; }
        }
        if (best < 0) {
            // History may lag the first frame slightly; nearest sample overall is better than
            // identity (which would mis-rotate the very first optical fix).
            for (int i = 0; i < HEAD_HISTORY; i++) {
                long time = headTimeNs[i];
                if (time == 0) continue;
                long gap = Math.abs(time - atNs);
                if (gap < bestGap) { bestGap = gap; best = i; }
            }
        }
        if (best < 0) return new float[] {0, 0, 0, 1};
        return new float[] {headQuat[4 * best], headQuat[4 * best + 1],
                headQuat[4 * best + 2], headQuat[4 * best + 3]};
    }

    /** Called by the native device with the head orientation the app is rendered with. */
    public static void setHeadOrientation(float qx, float qy, float qz, float qw) {
        int slot = headHistoryNext;
        headQuat[4 * slot] = qx;
        headQuat[4 * slot + 1] = qy;
        headQuat[4 * slot + 2] = qz;
        headQuat[4 * slot + 3] = qw;
        headTimeNs[slot] = System.nanoTime();
        lastHeadQuatNs = headTimeNs[slot];
        headHistoryNext = (slot + 1) % HEAD_HISTORY;
    }

    /**
     * Turn one frame's LED blobs into per-hand world positions: drop static reflections, split
     * the rest into compact clusters, solve each cluster's ring, rotate it from the camera into
     * the head frame, and hand it to the controller it belongs to.
     *
     * <p>{@code blobs1} are the same frame's camera1 detections. When present, each camera0 ring
     * is matched to its camera1 counterpart and the position is replaced by the triangulated
     * one, giving a true disparity depth instead of the monocular ring-size guess.
     */
    private static void measureOpticalHands(java.util.List<Cv10KitBlobDetector.Blob> blobs,
                                            java.util.List<Cv10KitBlobDetector.Blob> blobs1,
                                            long atNs, boolean spotFrame) {
        long now = System.nanoTime();
        maybeReloadTunables(now);
        Tunables t = tune;
        // The static mask removes fixed room reflections from the long-exposure frames. On the
        // LED (short-exposure) frames the only bright spots are the controller LEDs, so masking
        // them would hide a controller held still: after ~1.6 s its own LEDs score as "static"
        // and optical tracking drops out, which is what made a resting hand fall back to the
        // arm model and then jump when a new fix arrived.
        if (!spotFrame) staticMask.update(blobs, t.minConf);
        Cv10KitPnp.Intrinsics k = pnpIntrinsics;
        if (blobs == null || k == null) return;

        // LED spots of a close ring are 60-120 px apart, so distance-based clustering can chain
        // two controllers' rings into one blob. On spot frames fit circles directly instead.
        StaticMask mask = spotFrame ? null : staticMask;
        java.util.ArrayList<RingFix> fixes = spotFrame
                ? findEllipseRings(blobs, k, t)
                : collectRings(blobs, k, t, mask, LINK_CELLS);
        // Ellipse fitting needs a recognisable arc. A controller at the edge of camera0 (the
        // right hand, typically) shows only a clipped arc and the ellipse fit rejects it while
        // the other hand already produced one fix, so the old "only when fixes is empty" circle
        // fallback never ran for it and that hand stayed pinned to the arm model. Always run the
        // circle RANSAC and append rings whose centre is not already covered.
        if (spotFrame) {
            for (RingFix candidate : findSpotRings(blobs, k, t)) {
                boolean duplicate = false;
                for (RingFix existing : fixes) {
                    if (Math.hypot(candidate.u - existing.u, candidate.v - existing.v) < 24) {
                        duplicate = true;
                        break;
                    }
                }
                if (!duplicate) fixes.add(candidate);
            }
        }
        int stereoFixes = 0;
        int ledStereoFixes = 0;
        Cv10KitStereoPnp.RelativePose rel = stereoRel;
        if (t.stereoDepth && blobs1 != null && rel != null && stereoPnpEnabled()) {
            Cv10KitPnp.Intrinsics k1 = pnpIntrinsics1 != null ? pnpIntrinsics1 : k;
            java.util.List<Cv10KitStereoPnp.Observation> obs1 = adaptBlobs(blobs1);
            // Depth from the LED dots themselves. This does not need a cam1 ring fit: each of
            // the ring's own spots is matched to camera1 by disparity consensus and triangulated.
            // The factory rig enters only through its rotation-invariant radius distribution
            // (the left/right rigs are mirrors, so either one gives the same shape score).
            for (int i = 0; i < fixes.size(); i++) {
                RingFix f = fixes.get(i);
                if (f.points == null || f.points.size() < 4) continue;
                Cv10KitStereoPnp.StereoPose led = Cv10KitStereoPnp.solveGeometric(
                        adaptBlobs(f.points), obs1, syntheticLedRig(false), k, k1, rel,
                        new double[] {0, 0, 0, 1}, 200.0);
                if (led == null || !led.usable(4, 0.08)) continue;
                double z = led.depthMeters;
                if (z < 0.12 || z > 0.90) continue;
                // A wrong pairing can still triangulate to a plausible depth, so keep the
                // disparity result within a wide band of the ring-size estimate. The band is
                // deliberately loose: the monocular radius on a partial arc is only ~±50 %.
                if (f.z > 1e-4f && (z < 0.35 * f.z || z > 2.5 * f.z)) continue;
                // A 5-6 cell arc fits a circle badly — its centre can land tens of centimetres
                // off and the published hand then teleports sideways at a re-acquire. When the
                // ring is a fragment and the disparity solve is strong, take its full 3D
                // position instead of rescaling the fragment's centre; a well-formed ring keeps
                // the centre (it is measured better than a partial-arc solve).
                boolean fragment = f.cells < 8 || f.radiusPx < 40f;
                if (fragment && led.usable(5, 0.04) && led.pairs >= 6) {
                    fixes.set(i, f.withPosition(led.t[0], led.t[1], led.t[2], t.camRoll));
                } else {
                    fixes.set(i, f.withDepth((float) z));
                }
                ledStereoFixes++;
            }
            java.util.ArrayList<RingFix> fixes1 = spotFrame
                    ? findSpotRings(blobs1, k1, t)
                    : collectRings(blobs1, k1, t, mask, LINK_CELLS);
            int centerStereo = applyStereoDepth(fixes, fixes1, k, k1, rel, t);
            stereoFixes = ledStereoFixes + centerStereo;
            // No camera0 ring fit at all: solve the hand from both cameras' raw LED clouds.
            // This is the right-hand-to-the-side pose where camera1 sees the ring clearly and
            // camera0 only has a 4-7 spot arc, which previously produced no absolute fix.
            if (fixes.isEmpty() && blobs.size() >= 4) {
                Cv10KitStereoPnp.StereoPose pose = Cv10KitStereoPnp.solveGeometric(
                        adaptBlobs(blobs), obs1, syntheticLedRig(false), k, k1, rel,
                        new double[] {0, 0, 0, 1}, 200.0);
                if (pose != null && pose.usable(5, 0.07)
                        && pose.depthMeters >= 0.15 && pose.depthMeters <= 0.85) {
                    float su = 0, sv = 0;
                    for (Cv10KitBlobDetector.Blob b : blobs) {
                        su += b.pixelX();
                        sv += b.pixelY();
                    }
                    su /= blobs.size();
                    sv /= blobs.size();
                    double roll = Math.toRadians(t.camRoll);
                    double px = pose.t[0], py = pose.t[1];
                    fixes.add(new RingFix((float) px, (float) py, (float) pose.depthMeters, su, sv,
                            (float) (px * Math.cos(roll) + py * Math.sin(roll)),
                            0f, pose.inliers, true, new java.util.ArrayList<>(blobs)));
                    stereoFixes++;
                }
            }
            long diagNs = System.nanoTime();
            if (!fixes.isEmpty() && diagNs - lastStereoDepthDiagNs > 1_000_000_000L) {
                lastStereoDepthDiagNs = diagNs;
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < fixes1.size(); i++) {
                    RingFix f = fixes1.get(i);
                    text.append(String.format(java.util.Locale.ROOT,
                            " [cells=%d r=%.0fpx uv=(%.0f,%.0f)]", f.cells, f.radiusPx, f.u, f.v));
                }
                for (int i = 0; i < blobs1.size() && i < 12; i++) {
                    Cv10KitBlobDetector.Blob b = blobs1.get(i);
                    text.append(String.format(java.util.Locale.ROOT,
                            " b1=(%.0f,%.0f)", b.pixelX(), b.pixelY()));
                }
                Log.i("CV10_STEREO", "blobs1=" + blobs1.size() + " rings0=" + fixes.size()
                        + " rings1=" + fixes1.size() + " led=" + ledStereoFixes
                        + " center=" + centerStereo + " stereo=" + stereoFixes
                        + " diag=" + Cv10KitStereoPnp.lastStereoDiag + text);
            }
        }
        int n = blobs.size();

        boolean leftOnline = handOnline(false, now), rightOnline = handOnline(true, now);
        if (fixes.isEmpty() || (!leftOnline && !rightOnline)) return;

        // Map each camera-frame ring into the locator/head body frame with the per-unit Tbc, then
        // into world with the published head pose. Using only an OpenCV->OpenXR axis swap here
        // ignored the ~50 deg camera mounting angle and placed a hand held in front above the
        // head; the body X also tells the left/right assignment which side the ring is on.
        float[] head = headPoseAt(atNs, now);
        java.util.ArrayList<float[]> world = new java.util.ArrayList<>();
        float[] bodyX = new float[fixes.size()];
        for (int i = 0; i < fixes.size(); i++) {
            RingFix fix = fixes.get(i);
            float[] w = cameraToWorld(head, fix.x, fix.y, fix.z);
            bodyX[i] = w[3];
            // The ring's own ellipse already carries its distance (major semi-axis), and the
            // factory PnP over a partial 5-7 LED arc is ambiguous (it can put the ring at
            // 8-30 cm for the same pixels). Keep the geometric depth for BOTH assignment and
            // the measurement so confirmFix compares like with like; the PnP splice made the
            // confirm position jump by >15 cm every frame, so the optical track never acquired.
            world.add(new float[] {w[0], w[1], w[2]});
        }

        boolean[] taken = new boolean[fixes.size()];
        boolean measuredL = false, measuredR = false;

        // Two or more rings visible. Continuity beats geometry: on this kit BOTH rings can sit
        // on the same side of the head frame (the locator camera is yawed ~50 deg), so
        // "leftmost -> left, rightmost -> right" moved each hand onto the OTHER ring whenever
        // a second ring appeared, and both controllers jumped at once. Score every (left,
        // right) ring pair by distance to each hand's recent optical track and keep each hand
        // on its own ring; fall back to the head-frame side only for a hand that has no track.
        if (fixes.size() >= 2 && leftOnline && rightOnline) {
            int ringCount = fixes.size();
            float[] lp = leftOptical.recent(now) ? leftOptical.position(now) : null;
            float[] rp = rightOptical.recent(now) ? rightOptical.position(now) : null;
            int bestL = -1, bestR = -1;
            float bestCost = Float.MAX_VALUE;
            // If the two rings are clearly on OPPOSITE sides of the head frame, that pairing is
            // physical and must win. The old distance-only score could swap both hands once
            // (for instance when the owner was mis-latched), after which each track stayed near
            // the other hand's ring and the continuity term kept the swap forever.
            int sideLeft = -1, sideRight = -1;
            for (int i = 0; i < ringCount; i++) {
                if (bodyX[i] < -0.03f && (sideLeft < 0 || bodyX[i] < bodyX[sideLeft])) sideLeft = i;
                if (bodyX[i] > 0.03f && (sideRight < 0 || bodyX[i] > bodyX[sideRight])) sideRight = i;
            }
            if (sideLeft >= 0 && sideRight >= 0) {
                bestL = sideLeft;
                bestR = sideRight;
            } else {
                for (int a = 0; a < ringCount; a++) {
                    for (int b = 0; b < ringCount; b++) {
                        if (a == b) continue;
                        if (distance(world.get(a), world.get(b)) < 0.10f) continue;
                        float cost = 0f;
                        if (lp != null) cost += distance(lp, world.get(a));
                        else cost += 0.5f + (bodyX[a] < 0 ? 0f : 0.8f);
                        if (rp != null) cost += distance(rp, world.get(b));
                        else cost += 0.5f + (bodyX[b] > 0 ? 0f : 0.8f);
                        if (cost < bestCost) {
                            bestCost = cost;
                            bestL = a;
                            bestR = b;
                        }
                    }
                }
            }
            if (bestL >= 0) {
                if (confirmFix(false, world.get(bestL), atNs, now)) {
                    leftOptical.measure(world.get(bestL)[0], world.get(bestL)[1], world.get(bestL)[2],
                            atNs, fixes.get(bestL).cells, fixes.get(bestL).stereo,
                            fixes.get(bestL).radiusPx);
                }
                if (confirmFix(true, world.get(bestR), atNs, now)) {
                    rightOptical.measure(world.get(bestR)[0], world.get(bestR)[1], world.get(bestR)[2],
                            atNs, fixes.get(bestR).cells, fixes.get(bestR).stereo,
                            fixes.get(bestR).radiusPx);
                }
                taken[bestL] = true;
                taken[bestR] = true;
                measuredL = true;
                measuredR = true;
            }
        }
        // One ring in view: keep it on the SAME hand. Both controllers are usually powered, but
        // the camera often fits only one ring per frame (the other handle is edge-on or its LEDs
        // are blinking). The old nearest-track fallback let each hand claim that ring on
        // alternating frames, so both published positions chased the same moving spot and the
        // user saw drift on both controllers. Pixel continuity identifies the ring's controller;
        // a ring that does not continue the owned one is assigned by its side of the head frame.
        if (!measuredL && !measuredR && fixes.size() == 1) {
            RingFix fix = fixes.get(0);
            int owner = ringOwner;
            long ownerAge = now - ringOwnerNs;
            boolean sameRing = owner >= 0 && ownerAge >= 0 && ownerAge <= 2_000_000_000L
                    && (float) Math.hypot(fix.u - ringOwnerU, fix.v - ringOwnerV) < 60f;
            boolean ownerOnline = owner == 0 ? leftOnline : owner == 1 && rightOnline;
            int sideHand = bodyX[0] < 0 ? 0 : 1;
            boolean sideClear = Math.abs(bodyX[0]) >= 0.03f;
            int hand;
            // The head-frame side is PHYSICAL: a controller held on the left of the head cannot
            // become the right controller without crossing the centre line. Trust it over the
            // pixel owner. The owner is only pixel continuity, and on device it latched onto the
            // big (left) ring as R during an earlier two-ring frame; the owner then kept the
            // hands swapped for the whole session even though bodyX was clearly negative.
            if (sideClear) {
                hand = sideHand;
                if (sameRing && ownerOnline && owner != hand) {
                    ringOwner = -1;   // drop the stale owner; the ring changed hands
                }
            } else if (sameRing && ownerOnline) {
                hand = owner;
            } else {
                hand = sideHand;
            }
            if (!(hand == 0 ? leftOnline : rightOnline)) hand = 1 - hand;
            OpticalTrack track = hand == 0 ? leftOptical : rightOptical;
            OpticalTrack other = hand == 0 ? rightOptical : leftOptical;
            float[] w = world.get(0);
            boolean duplicate = other.valid(now) && distance(w, other.position(now)) < 0.10f;
            long assignDiagNs = System.nanoTime();
            if (assignDiagNs - lastAssignDiagNs > 2_000_000_000L) {
                lastAssignDiagNs = assignDiagNs;
                Log.i("CV10_ASSIGN", String.format(java.util.Locale.ROOT,
                        "one ring side=%.3f sideClear=%b owner=%d hand=%d%s",
                        bodyX[0], sideClear, owner, hand,
                        duplicate ? " DUP" : ""));
            }
            if (!duplicate && (hand == 0 ? leftOnline : rightOnline)
                    && confirmFix(hand == 1, w, atNs, now)) {
                track.measure(w[0], w[1], w[2], atNs, fix.cells, fix.stereo, fix.radiusPx);
                if (hand == 0) measuredL = true; else measuredR = true;
                ringOwner = hand;
                ringOwnerU = fix.u;
                ringOwnerV = fix.v;
                ringOwnerNs = now;
                taken[0] = true;
            }
        }
        // A hand keeps the ring it was following for a couple of seconds, even across the sparse
        // fix gaps. The old 150 ms window expired between fixes, so assignment fell back to the
        // image side and could swap the two rings - both controllers then teleported.
        for (int hand = 0; hand < 2; hand++) {
            boolean right = hand == 1;
            if (right ? measuredR : measuredL) continue;
            OpticalTrack track = right ? rightOptical : leftOptical;
            if (!(right ? rightOnline : leftOnline) || !track.recent(now)) continue;
            float[] here = track.position(now);
            int best = -1;
            // Nearest live track wins, but only within 12 cm: the two controllers are ~20 cm
            // apart, and the old 25 cm cap let the right track steal the LEFT controller's
            // ring after a single mis-assignment, which then kept both hands swapped.
            float bestDistance = 0.12f;
            for (int i = 0; i < fixes.size(); i++) {
                if (taken[i]) continue;
                float d = distance(world.get(i), here);
                if (d <= bestDistance) {
                    bestDistance = d;
                    best = i;
                }
            }
            if (best >= 0) {
                // One controller's ring must not feed both hands: if the other hand is already
                // tracking at this position, this fix is the same physical controller (this was
                // how the left hand used to latch onto the right controller's ring and park in
                // the centre of the view).
                OpticalTrack other = right ? leftOptical : rightOptical;
                if (other.valid(now) && distance(world.get(best), other.position(now)) < 0.10f) {
                    continue;
                }
                taken[best] = true;
                if (right) measuredR = true; else measuredL = true;
                float[] w = world.get(best);
                if (confirmFix(right, w, atNs, now)) {
                    track.measure(w[0], w[1], w[2], atNs, fixes.get(best).cells,
                            fixes.get(best).stereo, fixes.get(best).radiusPx);
                }
            }
        }
        // Rings without a live track go to the hand on their side of the view (left of centre
        // = left controller). Never flip to the other hand: with a single visible ring that
        // flipped it to whichever other hand happened to have a recent arm-model track, so both
        // controllers ended up published at the same ring position near the face.
        for (int i = 0; i < fixes.size(); i++) {
            if (taken[i]) continue;
            boolean left = bodyX[i] < 0;
            if (left ? measuredL : measuredR) continue;  // one fix per hand per frame
            if (!(left ? leftOnline : rightOnline)) continue;
            OpticalTrack other = left ? rightOptical : leftOptical;
            if (other.valid(now) && distance(world.get(i), other.position(now)) < 0.10f) {
                taken[i] = true;  // duplicate of the other hand's ring
                continue;
            }
            OpticalTrack track = left ? leftOptical : rightOptical;
            float[] w = world.get(i);
            if (confirmFix(left, w, atNs, now)) {
                track.measure(w[0], w[1], w[2], atNs, fixes.get(i).cells, fixes.get(i).stereo,
                        fixes.get(i).radiusPx);
            }
            taken[i] = true;
            if (left) measuredL = true; else measuredR = true;
        }

        if (now - lastOpticalDiagNs > t.poseLogMs * 1_000_000L) {
            lastOpticalDiagNs = now;
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < fixes.size(); i++) {
                RingFix f = fixes.get(i);
                float[] w = world.get(i);
                text.append(String.format(java.util.Locale.ROOT,
                        " [cells=%d r=%.0fpx cam=(%.2f,%.2f,%.2f) world=(%.2f,%.2f,%.2f)%s%s]",
                        f.cells, f.radiusPx, f.x, f.y, f.z, w[0], w[1], w[2],
                        f.stereo ? " ST" : "", taken[i] ? "" : " unassigned"));
            }
            Log.i("CV10_OPTICAL", "rings=" + fixes.size() + " stereo=" + stereoFixes
                    + " roll=" + t.camRoll + " points=" + n + text
                    + " L=" + opticalDiag(false, now) + " R=" + opticalDiag(true, now));
        }
    }

    /**
     * Cluster one camera's LED blobs into ring fits. The static-reflection mask is built from
     * camera0 and shared with camera1 (both planes see the same room), but only camera0 updates
     * it.
     */
    private static java.util.ArrayList<RingFix> collectRings(
            java.util.List<Cv10KitBlobDetector.Blob> blobs, Cv10KitPnp.Intrinsics k, Tunables t,
            StaticMask mask, float linkCells) {
        java.util.ArrayList<RingFix> fixes = new java.util.ArrayList<>();
        if (blobs == null || k == null) return fixes;
        java.util.ArrayList<Cv10KitBlobDetector.Blob> points = new java.util.ArrayList<>();
        for (Cv10KitBlobDetector.Blob b : blobs) {
            if (b.confidence < t.minConf) continue;
            if (mask != null && mask.isStatic(b)) continue;
            points.add(b);
        }
        int n = points.size();
        int[] label = new int[n];
        int[] stack = new int[n];
        java.util.Arrays.fill(label, -1);
        int clusters = 0;
        for (int i = 0; i < n; i++) {
            if (label[i] >= 0) continue;
            java.util.ArrayList<Cv10KitBlobDetector.Blob> group = new java.util.ArrayList<>();
            int top = 0;
            label[i] = clusters;
            stack[top++] = i;
            while (top > 0) {
                int j = stack[--top];
                group.add(points.get(j));
                Cv10KitBlobDetector.Blob a = points.get(j);
                for (int m = 0; m < n; m++) {
                    if (label[m] >= 0) continue;
                    Cv10KitBlobDetector.Blob c = points.get(m);
                    float dx = a.x - c.x, dy = a.y - c.y;
                    if (dx * dx + dy * dy <= linkCells * linkCells) {
                        label[m] = clusters;
                        stack[top++] = m;
                    }
                }
            }
            clusters++;
            RingFix fix = ringFix(group, k, t);
            if (fix != null) fixes.add(fix);
        }
        return fixes;
    }

    /** One circle hypothesis on a raw-spot frame. */
    private static final class CircleFit {
        final double cx, cy, r, residual;
        final int count;
        final boolean[] inliers;

        CircleFit(double cx, double cy, double r, double residual, int count, boolean[] inliers) {
            this.cx = cx;
            this.cy = cy;
            this.r = r;
            this.residual = residual;
            this.count = count;
            this.inliers = inliers;
        }
    }

    /**
     * Fit controller LED rings directly to the raw spots, several circles per frame.
     *
     * <p>Distance clustering cannot separate two rings whose dots happen to be close (the hands
     * often overlap in the image); single-linkage chains them into one cluster and neither ring
     * fits any more. Enumerating point triples (n is ~10-16, so a few hundred circles) and
     * scoring inliers is robust to that, and it also recovers a ring from a partial arc.
     */
    private static java.util.ArrayList<RingFix> findSpotRings(
            java.util.List<Cv10KitBlobDetector.Blob> blobs, Cv10KitPnp.Intrinsics k, Tunables t) {
        java.util.ArrayList<RingFix> fixes = new java.util.ArrayList<>();
        if (blobs == null || k == null) return fixes;
        int n = blobs.size();
        boolean[] used = new boolean[n];
        double focus = 0.5 * (k.fx + k.fy);
        for (int round = 0; round < 4; round++) {
            int remaining = 0;
            for (int i = 0; i < n; i++) {
                if (!used[i] && blobs.get(i).confidence >= t.minConf) remaining++;
            }
            if (remaining < 5) break;
            CircleFit best = bestCircle(blobs, used);
            if (best == null) break;
            for (int i = 0; i < n; i++) if (best.inliers[i]) used[i] = true;
            if (best.r < 10 || best.count < 5) continue;
            // A ring seen edge-on projects as an ellipse: the circle fit uses the mean radius,
            // which is far smaller than the true diameter, so the depth is overestimated (the
            // right controller's r=34 px fix put it at 0.33 m while the same ring at r=68 px
            // was 0.17 m). The inlier cloud's longest span is the projected diameter on its
            // major axis, so use the larger of the two radii for the depth.
            double span = 0;
            for (int a = 0; a < n; a++) {
                if (!best.inliers[a]) continue;
                for (int b = a + 1; b < n; b++) {
                    if (!best.inliers[b]) continue;
                    double dx = blobs.get(a).pixelX() - blobs.get(b).pixelX();
                    double dy = blobs.get(a).pixelY() - blobs.get(b).pixelY();
                    span = Math.max(span, Math.hypot(dx, dy));
                }
            }
            float effectiveRadius = (float) Math.max(best.r, span * 0.5);
            if (effectiveRadius > 200) effectiveRadius = 200;
            float z = (float) (focus * t.ringRadius * t.depthScale / effectiveRadius);
            // 0.12 m floor: a 150 px "ring" that spans BOTH controllers fits at 7-10 cm and
            // was locking the right hand inside the face. Real hands never get closer than
            // ~12 cm to the glasses; the tracked left ring sits at 0.13 m.
            if (z < 0.12f || z > 0.9f) continue;
            float u = (float) best.cx, v = (float) best.cy;
            // Allow the fitted centre to sit just outside the image: a ring on the right hand
            // is often clipped by camera0's right edge, and its true centre lies off-frame.
            if (u < -32 || u > Cv10KitReport.CAMERA_WIDTH + 32
                    || v < -32 || v > Cv10KitReport.CAMERA_HEIGHT + 32) continue;
            float x = (float) ((u - k.cx) / k.fx) * z;
            float y = (float) ((v - k.cy) / k.fy) * z;
            double roll = Math.toRadians(t.camRoll);
            float uprightX = (float) (x * Math.cos(roll) + y * Math.sin(roll));
            java.util.ArrayList<Cv10KitBlobDetector.Blob> inliers = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (best.inliers[i]) inliers.add(blobs.get(i));
            }
            fixes.add(new RingFix(x, y, z, u, v, uprightX, effectiveRadius, best.count, false,
                    inliers));
        }
        return fixes;
    }

    /** Best-supported circle through the unused spots; requires >=106 deg of arc coverage. */
    private static CircleFit bestCircle(java.util.List<Cv10KitBlobDetector.Blob> blobs,
                                        boolean[] used) {
        int n = blobs.size();
        CircleFit best = null;
        java.util.ArrayList<Double> angles = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (used[i]) continue;
            Cv10KitBlobDetector.Blob a = blobs.get(i);
            double ax = a.pixelX(), ay = a.pixelY();
            for (int j = i + 1; j < n; j++) {
                if (used[j]) continue;
                Cv10KitBlobDetector.Blob b = blobs.get(j);
                double bx = b.pixelX(), by = b.pixelY();
                for (int l = j + 1; l < n; l++) {
                    if (used[l]) continue;
                    Cv10KitBlobDetector.Blob c = blobs.get(l);
                    double cx = c.pixelX(), cy = c.pixelY();
                    double d = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by));
                    if (Math.abs(d) < 1e-3) continue;
                    double a2 = ax * ax + ay * ay, b2 = bx * bx + by * by, c2 = cx * cx + cy * cy;
                    double ux = (a2 * (by - cy) + b2 * (cy - ay) + c2 * (ay - by)) / d;
                    double uy = (a2 * (cx - bx) + b2 * (ax - cx) + c2 * (bx - ax)) / d;
                    double r = Math.hypot(ax - ux, ay - uy);
                    if (r < 10 || r > 240) continue;
                    double tol = Math.max(2.0, 0.04 * r);
                    boolean[] in = new boolean[n];
                    int count = 0;
                    double sum = 0;
                    for (int m = 0; m < n; m++) {
                        if (used[m]) continue;
                        Cv10KitBlobDetector.Blob p = blobs.get(m);
                        double dr = Math.abs(Math.hypot(p.pixelX() - ux, p.pixelY() - uy) - r);
                        if (dr <= tol) {
                            in[m] = true;
                            count++;
                            sum += dr * dr;
                        }
                    }
                    if (count < 5) continue;
                    double rms = Math.sqrt(sum / count);
                    if (rms > Math.max(2.5, 0.10 * r)) continue;
                    angles.clear();
                    for (int m = 0; m < n; m++) {
                        if (!in[m]) continue;
                        Cv10KitBlobDetector.Blob p = blobs.get(m);
                        angles.add(Math.atan2(p.pixelY() - uy, p.pixelX() - ux));
                    }
                    java.util.Collections.sort(angles);
                    double largestGap = 0;
                    for (int m = 0; m < angles.size(); m++) {
                        double cur = angles.get(m);
                        double next = m + 1 < angles.size() ? angles.get(m + 1) : angles.get(0) + 2 * Math.PI;
                        largestGap = Math.max(largestGap, next - cur);
                    }
                    // A controller held at the edge of the stereo FOV only shows a partial arc.
                    // The old 106 deg floor rejected it outright, so that hand fell back to the
                    // arm model (rotation only, position pinned). 50 deg still needs 5+ LEDs on
                    // a coherent circle; the PnP/assignment and stereo reprojection gates below
                    // reject wrong pairings.
                    if (2 * Math.PI - largestGap < Math.toRadians(50)) continue;
                    if (best == null || count > best.count
                            || (count == best.count && rms < best.residual)) {
                        best = new CircleFit(ux, uy, r, rms, count, in);
                    }
                }
            }
        }
        // Kasa algebraic least-squares fallback. Three-point RANSAC has very poor recall on a
        // short clipped arc: with only 5-7 spots along one side of a ring, almost no random
        // triple survives the rms gate (452/501 real push-pull frames found NO circle). A direct
        // algebraic fit uses every spot at once and recovers those arcs in one shot. Real capture
        // cam_1900: 6 spots -> center(577,224) r=67 rms=4.8 arc=216deg, a valid ring that RANSAC
        // missed entirely. Reject the degenerate near-collinear case (huge radius) via the same
        // r gate, and require a real inlier arc so a random cloud cannot become a false ring.
        if (best == null) {
            double sx = 0, sy = 0;
            int m = 0;
            for (int i = 0; i < n; i++) {
                if (used[i]) continue;
                sx += blobs.get(i).pixelX(); sy += blobs.get(i).pixelY(); m++;
            }
            if (m >= 5) {
                sx /= m; sy /= m;
                double suu = 0, svv = 0, suv = 0;
                for (int i = 0; i < n; i++) {
                    if (used[i]) continue;
                    double u = blobs.get(i).pixelX() - sx;
                    double v = blobs.get(i).pixelY() - sy;
                    suu += u * u; svv += v * v; suv += u * v;
                }
                // Kasa algebraic circle fit on centred coords: minimize ||u^2+v^2 + a u + b v||^2.
                // The unconstrained constant term is recovered by adding the mean squared radius
                // of the fitted centre, which makes this equivalent to the full 3-parameter fit
                // yet only needs a 2x2 solve (centred coords have zero first moments).
                double[][] ata2 = {{suu, suv}, {suv, svv}};
                double[] atb2 = new double[2];
                for (int i = 0; i < n; i++) {
                    if (used[i]) continue;
                    double u = blobs.get(i).pixelX() - sx;
                    double v = blobs.get(i).pixelY() - sy;
                    double q = u * u + v * v;
                    atb2[0] -= u * q;
                    atb2[1] -= v * q;
                }
                double det = ata2[0][0] * ata2[1][1] - ata2[0][1] * ata2[1][0];
                if (Math.abs(det) > 1e-9) {
                    double aa = (atb2[0] * ata2[1][1] - atb2[1] * ata2[0][1]) / det;
                    double bb = (ata2[0][0] * atb2[1] - ata2[1][0] * atb2[0]) / det;
                    double ux = sx - aa / 2, uy = sy - bb / 2;
                    double rad2 = (aa * aa + bb * bb) / 4;
                    for (int i = 0; i < n; i++) {
                        if (used[i]) continue;
                        double u = blobs.get(i).pixelX() - ux;
                        double v = blobs.get(i).pixelY() - uy;
                        rad2 += (u * u + v * v) / m;
                    }
                    double rad = Math.sqrt(Math.max(0, rad2));
                    if (rad >= 10 && rad <= 240) {
                        boolean[] in = new boolean[n];
                        int count = 0, sum = 0;
                        double tol = Math.max(3.5, 0.08 * rad);
                        for (int i = 0; i < n; i++) {
                            if (used[i]) continue;
                            double dr = Math.abs(Math.hypot(blobs.get(i).pixelX() - ux,
                                    blobs.get(i).pixelY() - uy) - rad);
                            if (dr <= tol) { in[i] = true; count++; sum += dr * dr; }
                        }
                        if (count >= 4) {
                            double rms = Math.sqrt((double) sum / count);
                            if (rms <= Math.max(4.0, 0.12 * rad)) {
                                angles.clear();
                                for (int i = 0; i < n; i++) {
                                    if (!in[i]) continue;
                                    angles.add(Math.atan2(blobs.get(i).pixelY() - uy,
                                            blobs.get(i).pixelX() - ux));
                                }
                                java.util.Collections.sort(angles);
                                double largestGap = 0;
                                for (int i = 0; i < angles.size(); i++) {
                                    double cur = angles.get(i);
                                    double next = i + 1 < angles.size()
                                            ? angles.get(i + 1) : angles.get(0) + 2 * Math.PI;
                                    largestGap = Math.max(largestGap, next - cur);
                                }
                                // With only 4 inliers a random cloud can span >50 deg, so require
                                // a long coherent arc for the weak case; 5+ inliers keep 50 deg.
                                double minArc = count <= 4 ? 140.0 : 50.0;
                                if (2 * Math.PI - largestGap >= Math.toRadians(minArc)) {
                                    best = new CircleFit(ux, uy, rad, rms, count, in);
                                }
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * One LED ring fitted as an ellipse. A controller ring tilted relative to the camera
     * projects as an ellipse, not a circle: on device the near ring's spots span 145x174 px
     * (ratio 0.83), so a circle fit either misses half the LEDs or latches onto a mixture of
     * both controllers' dots. The ellipse's major semi-axis is also the tilt-invariant depth
     * cue: major = f * R / z.
     */
    private static final class EllipseFit {
        final double cx, cy, a, b, angle, rms;

        EllipseFit(double cx, double cy, double a, double b, double angle, double rms) {
            this.cx = cx;
            this.cy = cy;
            this.a = a;
            this.b = b;
            this.angle = angle;
            this.rms = rms;
        }
    }

    /**
     * Fit the visible controller rings as ellipses. The two controllers' rings appear as two
     * compact point groups; splitting them along the axis with the clearest 1D gap keeps one
     * controller's dots out of the other's fit, which a single global circle cannot do.
     */
    private static java.util.ArrayList<RingFix> findEllipseRings(
            java.util.List<Cv10KitBlobDetector.Blob> blobs, Cv10KitPnp.Intrinsics k, Tunables t) {
        java.util.ArrayList<RingFix> fixes = new java.util.ArrayList<>();
        if (blobs == null || k == null) return fixes;
        java.util.ArrayList<Cv10KitBlobDetector.Blob> pts = new java.util.ArrayList<>();
        for (Cv10KitBlobDetector.Blob b : blobs) {
            if (b.confidence >= t.minConf) pts.add(b);
        }
        if (pts.size() < 5) return fixes;
        double focus = 0.5 * (k.fx + k.fy);
        java.util.List<java.util.List<Cv10KitBlobDetector.Blob>> groups = splitRingClusters(pts);
        long ringDiagNs = System.nanoTime();
        boolean ringDiag = ringDiagNs - lastRingDiagNs > 2_000_000_000L;
        if (ringDiag) {
            lastRingDiagNs = ringDiagNs;
            StringBuilder sizes = new StringBuilder();
            for (java.util.List<Cv10KitBlobDetector.Blob> g : groups) sizes.append(' ').append(g.size());
            Log.i("CV10_RING_DIAG", "pts=" + pts.size() + " groups=" + groups.size() + " n=" + sizes);
        }
        for (java.util.List<Cv10KitBlobDetector.Blob> group : groups) {
            EllipseFit e = fitEllipse(group);
            if (e == null) {
                if (ringDiag) {
                    StringBuilder xs = new StringBuilder();
                    for (Cv10KitBlobDetector.Blob b : group) {
                        if (xs.length() > 0) xs.append(' ');
                        xs.append(String.format(java.util.Locale.ROOT, "(%.0f,%.0f)",
                                b.pixelX(), b.pixelY()));
                    }
                    Log.i("CV10_RING_DIAG", "fit=null n=" + group.size() + " " + xs);
                }
                continue;
            }
            // The CV10 ring is horizontal around the grip, so a naturally held controller
            // projects it almost edge-on (b/a well below the old 0.3 floor, often ~0.1).
            // Its major axis still gives the true depth, so accept thin ellipses down to 0.10
            // and small far rings down to 12 px.
            if (e.a < 12 || e.a > 200 || e.b / e.a < 0.10) {
                if (ringDiag) {
                    Log.i("CV10_RING_DIAG", String.format(java.util.Locale.ROOT,
                            "reject ab n=%d center=(%.0f,%.0f) a=%.1f b=%.1f ratio=%.2f",
                            group.size(), e.cx, e.cy, e.a, e.b, e.b / e.a));
                }
                continue;
            }
            double gap = ellipseGapDeg(e, group);
            // A real ring's visible arc has one gap (the far side); a fit through points of
            // two different rings wraps the ellipse around the space between them and shows
            // two or three large gaps instead. An edge-on ring clipped by the frame edge can
            // leave only ~130 deg visible, so allow up to a 230 deg gap.
            if (gap > 230.0) {
                if (ringDiag) {
                    Log.i("CV10_RING_DIAG", String.format(java.util.Locale.ROOT,
                            "reject gap n=%d a=%.1f ratio=%.2f gap=%.0f",
                            group.size(), e.a, e.b / e.a, gap));
                }
                continue;
            }
            float z = (float) (focus * t.ringRadius * t.depthScale / e.a);
            if (z < 0.10f || z > 1.1f) {
                if (ringDiag) {
                    Log.i("CV10_RING_DIAG", String.format(java.util.Locale.ROOT,
                            "reject z n=%d a=%.1f z=%.3f focus=%.0f",
                            group.size(), e.a, z, focus));
                }
                continue;
            }
            float u = (float) e.cx, v = (float) e.cy;
            if (u < -32 || u > Cv10KitReport.CAMERA_WIDTH + 32
                    || v < -32 || v > Cv10KitReport.CAMERA_HEIGHT + 32) continue;
            float x = (float) ((u - k.cx) / k.fx) * z;
            float y = (float) ((v - k.cy) / k.fy) * z;
            double roll = Math.toRadians(t.camRoll);
            float uprightX = (float) (x * Math.cos(roll) + y * Math.sin(roll));
            fixes.add(new RingFix(x, y, z, u, v, uprightX, (float) e.a, group.size(), false,
                    new java.util.ArrayList<>(group)));
            long diag = System.nanoTime();
            if (diag - lastEllipseDiagNs > 2_000_000_000L) {
                lastEllipseDiagNs = diag;
                Log.i("CV10_ELLIPSE", String.format(java.util.Locale.ROOT,
                        "ring center=(%.0f,%.0f) a=%.1f b=%.1f ratio=%.2f z=%.3f n=%d gap=%.0f rms=%.1f",
                        e.cx, e.cy, e.a, e.b, e.b / e.a, z, group.size(), gap, e.rms));
            }
        }
        return fixes;
    }

    /**
     * Split the spots into at most two ring groups using the axis (image x or y) whose 1D
     * k-means split has the cleanest, widest gap. Returns one group when the points do not
     * separate cleanly, which then lets the ellipse fit reject a mixed ring on its own.
     */
    private static java.util.List<java.util.List<Cv10KitBlobDetector.Blob>> splitRingClusters(
            java.util.ArrayList<Cv10KitBlobDetector.Blob> pts) {
        java.util.List<java.util.List<Cv10KitBlobDetector.Blob>> best = null;
        double bestScore = -1;
        for (int axis = 0; axis < 2; axis++) {
            double[] v = new double[pts.size()];
            double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
            for (int i = 0; i < pts.size(); i++) {
                Cv10KitBlobDetector.Blob b = pts.get(i);
                v[i] = axis == 0 ? b.pixelX() : b.pixelY();
                lo = Math.min(lo, v[i]);
                hi = Math.max(hi, v[i]);
            }
            double c0 = lo, c1 = hi;
            int[] label = new int[v.length];
            for (int it = 0; it < 20; it++) {
                double s0 = 0, s1 = 0;
                int n0 = 0, n1 = 0;
                for (int i = 0; i < v.length; i++) {
                    label[i] = Math.abs(v[i] - c0) <= Math.abs(v[i] - c1) ? 0 : 1;
                    if (label[i] == 0) { s0 += v[i]; n0++; } else { s1 += v[i]; n1++; }
                }
                if (n0 == 0 || n1 == 0) break;
                double m0 = s0 / n0, m1 = s1 / n1;
                if (Math.abs(m0 - c0) < 1e-3 && Math.abs(m1 - c1) < 1e-3) break;
                c0 = m0;
                c1 = m1;
            }
            int n0 = 0, n1 = 0;
            double g0max = -Double.MAX_VALUE, g1min = Double.MAX_VALUE;
            double mean = 0;
            for (int i = 0; i < v.length; i++) {
                mean += v[i];
                if (label[i] == 0) { n0++; g0max = Math.max(g0max, v[i]); }
                else { n1++; g1min = Math.min(g1min, v[i]); }
            }
            if (n0 < 5 || n1 < 5) continue;
            // Only a split with a real empty gap between the two groups can be two rings; a
            // single ring's own x/y spread has interleaved points and fails this.
            if (!(g0max < g1min)) continue;
            mean /= v.length;
            double total = 0, within = 0;
            double m0 = 0, m1 = 0;
            for (int i = 0; i < v.length; i++) {
                if (label[i] == 0) m0 += v[i]; else m1 += v[i];
            }
            m0 /= n0;
            m1 /= n1;
            for (int i = 0; i < v.length; i++) {
                double d = v[i] - mean;
                total += d * d;
                double w = v[i] - (label[i] == 0 ? m0 : m1);
                within += w * w;
            }
            double score = total > 1e-9 ? 1.0 - within / total : 0;
            if (score > bestScore) {
                bestScore = score;
                java.util.ArrayList<Cv10KitBlobDetector.Blob> a0 = new java.util.ArrayList<>();
                java.util.ArrayList<Cv10KitBlobDetector.Blob> a1 = new java.util.ArrayList<>();
                for (int i = 0; i < v.length; i++) {
                    if (label[i] == 0) a0.add(pts.get(i)); else a1.add(pts.get(i));
                }
                java.util.List<java.util.List<Cv10KitBlobDetector.Blob>> groups =
                        new java.util.ArrayList<>();
                groups.add(a0);
                groups.add(a1);
                best = groups;
            }
        }
        java.util.List<java.util.List<Cv10KitBlobDetector.Blob>> out = new java.util.ArrayList<>();
        if (best != null && bestScore >= 0.55) {
            out.addAll(best);
        } else {
            out.add(pts);
        }
        return out;
    }

    /** Least-squares ellipse (x^2 + Bxy + Cy^2 + Dx + Ey + F = 0) with one outlier trim. */
    private static EllipseFit fitEllipse(java.util.List<Cv10KitBlobDetector.Blob> pts) {
        EllipseFit fit = fitEllipseOnce(pts);
        if (fit == null) {
            // One stray spot (a reflection or an LED from the other controller) turns the
            // direct conic into a hyperbola or drags its residual over the gate before the
            // outlier trim can run. Leave each spot out once; a real ring's fit survives.
            for (int drop = 0; drop < pts.size() && fit == null; drop++) {
                java.util.ArrayList<Cv10KitBlobDetector.Blob> subset = new java.util.ArrayList<>(pts);
                subset.remove(drop);
                fit = fitEllipseOnce(subset);
                if (fit != null) pts = subset;
            }
            if (fit == null) return null;
        }
        double gate = Math.max(3.0, 0.06 * fit.a);
        java.util.ArrayList<Cv10KitBlobDetector.Blob> kept = new java.util.ArrayList<>();
        for (Cv10KitBlobDetector.Blob b : pts) {
            if (ellipseDistance(fit, b) <= gate) kept.add(b);
        }
        if (kept.size() >= 5 && kept.size() < pts.size()) {
            EllipseFit refined = fitEllipseOnce(kept);
            if (refined != null) return refined;
        }
        return fit;
    }

    private static EllipseFit fitEllipseOnce(java.util.List<Cv10KitBlobDetector.Blob> pts) {
        if (pts == null || pts.size() < 5) return null;
        // Fit in NORMALIZED coordinates (zero mean, unit RMS radius). The old code fitted
        // x^2 + Bxy + Cy^2 + Dx + Ey + F = 0 on raw pixels with the x^2 coefficient pinned
        // to 1. That conic form is orientation-dependent: an edge-on ring whose major axis
        // is near-vertical has almost no x-spread, so the x^2 term collapses, den = 4C-B^2
        // goes <= 0 and a perfectly valid ring is rejected as "not an ellipse". Real captures
        // showed 48/123 push-pull groups lost exactly this way. Normalizing makes the point
        // cloud isotropic so no orientation is singular; we map the conic back afterwards.
        double mx = 0, my = 0;
        for (Cv10KitBlobDetector.Blob b : pts) { mx += b.pixelX(); my += b.pixelY(); }
        mx /= pts.size();
        my /= pts.size();
        double ss = 0;
        for (Cv10KitBlobDetector.Blob b : pts) {
            double dx = b.pixelX() - mx, dy = b.pixelY() - my;
            ss += dx * dx + dy * dy;
        }
        double scale = Math.sqrt(ss / pts.size());
        if (scale < 1e-6) return null;
        double[][] ata = new double[5][5];
        double[] atb = new double[5];
        for (Cv10KitBlobDetector.Blob b : pts) {
            double x = (b.pixelX() - mx) / scale;
            double y = (b.pixelY() - my) / scale;
            double[] row = {x * y, y * y, x, y, 1.0};
            for (int i = 0; i < 5; i++) {
                atb[i] += row[i] * -x * x;
                for (int j = 0; j < 5; j++) ata[i][j] += row[i] * row[j];
            }
        }
        double[] sol = solveLinear5(ata, atb);
        if (sol == null) return null;
        // Normalized conic: X^2 + B'XY + C'Y^2 + D'X + E'Y + F' = 0 with X=(x-mx)/s, Y=(y-my)/s.
        // Expanding and multiplying by s^2 gives raw-pixel coefficients below (x^2 coeff = 1).
        double Bn = sol[0], Cn = sol[1], Dn = sol[2], En = sol[3], Fn = sol[4];
        double bq = Bn;
        double cq = Cn;
        double dq = -2 * mx - Bn * my + Dn * scale;
        double eq = -Bn * mx - 2 * Cn * my + En * scale;
        double fq = mx * mx + Bn * mx * my + Cn * my * my
                - Dn * scale * mx - En * scale * my + Fn * scale * scale;
        double den = 4 * cq - bq * bq;
        if (den <= 1e-12) return null;  // not an ellipse
        double cx = (bq * eq - 2 * cq * dq) / den;
        double cy = (bq * dq - 2 * eq) / den;
        double val = cx * cx + bq * cx * cy + cq * cy * cy + dq * cx + eq * cy + fq;
        if (!(val < 0)) return null;    // empty conic
        double tr = 1 + cq;
        double det = cq - bq * bq / 4;
        double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
        double l1 = tr / 2 + disc, l2 = tr / 2 - disc;
        if (l1 <= 1e-12 || l2 <= 1e-12) return null;
        double a = Math.sqrt(-val / l1), b = Math.sqrt(-val / l2);
        if (a < b) { double tmp = a; a = b; b = tmp; }
        // Edge-on rings project with b/a near 0.1; requiring 0.2 rejected every natural grip.
        if (!(a >= 12 && a <= 220) || b / a < 0.10) return null;
        if (cx < -80 || cx > 720 || cy < -80 || cy > 560) return null;
        double angle = 0.5 * Math.atan2(bq, 1 - cq);
        EllipseFit fit = new EllipseFit(cx, cy, a, b, angle, 0);
        double sum = 0;
        for (Cv10KitBlobDetector.Blob p : pts) {
            double d = ellipseDistance(fit, p);
            sum += d * d;
        }
        double rms = Math.sqrt(sum / pts.size());
        // A fixed 5 px gate rejects real 5-8 spot arcs whose blob centroids carry a few px of
        // noise; allow a scale-relative residual so a 40 px ring tolerates ~4 px but a 90 px
        // ring tolerates ~9 px. Wrong-ring fits still fail the gap/center/z gates downstream.
        if (rms > Math.max(4.0, 0.12 * a)) return null;
        return new EllipseFit(cx, cy, a, b, angle, rms);
    }

    /** Approximate geometric distance from a pixel to the fitted ellipse. */
    private static double ellipseDistance(EllipseFit e, Cv10KitBlobDetector.Blob b) {
        double dx = b.pixelX() - e.cx, dy = b.pixelY() - e.cy;
        double c = Math.cos(e.angle), s = Math.sin(e.angle);
        double u = c * dx + s * dy;
        double v = -s * dx + c * dy;
        double f = (u * u) / (e.a * e.a) + (v * v) / (e.b * e.b) - 1.0;
        double gu = 2.0 * u / (e.a * e.a);
        double gv = 2.0 * v / (e.b * e.b);
        double gx = c * gu - s * gv;
        double gy = s * gu + c * gv;
        return Math.abs(f) / Math.max(1e-9, Math.hypot(gx, gy));
    }

    /** Largest angular gap (degrees) between consecutive inlier directions around the centre. */
    private static double ellipseGapDeg(EllipseFit e,
                                        java.util.List<Cv10KitBlobDetector.Blob> pts) {
        if (pts.isEmpty()) return 360;
        double[] angles = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) {
            Cv10KitBlobDetector.Blob b = pts.get(i);
            angles[i] = Math.atan2(b.pixelY() - e.cy, b.pixelX() - e.cx);
        }
        java.util.Arrays.sort(angles);
        double largest = 0;
        for (int i = 0; i < angles.length; i++) {
            double next = i + 1 < angles.length ? angles[i + 1] : angles[0] + 2 * Math.PI;
            largest = Math.max(largest, next - angles[i]);
        }
        return Math.toDegrees(largest);
    }

    /** Solve a 5x5 linear system by Gaussian elimination with partial pivoting. */
    private static double[] solveLinear5(double[][] a, double[] b) {
        int n = 5;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) {
                if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            }
            if (Math.abs(m[pivot][col]) < 1e-12) return null;
            if (pivot != col) {
                double[] tmp = m[pivot];
                m[pivot] = m[col];
                m[col] = tmp;
            }
            double inv = 1.0 / m[col][col];
            for (int j = col; j <= n; j++) m[col][j] *= inv;
            for (int row = 0; row < n; row++) {
                if (row == col) continue;
                double f = m[row][col];
                if (f == 0) continue;
                for (int j = col; j <= n; j++) m[row][j] -= f * m[col][j];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }

    /**
     * Replace each camera0 ring's monocular depth with a disparity-triangulated position.
     *
     * <p>A true same-ring pair must intersect at a physical hand distance (0.15-1.0 m) and its
     * triangulated point must reproject onto the camera1 ring centre; the apparent radius ratio
     * is a second, view-angle-tolerant gate (the kit cameras are twisted ~45 deg, so they are
     * not rectified). Matching is greedy one-to-one by score, so two hands' rings cannot claim
     * the same camera1 ring.
     */
    private static int applyStereoDepth(java.util.ArrayList<RingFix> fixes0,
                                        java.util.ArrayList<RingFix> fixes1,
                                        Cv10KitPnp.Intrinsics k0, Cv10KitPnp.Intrinsics k1,
                                        Cv10KitStereoPnp.RelativePose rel, Tunables t) {
        if (fixes0.isEmpty() || fixes1.isEmpty()) return 0;
        boolean[] used1 = new boolean[fixes1.size()];
        int matched = 0;
        for (int i = 0; i < fixes0.size(); i++) {
            RingFix f0 = fixes0.get(i);
            if (f0.stereo) continue;   // already has an LED-level disparity depth
            int best = -1;
            double bestScore = Double.MAX_VALUE;
            double[] bestPoint = null;
            for (int j = 0; j < fixes1.size(); j++) {
                if (used1[j]) continue;
                RingFix f1 = fixes1.get(j);
                double[] point = Cv10KitStereoPnp.triangulatePoint(
                        f0.u, f0.v, f1.u, f1.v, k0, k1, rel);
                if (point == null) continue;
                double error = Cv10KitStereoPnp.reprojectionError(point, f1.u, f1.v, k1, rel);
                if (!(error <= 16.0)) continue;
                // With the ring radius calibrated (R=0.087), a true pair's triangulated depth
                // also agrees with the depth implied by the ring size. A mismatch (seen on
                // device: stereo 0.17 m for a ring whose mono depth is 0.30 m) is a wrong
                // cam0/cam1 pairing and would briefly shrink the model.
                double focus = 0.5 * (k0.fx + k0.fy);
                double monoZ = focus * t.ringRadius * t.depthScale / f0.radiusPx;
                if (point[2] < 0.7 * monoZ || point[2] > 1.5 * monoZ) continue;
                double ratio = f1.radiusPx / f0.radiusPx;
                if (ratio < 0.4 || ratio > 2.0) continue;
                double score = error + 20.0 * Math.abs(Math.log(ratio));
                if (score < bestScore) {
                    bestScore = score;
                    best = j;
                    bestPoint = point;
                }
            }
            if (best >= 0) {
                used1[best] = true;
                fixes0.set(i, f0.withPosition(bestPoint[0], bestPoint[1], bestPoint[2], t.camRoll));
                matched++;
            }
        }
        return matched;
    }

    /**
     * A hand that is not currently tracking must see the same ring twice within 12 s and
     * 0.25 m before the absolute tracker acquires it. The window is this wide because the
     * device log shows ring fixes arriving only every 4-20 s (a tilted ring's LED arc is
     * detectable on very few short-exposure frames), so the old 1.5 s confirmation could
     * never complete: both hands stayed L=none R=none while a ring was clearly in view.
     * On LED frames a repeat cannot come from room reflections, so a wide window is safe.
     * Hands with a live track bypass the gate and keep the innovation filter instead.
     */
    private static boolean confirmFix(boolean right, float[] world, long atNs, long now) {
        // Only a fix that continues a LIVE track may update without confirmation.
        if ((right ? rightOptical : leftOptical).live(now)) return true;
        PendingFix pending = right ? pendingRightFix : pendingLeftFix;
        long gap = atNs - pending.atNs;
        if (pending.valid && gap > 0 && gap <= 12_000_000_000L) {
            float dx = world[0] - pending.x, dy = world[1] - pending.y, dz = world[2] - pending.z;
            if (dx * dx + dy * dy + dz * dz <= 0.25f * 0.25f) {
                pending.valid = false;
                return true;
            }
        }
        pending.valid = true;
        pending.x = world[0];
        pending.y = world[1];
        pending.z = world[2];
        pending.atNs = atNs;
        return false;
    }

    /** Published optical state of one hand, for the periodic diagnostic log. */
    private static String opticalDiag(boolean right, long now) {
        OpticalTrack track = right ? rightOptical : leftOptical;
        if (!track.valid(now)) return "none";
        float[] p = track.position(now);
        return String.format(java.util.Locale.ROOT, "(%.2f,%.2f,%.2f) v=%.2f age=%dms cells=%d",
                p[0], p[1], p[2], track.speed(), (now - track.lastMeasureNs) / 1_000_000, track.cells());
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicReference<Cv10KitReport.StereoFrame> stereo = new AtomicReference<>();
    private Cv10KitCamera camera;
    private Cv10KitV4l2 v4l2;
    private boolean v4l2Failed = true; // X4000: probing /dev/video wedges raw UVC; skip it
    private UsbDevice kit;
    private Thread worker;
    private volatile String cameraFailure;
    // debug.cv10.dump_hid=1 writes every raw locator/hand HID report (hex) with its arrival
    // time, so the physical 6DoF IMU stream can be replayed offline. Polled at 1 Hz.
    private java.io.BufferedWriter hidDump;
    private boolean hidDumpOn;
    private long lastHidDumpCheckNs, hidDumpFlushNs;

    private void dumpHid(byte[] report, long arrival) {
        try {
            if (hidDump == null) {
                java.io.File file = new java.io.File(getFilesDir(),
                        "hid_" + System.currentTimeMillis() + ".txt");
                hidDump = new java.io.BufferedWriter(new java.io.FileWriter(file));
                Log.i("CV10_HID_DUMP", "writing " + file);
            }
            StringBuilder text = new StringBuilder(report.length * 2 + 24);
            text.append(arrival).append(' ').append(report.length).append(' ');
            for (byte value : report) {
                text.append(Character.forDigit((value >> 4) & 0xf, 16));
                text.append(Character.forDigit(value & 0xf, 16));
            }
            text.append('\n');
            hidDump.write(text.toString());
            if (arrival - hidDumpFlushNs > 500_000_000L) {
                hidDumpFlushNs = arrival;
                hidDump.flush();
            }
        } catch (Throwable failure) {
            closeHidDump();
        }
    }

    private void closeHidDump() {
        if (hidDump != null) {
            try {
                hidDump.close();
            } catch (Throwable ignored) {
                // best effort
            }
            hidDump = null;
        }
    }

    /**
     * Orientation of the locator from its own gyroscope and accelerometer, body to world with
     * world +Z along gravity. Stand-in head pose for the optical hand tracker on devices where
     * the stock head SLAM module cannot run: the hands stay 6DoF relative to the locator while
     * the head keeps its USB-IMU 3DoF.
     */
    private static final class RigOrientation {
        // Written by the tracking worker, read by the native controller thread via readHand().
        private volatile float x, y, z, w = 1f;
        private long lastNs;
        // Per-instance diagnostic throttle: a single static one made left/right hands share a
        // 500 ms slot, so the log always showed whichever hand happened to print first (often
        // the still one) and hid the moving hand's gyro data.
        private long gyroDiagNs;
        private String side = "?";
        // Last linear acceleration in the world frame with gravity removed (m/s^2), for the
        // VIO predictor. Written together with the quaternion so both stay time-consistent.
        private volatile float axWorld, ayWorld, azWorld;
        // Gyroscope zero bias, learned only while stationary (Huawei VrPoseState / Gyro_Cali
        // approach: sf_steady_detection + sf_update_gyro_offset). A constant gyro bias, when
        // integrated, tilts q over time; the tilted q then leaves a residual "gravity" in the
        // world-frame accel which the VIO integrates into position drift. Learning/cancelling
        // the bias at rest is the upstream fix for that drift.
        private float gxBias, gyBias, gzBias;
        // Accelerometer zero offset, BODY frame (learned while motionless, see integrate()).
        private float accBiasX, accBiasY, accBiasZ;
        private float lastAx, lastAy, lastAz;
        private int steadyFrames;
        // Second, much faster bias path for the kit: a gyro that keeps reporting the SAME
        // non-zero vector with essentially no variance, while the accelerometer reads pure
        // gravity, is showing its zero-rate offset — a real hand never holds one exact rate
        // for a fifth of a second. The slow steady-state EMA above only cancels ~90 % of it,
        // and the leftover 0.005 rad/s is what still shows up as ~18 deg/min of yaw drift.
        private float gyroMeanX, gyroMeanY, gyroMeanZ;
        private float gyroDevAvg;
        private int biasLockFrames;
        private boolean biasLocked;
        // A controller that is powered off can keep streaming an unchanged IMU payload. The
        // HID arrival stays fresh, so inputFresh alone cannot detect it; integrating the frozen
        // gyro vector spins the controller. Track identical consecutive payloads instead.
        private float lastRawAx, lastRawAy, lastRawAz, lastRawGx, lastRawGy, lastRawGz;
        private int frozenImuSamples;
        private boolean imuFrozen;
        // Last sample had a plausible accelerometer magnitude (not a stream of zeros).
        private volatile boolean signalValid;
        // Bias-corrected body angular velocity in world frame, for display-time prediction.
        private volatile float wxWorld, wyWorld, wzWorld;
        // Self-calibrating geomagnetic yaw fusion (OEM GpeAhrs equivalent), one per hand. Created
        // lazily only when debug.cv10.mag_yaw=1 so the default path is byte-for-byte unchanged.
        private Cv10KitMagYawFuser magFuser;
        // OEM per-device IMU calibration for this rig, configured once from the parsed HID
        // calibration. Null means uncalibrated (no calibration data or switch off) -> raw pass-through.
        private Cv10KitImuCalibrator imuCal;

        /** Attach the parsed OEM IMU calibration; disabled or null calibration leaves raw path. */
        void configureImuCalibration(Cv10KitCalibration.ImuCalibration cal, boolean enabled) {
            if (!enabled || cal == null) { imuCal = null; return; }
            imuCal = new Cv10KitImuCalibrator(cal.gyroScale, cal.gyroMisalignment, cal.gyroBias,
                    cal.accelScale, cal.accelMisalignment, cal.accelBias, cal.gyroToAccel);
        }

        void integrate(Cv10KitReport.Head sample) {
            integrate(sample.deviceNs, sample.ax, sample.ay, sample.az, sample.gx, sample.gy, sample.gz);
        }

        /** Integrate a controller hand's IMU (same body-frame acc/gyro as the locator head). */
        void integrate(Cv10KitReport.Hand sample) {
            // Log the raw magnetometer words occasionally: Huawei's PoseWithMagCalibration uses
            // them for yaw, but the HID field is unsigned with an undocumented scale. We need
            // real values before deciding whether a yaw correction is safe on this kit.
            long magDiagNs = System.nanoTime();
            if (magDiagNs - lastMagDiagNs > 2_000_000_000L) {
                lastMagDiagNs = magDiagNs;
                double mx = sample.mx, my = sample.my, mz = sample.mz;
                Log.i("CV10_MAG_RAW", String.format(java.util.Locale.ROOT,
                        "raw=(%d,%d,%d) len=%.0f", sample.mx, sample.my, sample.mz,
                        Math.sqrt(mx * mx + my * my + mz * mz)));
            }
            long nowDiag = System.nanoTime();
            if (nowDiag - gyroDiagNs > 500_000_000L) {
                gyroDiagNs = nowDiag;
                Log.i("CV10_GYRO_RAW", side + String.format(java.util.Locale.ROOT,
                        " gyro=(%.3f,%.3f,%.3f) mag=%.3f acc=(%.2f,%.2f,%.2f) bias=(%.4f,%.4f,%.4f) dev=%.4f lock=%d clock=%d",
                        sample.gx, sample.gy, sample.gz,
                        Math.sqrt(sample.gx * sample.gx + sample.gy * sample.gy + sample.gz * sample.gz),
                        sample.ax, sample.ay, sample.az,
                        gxBias, gyBias, gzBias, gyroDevAvg, biasLockFrames, sample.deviceNs));
            }
            integrate(sample.deviceNs, sample.ax, sample.ay, sample.az, sample.gx, sample.gy, sample.gz);

            // Optional self-calibrating geomagnetic yaw fusion (OEM ComplementaryFilter::GpeAhrs).
            // ON by default (OEM PC fuses the compass too); set debug.cv10.mag_yaw=0 to disable.
            // It removes the residual ~18 deg/min yaw drift that gyro-only integration leaves,
            // by observing the raw compass words (hard/soft-iron self-calibrated online — no
            // fixed scale needed) and applying a small, gated correction ONLY while the hand is
            // still and the field is sane. Everything below is skipped when the switch is off.
            if (tune.magYawFusion) {
                if (magFuser == null) {
                    magFuser = new Cv10KitMagYawFuser(tune.magYawWarmup, tune.magYawStillRad,
                            tune.magYawMaxRate, 0.70f, 1.30f);
                }
                magFuser.setSign(tune.magYawSign);
                magFuser.observe(sample.mx, sample.my, sample.mz);
                long dtNs = sample.deviceNs - lastMagYawNs;
                lastMagYawNs = sample.deviceNs;
                if (dtNs > 0 && dtNs <= 100_000_000L) {
                    float rate = magFuser.correction(x, y, z, w,
                            sample.mx, sample.my, sample.mz,
                            sample.gx, sample.gy, sample.gz);
                    if (rate != 0f) {
                        float a = rate * dtNs * 1e-9f; // world-Y rotation (rad) for this step; dtNs is ns
                        float[] q = quatMul(0f, (float) Math.sin(a * 0.5f), 0f,
                                (float) Math.cos(a * 0.5f), x, y, z, w);
                        float n = (float) Math.sqrt(q[0]*q[0]+q[1]*q[1]+q[2]*q[2]+q[3]*q[3]);
                        if (n > 1e-6f && Float.isFinite(n)) {
                            x = q[0]/n; y = q[1]/n; z = q[2]/n; w = q[3]/n;
                        }
                    }
                }
            }
        }

        private long lastMagYawNs;

        private void integrate(long deviceNs, float ax, float ay, float az,
                               float gx, float gy, float gz) {
            // Apply the OEM per-device IMU calibration first so every downstream stage
            // (gravity check, gyro zero-bias learning, Mahony tilt, display prediction) sees
            // the same compensated values the stock SDK modules use internally.
            if (imuCal != null) {
                float[] c = imuCal.accel(ax, ay, az); ax = c[0]; ay = c[1]; az = c[2];
                c = imuCal.gyro(gx, gy, gz); gx = c[0]; gy = c[1]; gz = c[2];
            }
            float norm = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            signalValid = norm > 3f;
            long dtNs = deviceNs - lastNs;
            if (lastNs == 0) {
                if (norm > 5f) alignUp(ax / norm, ay / norm, az / norm);
                lastNs = deviceNs;
                return;
            }
            lastNs = deviceNs;
            if (dtNs <= 0 || dtNs > 50_000_000L) return;
            float rawDelta = (float) Math.sqrt(
                    (ax-lastRawAx)*(ax-lastRawAx) + (ay-lastRawAy)*(ay-lastRawAy) + (az-lastRawAz)*(az-lastRawAz) +
                    (gx-lastRawGx)*(gx-lastRawGx) + (gy-lastRawGy)*(gy-lastRawGy) + (gz-lastRawGz)*(gz-lastRawGz));
            lastRawAx = ax; lastRawAy = ay; lastRawAz = az;
            lastRawGx = gx; lastRawGy = gy; lastRawGz = gz;
            // ~50 ms of nearly identical IMU means the firmware is replaying a stale payload.
            frozenImuSamples = rawDelta < 0.02f ? Math.min(frozenImuSamples + 1, 10000) : 0;
            imuFrozen = frozenImuSamples > 50;
            float dt = dtNs * 1e-9f;
            // Steady-state detection: near-1g accel with little frame-to-frame change AND a
            // small gyro magnitude means the rig is at rest. Learn the gyro zero bias slowly
            // only in that state (Huawei Gyro_Cali: sf_steady_detection + update_gyro_offset).
            boolean accelIsGravity = norm > 8.3f && norm < 11.3f;
            float accDelta = (float) Math.sqrt((ax-lastAx)*(ax-lastAx) +
                    (ay-lastAy)*(ay-lastAy) + (az-lastAz)*(az-lastAz));
            lastAx = ax; lastAy = ay; lastAz = az;
            float gyroMag = (float) Math.sqrt(gx*gx + gy*gy + gz*gz);
            // Constant-vector bias lock. Track how much the gyro wanders around its own
            // running mean: near zero variance means the reading is a fixed offset, not motion.
            float kMean = 0.02f;
            gyroMeanX += kMean * (gx - gyroMeanX);
            gyroMeanY += kMean * (gy - gyroMeanY);
            gyroMeanZ += kMean * (gz - gyroMeanZ);
            float dev = (Math.abs(gx - gyroMeanX) + Math.abs(gy - gyroMeanY)
                    + Math.abs(gz - gyroMeanZ)) / 3f;
            gyroDevAvg += kMean * (dev - gyroDevAvg);
            boolean biasStill = accelIsGravity && gyroDevAvg < 0.004f && gyroMag < 0.06f;
            biasLockFrames = biasStill ? Math.min(biasLockFrames + 1, 4000) : 0;
            if (biasLockFrames >= 25) {
                // ~0.12 s of a motionless, rock-steady reading: take the mean as the zero
                // offset outright. The slow EMA above only nulls ~90 % of it, and the
                // remaining 0.005 rad/s integrates into ~18 deg/min of visible yaw drift.
                gxBias = gyroMeanX;
                gyBias = gyroMeanY;
                gzBias = gyroMeanZ;
                if (!biasLocked) { biasLocked = true; }
            } else if (!biasStill) {
                biasLocked = false;
            }
            // Huawei Gyro_Cali: sf_steady_detection + sf_update_gyro_offset. Only learn the
            // zero bias after a run of stationary frames, otherwise a slow hand motion is
            // mistaken for a constant bias and permanently tilts the orientation.
            boolean steady = Math.abs(norm - 9.80665f) < 0.4f && accDelta < 2.0f && gyroMag < 0.15f;
            steadyFrames = steady ? Math.min(steadyFrames + 1, 1000) : 0;
            if (steadyFrames >= 40 && biasLockFrames < 25) {
                // Converge the zero bias quickly during the first ~0.2 s of stillness, then
                // track it slowly. The old single 0.01 rate left a residual bias for many
                // seconds of motion, which integrated into visible yaw drift.
                float a = steadyFrames < 200 ? 0.05f : 0.01f;
                gxBias += a * (gx - gxBias);
                gyBias += a * (gy - gyBias);
                gzBias += a * (gz - gzBias);
            }
            float wx = gx - gxBias, wy = gy - gyBias, wz = gz - gzBias;
            if (imuFrozen) {
                // Do not integrate a stale payload: it would rotate the controller forever.
                wx = wy = wz = 0f;
            }
            // A broken/frozen controller clock can make the HID stream repeat a stale or
            // implausible gyro vector. Clamp to a physically possible hand rotation rate so a
            // bad sample cannot spin the controller between frames.
            float wMag = (float) Math.sqrt(wx * wx + wy * wy + wz * wz);
            final float MAX_HAND_GYRO = 10f;
            if (wMag > MAX_HAND_GYRO) {
                float s = MAX_HAND_GYRO / wMag;
                wx *= s; wy *= s; wz *= s;
            }
            float[] wWorld = rotateByQuat(x, y, z, w, wx, wy, wz);
            wxWorld = wWorld[0]; wyWorld = wWorld[1]; wzWorld = wWorld[2];
            // Mahony roll/pitch correction must ONLY trust the accelerometer when it reads
            // essentially pure gravity. During hand motion the linear acceleration (up to
            // several m/s^2) is large; feeding it into the attitude correction tilts q toward
            // the acceleration vector, and because the SAME corrected q is used below to
            // remove gravity, the linear acceleration cancels out and world accel stays ~0.
            // Gate on |norm - g|: outside a narrow band around 1 g, integrate gyro only.
            if (accelIsGravity) {
                float ux = ax / norm, uy = ay / norm, uz = az / norm;
                // Body-frame direction of world +Y (the up axis of the published frame):
                // R^T * (0,1,0) = (R01, R11, R21).
                float vx = 2 * (x * y - w * z), vy = 1 - 2 * (x * x + z * z), vz = 2 * (y * z + w * x);
                // Rotation that turns the ESTIMATED up onto the MEASURED one, as a body-frame
                // axis-angle. The published quaternion is updated by right multiplication
                // (q * exp(w*dt/2)), so w must be a body-frame rate and this is the axis to
                // use. The previous version used measured x estimated, which is the same axis
                // NEGATED: with a usable gain it would drive the tilt away from gravity
                // instead of onto it, and with the 2*dt gain it did so slowly and silently.
                float ex = vy * uz - vz * uy;
                float ey = vz * ux - vx * uz;
                float ez = vx * uy - vy * ux;
                // Stiff only when the rig is genuinely still (near-1 g with a near-constant
                // gyro): a waved hand reads several m/s^2 of its own acceleration, which the
                // accelerometer cannot tell from gravity, and a fast wrist rotation makes the
                // sample meaningless altogether.
                float kp = biasStill ? tune.tiltKp : tune.tiltKpMoving;
                if (gyroMag > 1.0f) kp = 0f;
                kp *= tune.tiltSign;
                wx += kp * ex;
                wy += kp * ey;
                wz += kp * ez;
            }
            // q <- q * exp(w dt / 2), first order is sufficient at 1 kHz.
            float hx = wx * dt * 0.5f, hy = wy * dt * 0.5f, hz = wz * dt * 0.5f;
            float nx = x + w * hx + y * hz - z * hy;
            float ny = y + w * hy + z * hx - x * hz;
            float nz = z + w * hz + x * hy - y * hx;
            float nw = w - x * hx - y * hy - z * hz;
            float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz + nw * nw);
            x = nx / length;
            y = ny / length;
            z = nz / length;
            w = nw / length;
            // World-frame linear acceleration for the VIO predictor. The accelerometer at rest
            // reads the support force pointing up (~+9.81 m/s^2 along the IMU's up axis), and
            // alignUp() maps that up axis to world +Y. So rotate the body reading into world,
            // then remove the +Y gravity to recover linear acceleration. Guard implausible
            // magnitudes (the Mahony path only trusts 5..15 m/s^2).
            // Gate on the gravity-compensated RESIDUAL, not on |a|.
            // The old test zeroed the whole sample whenever |a| sat in the 8.3..11.3 "pure
            // gravity" band, on the assumption that real hand translation always tilts |a| away
            // from 1 g. That is only true for VERTICAL motion: 1 m/s^2 of lateral acceleration
            // on top of 9.81 gives |a| = 9.86, deep inside the band. So every normal
            // left/right/forward/back movement was forced to zero, the VIO filter never
            // integrated it, the published position stayed fixed, and the arm-model delta was
            // suppressed because a "fresh" VIO base existed — the hand literally hung in space
            // and could not be moved (measured on device: world accel 0.000 for 40 s while the
            // controller was being waved). Removing the 9.81 along the estimated up axis leaves
            // the true linear acceleration; a real hand movement is 0.6-4 m/s^2 while the
            // stationary attitude-error floor is ~0.1-0.2 m/s^2, so a small residual floor
            // removes creep without eating translation.
            float resid = 0f;
            if (norm > 2f && norm < 30f) {
                // Learn the accelerometer's own zero offset, in the BODY frame, while the hand is
                // still. This unit reads ~1.1 m/s^2 of horizontal error at rest (measured with the
                // controller sitting on the desk: world residual (0.46,-0.03,-0.97), |a|=9.84).
                // The old code hid that by zeroing every near-1g sample, which also zeroed real
                // lateral motion; feeding it into the filter unremoved would instead integrate a
                // constant 1 m/s^2 into ~0.1 m/s of creep every 100 ms. Learning it in body frame
                // means it stays correct when the wrist rotates, and only a genuinely motionless
                // hand (biasStill: 1 g, near-zero gyro variance) may teach it — otherwise a slow
                // deliberate movement would be mistaken for bias and cancelled out.
                if (biasStill) {
                    float[] worldRaw = rotateByQuat(x, y, z, w, ax, ay, az);
                    float[] b = rotateByQuat(-x, -y, -z, w,
                            worldRaw[0], worldRaw[1] - 9.81f, worldRaw[2]);
                    accBiasX += kMean * (b[0] - accBiasX);
                    accBiasY += kMean * (b[1] - accBiasY);
                    accBiasZ += kMean * (b[2] - accBiasZ);
                }
                float[] world = rotateByQuat(x, y, z, w,
                        ax - accBiasX, ay - accBiasY, az - accBiasZ);
                resid = (float) Math.sqrt(world[0] * world[0]
                        + (world[1] - 9.81f) * (world[1] - 9.81f)
                        + world[2] * world[2]);
                if (resid >= accelResidualFloor) {
                    axWorld = world[0];
                    ayWorld = world[1] - 9.81f;
                    azWorld = world[2];
                } else {
                    axWorld = ayWorld = azWorld = 0f;
                }
            } else {
                axWorld = ayWorld = azWorld = 0f;
            }
            // Per-frame world accel diagnostic (throttled outside) — prints the gravity-compensated
            // value actually fed to VIO, so we can confirm motion produces a non-zero signal.
            {
                long wDiagNs = System.nanoTime();
                if (wDiagNs - lastWorldAccelDiagNs > 500_000_000L) {
                    lastWorldAccelDiagNs = wDiagNs;
                    Log.i("CV10_ACCEL_RAW", String.format(java.util.Locale.ROOT,
                            "raw=(%.2f,%.2f,%.2f) norm=%.2f gravOnly=%b resid=%.3f accBias=(%.2f,%.2f,%.2f) world=(%.3f,%.3f,%.3f)",
                            ax, ay, az, norm, accelIsGravity, resid,
                            accBiasX, accBiasY, accBiasZ, axWorld, ayWorld, azWorld));
                }
            }
        }

        float axWorld() { return axWorld; }
        float ayWorld() { return ayWorld; }
        float azWorld() { return azWorld; }
        float wxWorld() { return wxWorld; }
        float wyWorld() { return wyWorld; }
        float wzWorld() { return wzWorld; }

        float qx() { return x; }
        float qy() { return y; }
        float qz() { return z; }
        float qw() { return w; }
        boolean initialized() { return lastNs != 0; }
        boolean imuFrozen() { return imuFrozen; }
        /**
         * The last IMU sample carried a plausible accelerometer magnitude. A powered-off
         * controller can keep streaming zeros; that must release tracking, while a repeated
         * payload at rest must not (the firmware commonly repeats values when nothing moves).
         */
        boolean hasSignal() { return signalValid; }
        /** Held still long enough (accel ~1 g, small gyro) to trust the pose as a calibration zero. */
        boolean steady() { return steadyFrames >= 200; }

        void reset() {
            x = 0; y = 0; z = 0; w = 1f; lastNs = 0;
            axWorld = ayWorld = azWorld = 0f;
            gxBias = gyBias = gzBias = 0f;
            accBiasX = accBiasY = accBiasZ = 0f;
            gyroMeanX = gyroMeanY = gyroMeanZ = 0f;
            gyroDevAvg = 0f;
            biasLockFrames = 0;
            biasLocked = false;
            lastAx = lastAy = lastAz = 0f;
            steadyFrames = 0;
            wxWorld = wyWorld = wzWorld = 0f;
            lastRawAx = lastRawAy = lastRawAz = lastRawGx = lastRawGy = lastRawGz = 0f;
            frozenImuSamples = 0;
            imuFrozen = false;
            signalValid = false;
            lastMagYawNs = 0;
            if (magFuser != null) magFuser.reset();
        }

        /**
         * Initial orientation: the shortest rotation that takes the measured up vector to +Y.
         * OpenXR and the arm model are Y-up; mapping the accelerometer's support force to +Z
         * (the kit's native Z-up convention) published every hand lying on its side, which put
         * the controller model at a wrong angle and made the arm-model wrist leave the view.
         */
        private void alignUp(float ux, float uy, float uz) {
            float cx = -uz, cz = ux; // u x (0, 1, 0)
            float s = (float) Math.sqrt(cx * cx + cz * cz);
            if (s < 1e-6f) {
                // u is parallel to +/-Y: identity or a 180 deg rotation about X.
                x = uy >= 0 ? 0 : 1f;
                y = 0;
                z = 0;
                w = uy >= 0 ? 1f : 0f;
                return;
            }
            float angle = (float) Math.atan2(s, uy);
            float sin = (float) Math.sin(angle * 0.5) / s;
            x = cx * sin;
            y = 0;
            z = cz * sin;
            w = (float) Math.cos(angle * 0.5);
        }
    }

    private static final class TimedPose {
        final long timeNs;
        final Cv10KitReport.HmdPose pose;

        TimedPose(long timeNs, Cv10KitReport.HmdPose pose) {
            this.timeNs = timeNs;
            this.pose = pose;
        }
    }

    private static final class HandInput {
        final long arrivalNs;
        final Cv10KitReport.Hand data;

        HandInput(long arrivalNs, Cv10KitReport.Hand data) {
            this.arrivalNs = arrivalNs;
            this.data = data;
        }
    }

    static boolean available(Context context) {
        try {
            context.getPackageManager().getServiceInfo(new ComponentName(context, Cv10KitTrackingService.class), 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    /**
     * Probe whether a complete 6DoF locator setup is usable: the 12D1:3A09
     * kit must be attached and USB-permitted, camera permission granted, and
     * both the head SLAM module and the hand SDK/config/model installed.
     * Called reflectively by the native prober at OpenXR session start so the
     * runtime can prefer 6DoF controllers without a manual UI tap.
     */
    /** Seamless-connect entry used by the app/home/USB receiver: the
     *  capability probe itself requests USB permission and auto-starts the
     *  locator worker with hands when the kit is present and permitted. */
    static void autoStart(Context context) {
        try {
            sixDofCapable(context);
        } catch (Throwable ignored) {
        }
    }

    static boolean sixDofCapable(Context context) {
        if (handsUnavailable) { Log.i("CV10_6DOF_PROBE", "false: handsUnavailable"); return false; }
        boolean slam = Cv10KitSlam.available(context), hands = Cv10KitHands.configured(context);
        boolean headSlam = slam && headSlamEnabled();
        Log.i("CV10_6DOF_PROBE", "slam=" + slam + " hands=" + hands + " headSlam=" + headSlam);
        // Real head 6DoF needs only the head SLAM module (libarvr_slam.so — no NPU dependency).
        // The hand SDK is optional: on non-NPU hosts it is skipped (no_stock_sdk=1) and hands
        // are tracked with per-hand IMU orientation + software PnP translation. So capability is
        // satisfied if EITHER the head SLAM module is present OR the hand SDK is configured.
        // Requiring hands alone used to block the entire pure-software 6DoF path on hosts that
        // never imported the NPU hand model.
        if (!headSlam && !hands) return false;
        boolean cam = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        Log.i("CV10_6DOF_PROBE", "camera=" + cam);
        if (!cam) {
            // The single most common "6DoF stopped working" after a build: `adb install -r`
            // clears runtime permissions, sixDofCapable() then returns false before it ever
            // looks at the USB device, the native side gets use_kit=0 and the session runs
            // 3DoF with no controllers at all. Nothing else in the log says so, which is why
            // it reads as "the kit is not recognised". Install with `adb install -r -g` or open
            // the app once (Cv10HomeActivity asks) to restore it.
            Log.i("CV10_6DOF_PROBE", "camera=false: CAMERA permission not granted — 6DoF is "
                    + "disabled for this session; grant it and restart the session");
            return false;
        }
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return false;
        for (UsbDevice device : usb.getDeviceList().values()) {
            Log.i("CV10_6DOF_PROBE", "usb dev vid=" + device.getVendorId() + " pid=" + device.getProductId() +
                    " perm=" + usb.hasPermission(device));
            if (device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID) continue;
            if (!usb.hasPermission(device)) {
                // Android drops USB device permissions when the app is reinstalled, and this
                // runtime is reinstalled on every build. Without it the probe returns false, the
                // native side sets use_kit=0 and the whole session silently falls back to the
                // 3DoF path — the kit controllers are never created, so they "disappear". Ask
                // here instead of relying on the user finding the kit card in the device page:
                // the system dialog shows over the running session and one tap restores 6DoF.
                requestUsbPermission(context, usb, device);
                return false;
            }
            // Capability is complete. Auto-start the locator with both hands so
            // a session opened without the UI button still receives 6DoF data.
            // Gate on handsRequested(), not trackingRequested(): the service may already
            // be running head-only (START OPENXR HEAD TRACKING), in which case a hands
            // intent is still needed and onStartCommand upgrades the worker in place.
            // Otherwise the controllers stay grey because trackingHands is never set.
            if (!handsRequested()) {
                try {
                    Log.i("CV10_HAND_POSE", "capability probe requesting hands worker");
                    context.startForegroundService(new Intent(context, Cv10KitTrackingService.class)
                            .putExtra(UsbManager.EXTRA_DEVICE, device)
                            .putExtra(EXTRA_HANDS, true));
                } catch (RuntimeException ignored) {
                    // Some OEM builds restrict background foreground-service starts.
                }
            }
            return true;
        }
        return false;
    }

    private static long lastUsbPermRequestNs;

    /**
     * Ask the system for access to the 6DoF kit. Android revokes USB device permissions when the
     * APK is reinstalled, and a revoked permission is indistinguishable from "no kit" for the rest
     * of the pipeline (use_kit=0, no controllers). Rate-limited so a repeatedly failing session
     * cannot spam the dialog.
     */
    private static void requestUsbPermission(Context context, UsbManager usb, UsbDevice device) {
        long now = System.nanoTime();
        if (lastUsbPermRequestNs != 0L && now - lastUsbPermRequestNs < 10_000_000_000L) return;
        lastUsbPermRequestNs = now;
        try {
            Intent callback = new Intent(context.getPackageName() + ".KIT_USB_PERMISSION")
                    .setPackage(context.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(context, 0, callback,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            usb.requestPermission(device, pending);
            Log.i("CV10_6DOF_PROBE", "usb permission requested vid=" + device.getVendorId()
                    + " pid=" + device.getProductId());
        } catch (Throwable t) {
            Log.i("CV10_6DOF_PROBE", "usb permission request failed: " + t);
        }
    }

    // The OpenXR service and this service both use the application process.
    static boolean trackingRequested() {
        Thread job = trackingWorker;
        return job != null && !job.isInterrupted();
    }

    static boolean busy() { return trackingWorker != null; }

    static boolean handsRequested() { return trackingHands && trackingRequested(); }

    static String status() { return status; }

    private static boolean fresh(TimedPose sample, long now) {
        return sample != null && sample.timeNs <= now && now - sample.timeNs <= STALE_NS;
    }

    static long readPose(float[] out) {
        TimedPose sample = latest;
        if (!trackingRequested() || !fresh(sample, System.nanoTime())) {
            // SLAM (libarvr_slam) yields no pose on this device; fall back to
            // the Parallax odometry pose so head translation still reaches
            // apps instead of the orientation-only IMU fallback.
            ParallaxRuntimePose visual = parallaxPoseShared;
            if (trackingRequested() && visual != null) {
                long t = visual.read(out, System.nanoTime());
                if (t != 0) return t;
            }
            return 0;
        }
        Cv10KitReport.HmdPose pose = sample.pose;
        out[0] = pose.x;
        out[1] = pose.y;
        out[2] = pose.z;
        out[3] = pose.qx;
        out[4] = pose.qy;
        out[5] = pose.qz;
        out[6] = pose.qw;
        return sample.timeNs;
    }

    private static long lastHandStateLogNs;
    private static long lastHandNullDiagNs;
    private static long lastHandUpdDiagNs;
    private static long lastHandTrackedLogNs;
    private static long lastPnpDiagNs;
    private static long lastCam1DiagNs;
    private static long lastHeadDiagNs;

    /**
     * When the stock optical tracker cannot localize a hand (SDK state 255) the controller would
     * otherwise be reported untracked and SteamVR draws it grey. Offer a degraded grip pose that
     * is anchored relative to the freshest head pose, so the icon lights up and the buttons and
     * stick remain usable. This is NOT optical 6DoF: it is a fixed-offset fallback. A valid SDK
     * pose always takes precedence. Set the system property cv10.synthetic_grip=0 to disable it.
     */
    private static boolean syntheticGripEnabled() {
        return !"0".equals(System.getProperty("cv10.synthetic_grip", "1"));
    }

    /** Normalise a calibration quaternion for the hand orientation path. */
    private static float[] quatFloats(double[] q) {
        if (q == null || q.length < 4) return null;
        double len = Math.sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]);
        if (!(len > 1e-9) || !Double.isFinite(len)) return null;
        return new float[] {(float) (q[0] / len), (float) (q[1] / len),
                (float) (q[2] / len), (float) (q[3] / len)};
    }

    /**
     * Hand orientation in the handle (trigger-forward) frame before the optional rest
     * calibration: HID calibration, the one-time yaw alignment onto the head's forward
     * direction and the fixed model-space offsets. Published poses left-multiply the latched
     * rest inverse on top of this core.
     */
    private static float[] handQuatCore(RigOrientation imu, boolean right) {
        float[] q = new float[] {imu.qx(), imu.qy(), imu.qz(), imu.qw()};
        if (tune.oemExtrinsic != 0) {
            float[] thi = right ? RIGHT_OEM_THI : LEFT_OEM_THI;
            if (tune.oemExtrinsic == 2) {
                thi = new float[] {-thi[0], -thi[1], -thi[2], thi[3]};
            }
            q = quatMul(q[0], q[1], q[2], q[3], thi[0], thi[1], thi[2], thi[3]);
        } else {
            float[] cal = right ? rightImuToHandle : leftImuToHandle;
            if (cal != null && tune.useImuExtrinsic) {
                if (tune.imuExtrinsicInverse) {
                    cal = new float[] {-cal[0], -cal[1], -cal[2], cal[3]};
                }
                q = quatMul(q[0], q[1], q[2], q[3], cal[0], cal[1], cal[2], cal[3]);
            }
        }
        float len = (float) Math.sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]);
        if (len > 1e-6f) { q[0] /= len; q[1] /= len; q[2] /= len; q[3] /= len; }
        boolean aligned = right ? rightHandYawAligned : leftHandYawAligned;
        float align = right ? rightHandYawAlign : leftHandYawAlign;
        long now = System.nanoTime();
        boolean headReady = lastHeadQuatNs != 0 && now - lastHeadQuatNs <= STALE_NS;
        if (!aligned && imu.initialized() && headReady) {
            float[] head = headPoseAt(now, now);
            float handYaw = yawOf(q);
            float headYaw = yawOf(new float[] {head[3], head[4], head[5], head[6]});
            align = (float) Math.IEEEremainder(headYaw - handYaw, 2 * Math.PI);
            if (right) {
                rightHandYawAlign = align;
                rightHandYawAligned = true;
            } else {
                leftHandYawAlign = align;
                leftHandYawAligned = true;
            }
            Log.i("CV10_HAND_YAW", (right ? "R" : "L") + String.format(java.util.Locale.ROOT,
                    " handYaw=%.1f headYaw=%.1f align=%.1f",
                    Math.toDegrees(handYaw), Math.toDegrees(headYaw), Math.toDegrees(align)));
        }
        if (Math.abs(align) > 1e-4f) {
            q = quatMul(0f, (float) Math.sin(align * 0.5f), 0f, (float) Math.cos(align * 0.5f),
                    q[0], q[1], q[2], q[3]);
        }
        // Fixed MODEL-SPACE pitch offset: the launcher's handle mesh is modelled with the LED
        // ring up. Apply it on the right of q (q * pitch) so the correction stays in the
        // handle's own frame; applying it on the left rotates in world space and turns a
        // pitch correction into yaw whenever the handle is already rotated.
        float manual = tune.oemExtrinsic == 0 ? 1f : 0f;
        float calPitch = manual * (right ? tune.handCalPitchRight : tune.handCalPitchLeft);
        if (Math.abs(calPitch) > 0.01f) {
            float a = (float) Math.toRadians(calPitch) * 0.5f;
            q = quatMul(q[0], q[1], q[2], q[3],
                    (float) Math.sin(a), 0f, 0f, (float) Math.cos(a));
        }
        float calRoll = manual * (right ? tune.handCalRollRight : tune.handCalRollLeft);
        if (Math.abs(calRoll) > 0.01f) {
            float a = (float) Math.toRadians(calRoll) * 0.5f;
            q = quatMul(q[0], q[1], q[2], q[3],
                    0f, 0f, (float) Math.sin(a), (float) Math.cos(a));
        }
        float calYaw = manual * (right ? tune.handCalYawRight : tune.handCalYawLeft);
        if (Math.abs(calYaw) > 0.01f) {
            float a = (float) Math.toRadians(calYaw) * 0.5f;
            q = quatMul(q[0], q[1], q[2], q[3],
                    0f, (float) Math.sin(a), 0f, (float) Math.cos(a));
        }
        return q;
    }

    /**
     * Published hand orientation. The optional rest calibration stores inv(core) at the flat
     * rest attitude and is right-multiplied: at rest the published pose is identity, and a real
     * world rotation dR of the handle yields exactly dR. (Right multiplication by inv(raw IMU),
     * the old bug, ignored the extrinsic/offsets; a LEFT-multiplied inverse instead conjugates
     * every motion axis, so waving the handle moved the model the wrong way.)
     */
    private static float[] handQuat(RigOrientation imu, boolean right) {
        float[] q = handQuatCore(imu, right);
        float[] restCal = right ? rightHandRestCal : leftHandRestCal;
        if (restCal != null) {
            q = quatMul(q[0], q[1], q[2], q[3], restCal[0], restCal[1], restCal[2], restCal[3]);
        }
        // Manual recenter: rotate the published yaw onto the head forward. Applied last so
        // it cancels any accumulated yaw drift without touching the model-space offsets.
        float recenter = right ? rightRecenterYaw : leftRecenterYaw;
        if (Math.abs(recenter) > 1e-4f) {
            q = quatMul(0f, (float) Math.sin(recenter * 0.5f), 0f,
                    (float) Math.cos(recenter * 0.5f), q[0], q[1], q[2], q[3]);
        }
        return q;
    }

    /** Re-align both hands' published yaw onto the current head forward (manual recenter). */
    private static void recenterHands() {
        long now = System.nanoTime();
        float[] head = headPoseAt(now, now);
        float target = yawOf(new float[] {head[3], head[4], head[5], head[6]});
        if (leftHandImu.initialized()) {
            float delta = (float) Math.IEEEremainder(
                    target - yawOf(handQuat(leftHandImu, false)), 2 * Math.PI);
            leftRecenterYaw += delta;
        }
        if (rightHandImu.initialized()) {
            float delta = (float) Math.IEEEremainder(
                    target - yawOf(handQuat(rightHandImu, true)), 2 * Math.PI);
            rightRecenterYaw += delta;
        }
        Log.i("CV10_RECENTER", String.format(java.util.Locale.ROOT,
                "L=%.1f R=%.1f head=%.1f", Math.toDegrees(leftRecenterYaw),
                Math.toDegrees(rightRecenterYaw), Math.toDegrees(target)));
    }

    /**
     * Latch the hand's current IMU attitude as its rest pose. The user triggers this while the
     * controllers lie flat on the desk (front forward, buttons up); afterwards every published
     * orientation is relative to that pose, so the rendered handle matches the physical one
     * instead of keeping the IMU mounting offset.
     */
    private static void calibrateHandRest(boolean right) {
        RigOrientation imu = right ? rightHandImu : leftHandImu;
        if (!imu.initialized()) return;
        // The rest attitude defines the handle's forward axis; skip the startup yaw guess so the
        // latched reference is exactly what handQuatCore() produces from here on.
        if (right) {
            rightHandYawAligned = true;
            rightHandYawAlign = 0f;
        } else {
            leftHandYawAligned = true;
            leftHandYawAlign = 0f;
        }
        float[] q = handQuatCore(imu, right);
        float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (len < 1e-6f) return;
        // Inverse of the full core attitude at rest (extrinsic + offsets). handQuat() right-
        // multiplies it, so the rest pose is identity and real world motion passes through.
        float[] inv = new float[] {-q[0] / len, -q[1] / len, -q[2] / len, q[3] / len};
        if (right) rightHandRestCal = inv; else leftHandRestCal = inv;
        Log.i("CV10_HAND_CAL", (right ? "R" : "L") + " rest attitude latched");
    }

    /**
     * World-frame angular velocity for display-time prediction. RigOrientation already reports it
     * in world axes; the HID calibration is a body-frame mount and must not be applied to a world
     * vector. Only the yaw alignment (also a world rotation) carries over, so prediction rotates
     * with the same axes as the published pose.
     */
    private static float[] handOmega(RigOrientation imu, boolean right) {
        float[] w = new float[] {imu.wxWorld(), imu.wyWorld(), imu.wzWorld()};
        float align = right ? rightHandYawAlign : leftHandYawAlign;
        if (Math.abs(align) > 1e-4f) {
            w = rotateByQuat(0f, (float) Math.sin(align * 0.5f), 0f, (float) Math.cos(align * 0.5f),
                    w[0], w[1], w[2]);
        }
        // A constant right-multiplied rest calibration does not change world angular velocity,
        // so no restCal term is needed here.
        return w;
    }

    /** Yaw angle of an (x,y,z,w) quaternion, matching Cv10SimulationCalibration.yaw(). */
    private static float yawOf(float[] q) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        return (float) Math.atan2(2f * (x * z + w * y), 1f - 2f * (x * x + y * y));
    }

    /** Hamilton product of two (x,y,z,w) quaternions. */
    private static float[] quatMul(float ax, float ay, float az, float aw,
                                   float bx, float by, float bz, float bw) {
        return new float[] {
                aw * bx + ax * bw + ay * bz - az * by,
                aw * by - ax * bz + ay * bw + az * bx,
                aw * bz + ax * by - ay * bx + az * bw,
                aw * bw - ax * bx - ay * by - az * bz
        };
    }

    /** Rotate a vector by a quaternion (xyzw) and return the world-space components. */
    private static float[] rotateByQuat(float qx, float qy, float qz, float qw,
                                        float vx, float vy, float vz) {
        float tx = 2f * (qy * vz - qz * vy);
        float ty = 2f * (qz * vx - qx * vz);
        float tz = 2f * (qx * vy - qy * vx);
        return new float[] {
                vx + qw * tx + (qy * tz - qz * ty),
                vy + qw * ty + (qz * tx - qx * tz),
                vz + qw * tz + (qx * ty - qy * tx)
        };
    }

    /**
     * Body -> head rotation from one camera's Tbc {qx,qy,qz,qw, tx,ty,tz}. Its rows are the
     * rotated camera axes, i.e. the transpose of the Tbc rotation, so they cancel the rotation
     * in cameraToWorld() and the camera-frame axes map straight onto head axes (x -> +X,
     * y -> +Y, z -> -Z). Package-private so the JVM self-test can verify the sign.
     */
    static double[][] bodyToHeadFromTbc(double[] tbc) {
        double[] q = {tbc[0], tbc[1], tbc[2], tbc[3]};
        Cv10KitPnp.normalize(q);
        double[] right = Cv10KitPnp.rotate(q, 1, 0, 0);
        double[] up = Cv10KitPnp.rotate(q, 0, 1, 0);
        double[] forward = Cv10KitPnp.rotate(q, 0, 0, 1);
        return new double[][] {
                {right[0], right[1], right[2]},
                {up[0], up[1], up[2]},
                {-forward[0], -forward[1], -forward[2]}
        };
    }

    /**
     * Camera0 point (OpenCV axes, metres) -> world. The point first goes through the calibrated
     * camera->IMU Tbc, then through the fixed IMU->head axis rotation (the locator IMU is
     * mounted sideways), and finally through the published head pose. Returns
     * {x, y, z, side}; side is the head-relative X in metres and assigns left/right hands.
     */
    private static float[] cameraToWorld(float[] head, float cx, float cy, float cz) {
        double hx, hy, hz;
        float side;
        double[] q = cameraToBodyQ;
        double[] t = cameraToBodyT;
        if (q != null && t != null) {
            // Apply the calibrated camera->IMU extrinsic (rotation AND translation). The Tbc
            // quaternion on this kit is a ~162 deg rotation (the camera is mounted at a large
            // angle to the locator IMU). The old code multiplied by the transpose of that
            // rotation, which cancelled it and treated the camera axes as head axes: a handle
            // held in FRONT was published BEHIND the head (world z positive). That is the
            // "spatial localisation failed" the user reported.
            // The camera module is also mounted upside down, so OpenCV's +Y (down) is flipped
            // back into the Tbc frame before the extrinsic is applied.
            double[] p = Cv10KitPnp.rotate(q, cx, -cy, cz);
            p[0] += t[0];
            p[1] += t[1];
            p[2] += t[2];
            // IMU body axes -> head axes: body +X points down and +Y points right, so
            // head +X (right) = body +Y, head +Y (up) = -body +X, head +Z (back) = body +Z.
            hx = p[1];
            hy = -p[0];
            hz = p[2];
            side = (float) hx;
        } else {
            // Pre-calibration fallback: OpenCV (+X right, +Y down, +Z forward) -> +Y up.
            hx = cx;
            hy = -cy;
            hz = -cz;
            side = cx;
        }
        float[] w = rotateByQuat(head[3], head[4], head[5], head[6],
                (float) hx, (float) (hy + tune.handYOffset), (float) hz);
        // Grip-relative frame, exactly like pnpToHmd(): head travel only, never the head's
        // absolute eye height. Adding head[1] here made the optical track sit ~1 m above the
        // PnP path once the two head sources disagreed (fallback y=0 vs a real 1.08 m), so a
        // hand that changed source jumped a metre and then stayed there.
        float[] headDelta = headDeltaFrom(head[0], head[1], head[2]);
        return new float[] {headDelta[0] + w[0], w[1], headDelta[2] + w[2], side};
    }

    /** Head-anchored grip: to each side, a little below the eyes and comfortably in front. */
    private static Cv10KitReport.HmdPose syntheticGripPose(boolean right) {
        long now = System.nanoTime();
        // Use headPoseAt(), which falls back to the native head quaternion fed from
        // cv10_device.c (same frame as the compositor) when SLAM has no pose. Reading
        // `latest` alone left the grip at identity when SLAM never solved, so turning
        // the head did not carry the controller with it — 3DoF should stay head-locked.
        float[] head = headPoseAt(now, now);
        float hx = head[0], hy = head[1], hz = head[2];
        float qx = head[3], qy = head[4], qz = head[5], qw = head[6];
        // 45 cm in front and a little lower than the eyes: close enough to read, far enough not
        // to sit "behind the view". Both icons stay inside the lens at this offset.
        float lx = right ? 0.20f : -0.20f, ly = -0.22f, lz = -0.45f;
        float[] world = rotateByQuat(qx, qy, qz, qw, lx, ly, lz);
        // Same grip-relative frame as the optical track and the PnP path: head travel yes,
        // head absolute eye height no (see headDeltaFrom).
        float[] headDelta = headDeltaFrom(hx, hy, hz);
        return Cv10KitReport.HmdPose.synthetic(
                headDelta[0] + world[0], world[1], headDelta[2] + world[2],
                new float[] {qx, qy, qz, qw});
    }

    /** Software PnP is best-effort and can be disabled with cv10.pnp_solver=0. */
    private static boolean softwarePnpEnabled() {
        return !"0".equals(System.getProperty("cv10.pnp_solver", "1"));
    }

    /**
     * Stereo hand PnP uses BOTH Y8 cameras: epipolar-matched LED pairs are triangulated for real
     * disparity depth (replacing the monocular scale guess), with rotation taken from the per-hand
     * IMU anchor. Disable with cv10.stereo_pnp=0 to fall back to monocular PnP.
     */
    private static boolean stereoPnpEnabled() {
        return !"0".equals(System.getProperty("cv10.stereo_pnp", "1"));
    }

    /** Per-hand IMU orientation fallback. Disable with cv10.hand_imu_orientation=0. */
    private static boolean handImuOrientationEnabled() {
        return !"0".equals(System.getProperty("cv10.hand_imu_orientation", "1"));
    }

    /**
     * Lightweight VIO fusion (IMU prediction + optical correction). Disable with
     * cv10.vio_fusion=0 to restore the previous hard PnP-position + IMU-rotation splice.
     */
    private static boolean vioFusionEnabled() {
        return !"0".equals(System.getProperty("cv10.vio_fusion", "1"));
    }

    /** Orientation-only arm geometry for kit controller position (default on; set 0 to disable). */
    private static boolean armModelEnabled() {
        return !"0".equals(System.getProperty("cv10.use_arm_model", "1"));
    }

    /**
     * Optical/VIO translation is fairly small (a few cm) because the PnP depth is fixed;
     * amplify it so real hand motion is visible, while keeping a dead-zone for noise and a
     * hard limit so a bad solve cannot throw the controller across the room.
     */
    private static float clampWristDelta(float value, float gain, float limit) {
        float scaled = value * gain;
        if (Math.abs(scaled) < 0.015f) return 0f;
        return Math.max(-limit, Math.min(limit, scaled));
    }

    /**
     * Camera-axis DISPLACEMENT -> head/world axes. Same extrinsic chain as
     * {@link #cameraToWorld} (OpenCV +Y flip, calibrated camera->IMU Tbc, IMU->head axis swap,
     * head rotation) but with NO translation term and no head travel: a displacement is a free
     * vector, so the grip offset and the eye height cancel out. That is what lets the ring track
     * drive the hand without any frame calibration constant.
     */
    private static float[] cameraDeltaToWorld(float[] head, float dx, float dy, float dz) {
        double hx, hy, hz;
        double[] q = cameraToBodyQ;
        if (q != null) {
            double[] p = Cv10KitPnp.rotate(q, dx, -dy, dz);
            hx = p[1];
            hy = -p[0];
            hz = p[2];
        } else {
            hx = dx;
            hy = -dy;
            hz = -dz;
        }
        return rotateByQuat(head[3], head[4], head[5], head[6], (float) hx, (float) hy, (float) hz);
    }

    /**
     * World-frame travel contributed by this hand's LED ring, integrated frame to frame on top of
     * the fixed grip anchor. The absolute ring position is in the camera frame (|z| ~= 0.15 m, no
     * +/-0.20 m grip offset), which is why it could never be published directly; its DELTA is
     * frame independent and IS the hand's real translation, which the pose path otherwise never
     * receives (PnP solves are near-never on this kit). Re-acquisition jumps are dropped by the
     * TRACK_ACC_MAX_STEP gate plus the gap test, so the offset stays continuous.
     */
    private static float[] trackOffset(boolean right, long now) {
        float[] off = right ? trackOffRight : trackOffLeft;
        if (off == null) {
            off = new float[3];
            if (right) trackOffRight = off; else trackOffLeft = off;
        }
        OpticalTrack track = right ? rightOptical : leftOptical;
        if (!track.valid(now)) return off;
        float[] pos = track.position(now);
        if (pos == null) return off;
        float[] last = right ? trackLastRight : trackLastLeft;
        long lastNs = right ? trackLastNsRight : trackLastNsLeft;
        if (right) { trackLastRight = pos; trackLastNsRight = now; }
        else { trackLastLeft = pos; trackLastNsLeft = now; }
        if (last == null || lastNs == 0L || now < lastNs || now - lastNs > TRACK_ACC_GAP_NS) {
            // First sample or the ring was out of view for a while: the absolute value may have
            // moved to another blob cluster, so restart the integration instead of consuming it.
            return off;
        }
        float dx = pos[0] - last[0], dy = pos[1] - last[1], dz = pos[2] - last[2];
        float step = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        // Gate on physically possible travel, not on a fixed step: the ring is fitted only every
        // ~0.5 s on this kit (measured median fix age 200 ms, p90 2.3 s), so a real fast gesture
        // legitimately moves 0.3-0.7 m between two accepted fixes. A hand cannot exceed ~1.2 m/s,
        // so anything beyond TRACK_ACC_MAX_STEP + 1.2*dt is a jump to another blob cluster.
        float dtS = (lastNs > 0L && now > lastNs) ? (now - lastNs) * 1e-9f : 0.1f;
        if (step > TRACK_ACC_MAX_STEP + 1.2f * dtS) return off;
        if (step < 1e-6f) return off;
        float[] hd = headPoseAt(now, now);
        float[] d = cameraDeltaToWorld(hd, dx, dy, dz);
        off[0] += d[0];
        off[1] += d[1];
        off[2] += d[2];
        float m = (float) Math.sqrt(off[0] * off[0] + off[1] * off[1] + off[2] * off[2]);
        if (m > TRACK_OFF_LIMIT) {
            float s = TRACK_OFF_LIMIT / m;
            off[0] *= s; off[1] *= s; off[2] *= s;
        }
        return off;
    }

    /**
     * Displacement of the VIO filter SINCE the last accepted optical fix, i.e. only the part of
     * its state that has not had time to double-integrate into metres of drift. Returns null when
     * there is no usable snapshot or the fix is older than OPTICAL_FRESH_NS, in which case the
     * caller must fall back to the arm-model delta instead.
     */
    private static float[] vioIncrement(boolean right, long now) {
        if (!vioFusionEnabled()) return null;
        float[] snap = right ? vioFixSnapRight : vioFixSnapLeft;
        long fixNs = right ? opticalBaseAtNsRight : opticalBaseAtNsLeft;
        if (snap == null || fixNs == 0L || now < fixNs || now - fixNs > OPTICAL_FRESH_NS) return null;
        TimedPose live = right ? vioRightPose : vioLeftPose;
        if (live == null) return null;
        float ex = live.pose.x - snap[0];
        float ey = live.pose.y - snap[1];
        float ez = live.pose.z - snap[2];
        float m = (float) Math.sqrt(ex * ex + ey * ey + ez * ez);
        if (m > VIO_INCREMENT_LIMIT) {
            float s = VIO_INCREMENT_LIMIT / m;
            ex *= s; ey *= s; ez *= s;
        }
        return new float[] {ex, ey, ez};
    }

    /**
     * Vision-based left/right classification of AI LED blobs, cross-checked against the
     * authoritative HID hand partition. Disable with cv10.hand_classifier=0.
     */
    private static boolean handClassifierEnabled() {
        return !"0".equals(System.getProperty("cv10.hand_classifier", "1"));
    }

    /**
     * Head SLAM uses libarvr_slam.so, whose DT_NEEDED list contains only stock Android
     * libraries (android/log/EGL/GLESv3/z/dl/m/c) — it has NO HiAI/NPU dependency. Only the
     * hand module (libVR6Dof.so) needs the HiAI stack that fails on Snapdragon hosts. The old
     * cv10.no_stock_sdk switch disabled BOTH, needlessly throwing away real head 6DoF on
     * non-NPU hosts. This dedicated switch keeps head SLAM on by default and lets no_stock_sdk
     * govern only the hand SDK. Disable with cv10.head_slam=0 to force the 3DoF IMU head.
     */
    private static boolean headSlamEnabled() {
        return !"0".equals(System.getProperty("cv10.head_slam", "1"));
    }

    /**
     * Solve a hand pose from the latest detected LED blobs with the pure-Java PnP solver. The
     * locator IMU orientation is used as the rotation anchor to break the planar-rig ambiguity.
     * Returns null when there are not enough blobs, calibration is missing, or the fit fails.
     * This never overrides a valid SDK pose; it is only a higher-quality alternative to the
     * fixed head-anchored grip when the SDK reports state 255 (as on Qualcomm devices).
     */
    private static Cv10KitPnp.Pose solveSoftwarePnp(java.util.List<Cv10KitBlobDetector.Blob> blobs,
                                                    boolean right) {
        double[][] leds = right ? rightLedRig : leftLedRig;
        Cv10KitPnp.Intrinsics k = pnpIntrinsics;
        if (leds == null || k == null || blobs == null || blobs.size() < 5) return null;
        double[] pixels = new double[2 * blobs.size()];
        for (int i = 0; i < blobs.size(); i++) {
            Cv10KitBlobDetector.Blob b = blobs.get(i);
            pixels[2 * i] = b.pixelX();
            pixels[2 * i + 1] = b.pixelY();
        }
        // The locator IMU gives the head orientation; with the grip held in front this is a good
        // stand-in for the hand's camera-frame orientation and anchors the weak rotation axis.
        double[] anchor = null;
        TimedPose head = latest;
        if (fresh(head, System.nanoTime())) {
            Cv10KitReport.HmdPose p = head.pose;
            anchor = new double[] {p.qx, p.qy, p.qz, p.qw};
        }
        if (anchor == null && handImuOrientationEnabled()) {
            // Head SLAM has no pose on many kits; fall back to this hand's own IMU orientation
            // (gravity-aligned world frame). With the head looking forward this is a workable
            // stand-in for the camera-frame rotation and disambiguates the planar LED rig.
            RigOrientation imu = right ? rightHandImu : leftHandImu;
            if (imu.initialized()) {
                float[] handQ = handQuat(imu, right);
                anchor = new double[] {handQ[0], handQ[1], handQ[2], handQ[3]};
            }
        }
        Cv10KitPnp.Pose solved = Cv10KitPnp.solveFromBlobs(leds, pixels, k, anchor, 5);
        if (System.nanoTime() - lastPnpDiagNs > 2_000_000_000L) {
            lastPnpDiagNs = System.nanoTime();
            Log.i("CV10_PNP_DIAG", (right ? "R" : "L") + " blobs=" + blobs.size() +
                    " anchor=" + (anchor != null) +
                    (solved == null ? " solved=NULL" :
                     " pairs=" + solved.pairs + " inliers=" + solved.inliers +
                     " rms=" + String.format("%.2f", solved.rmsPixels) +
                     " usable=" + solved.usable(5, 8.0) +
                     " t=(" + String.format("%.3f,%.3f,%.3f", solved.t[0], solved.t[1], solved.t[2]) + ")") +
                    " [" + Cv10KitPnp.lastSolveDiag + "]");
        }
        // Real locator frames contain blobs from both hands plus head LEDs, so the fit
        // RMS is far higher than the clean self-test (8px). Accept a looser fit: the
        // consensus inliers still anchor a usable relative hand translation.
        if (solved == null) return null;
        if (solved.pairs < 4 || solved.rmsPixels > 30.0 || !Double.isFinite(solved.rmsPixels)) return null;
        return solved;
    }

    /** Adapt an AI blob to the stereo solver's pixel-observation interface. */
    private static final class BlobObservation implements Cv10KitStereoPnp.Observation {
        final Cv10KitBlobDetector.Blob blob;
        BlobObservation(Cv10KitBlobDetector.Blob blob) { this.blob = blob; }
        public float sourceX() { return blob.pixelX(); }
        public float sourceY() { return blob.pixelY(); }
    }

    private static java.util.List<Cv10KitStereoPnp.Observation> adaptBlobs(
            java.util.List<Cv10KitBlobDetector.Blob> blobs) {
        java.util.List<Cv10KitStereoPnp.Observation> out = new java.util.ArrayList<>(blobs.size());
        for (Cv10KitBlobDetector.Blob b : blobs) out.add(new BlobObservation(b));
        return out;
    }

    /**
     * Stereo hand solve: REAL disparity depth from camera0+camera1, rotation from this hand's IMU
     * (applied later in readHand). Association is PURE stereo geometry now — no pose prior is
     * projected onto the LEDs. This fixes the HelloXR failure where a world-frame (gravity-aligned)
     * IMU quaternion was fed in as a camera-frame prior, projected all LEDs to wrong pixels and
     * paired 0~1/16 blobs. Returns a camera-frame pose for the existing pnpToHmd() path (only its
     * translation is consumed there). Null if stereo is unavailable.
     */
    private static Cv10KitPnp.Pose solveStereoHand(java.util.List<Cv10KitBlobDetector.Blob> blobs0,
                                                   java.util.List<Cv10KitBlobDetector.Blob> blobs1,
                                                   boolean right) {
        Cv10KitStereoPnp.RelativePose rel = stereoRel;
        double[][] leds = right ? rightLedRig : leftLedRig;
        if (rel == null || leds == null || pnpIntrinsics == null) return null;
        if (blobs0 == null || blobs1 == null || blobs0.size() < 5 || blobs1.size() < 5) return null;

        // Rotation anchor is carried only as an output placeholder: the downstream readHand()
        // overrides PNP rotation with this hand's own IMU, and pnpToHmd() consumes translation
        // only. It is NEVER used to project LEDs or compute translation (pure stereo geometry).
        // Prefer the head pose (closest to camera frame); fall back to this hand's IMU orientation.
        double[] anchor = new double[] {0, 0, 0, 1};
        TimedPose head = latest;
        if (fresh(head, System.nanoTime())) {
            Cv10KitReport.HmdPose p = head.pose;
            anchor = new double[] {p.qx, p.qy, p.qz, p.qw};
        }

        Cv10KitStereoPnp.StereoPose stereo = Cv10KitStereoPnp.solveGeometric(
                adaptBlobs(blobs0), adaptBlobs(blobs1), leds, pnpIntrinsics, rel, anchor, 16.0);
        if (stereo == null || !stereo.usable(5, 0.03)) {
            long failDiagNs = System.nanoTime();
            if (failDiagNs - lastStereoDiagNs > 2_000_000_000L) {
                lastStereoDiagNs = failDiagNs;
                Log.i("CV10_STEREO_PNP", (right ? "R" : "L") + " FAIL " + Cv10KitStereoPnp.lastStereoDiag);
            }
            return null;
        }
        long ns = System.nanoTime();
        if (ns - lastStereoDiagNs > 2_000_000_000L) {
            lastStereoDiagNs = ns;
            Log.i("CV10_STEREO_PNP", (right ? "R" : "L") + " " + Cv10KitStereoPnp.lastStereoDiag
                    + " t=(" + String.format(java.util.Locale.ROOT, "%.3f,%.3f,%.3f",
                            stereo.t[0], stereo.t[1], stereo.t[2]) + ")");
        }
        // Map 3D residual (metres) into the rmsPixels slot so the existing quality gate works:
        // a 0.03 m residual is roughly a few pixels at 0.5 m, well under the 30 px ceiling.
        double pseudoRms = stereo.rmsMeters * 200.0;
        return new Cv10KitPnp.Pose(stereo.q, stereo.t, pseudoRms, stereo.inliers, stereo.pairs);
    }

    /**
     * Vision left/right classification of the AI-detected LED cluster. Fits the observed blobs
     * against BOTH calibrated hand rigs; the rig with the lower reprojection RMS, plus a weak
     * screen-position prior, yields P(right hand). The result is logged and cross-checked with the
     * HID partition. It never overrides the HID handedness (IMU still comes from HID halves).
     * A confident visual verdict that contradicts a single active HID hand hints at a mirrored
     * camera mount / swapped rig calibration and is surfaced in the log.
     */
    private static void classifyHandsVisual(java.util.List<Cv10KitBlobDetector.Blob> blobs, long nowNs) {
        if (!handClassifierEnabled() || blobs == null || blobs.size() < 5
                || leftLedRig == null || rightLedRig == null || pnpIntrinsics == null) return;
        if (nowNs - lastClassifyDiagNs < 2_000_000_000L) return;
        lastClassifyDiagNs = nowNs;
        double[] pixels = new double[2 * blobs.size()];
        double su = 0, sv = 0;
        for (int i = 0; i < blobs.size(); i++) {
            Cv10KitBlobDetector.Blob b = blobs.get(i);
            pixels[2 * i] = b.sourceX();
            pixels[2 * i + 1] = b.sourceY();
            su += b.sourceX(); sv += b.sourceY();
        }
        float cx = (float) (su / blobs.size()), cy = (float) (sv / blobs.size());
        double[] anchor = null;
        TimedPose head = latest;
        if (fresh(head, nowNs)) {
            Cv10KitReport.HmdPose p = head.pose;
            anchor = new double[] {p.qx, p.qy, p.qz, p.qw};
        }
        Cv10KitPnp.Pose fitL = Cv10KitPnp.solveFromBlobs(leftLedRig, pixels, pnpIntrinsics, anchor, 5);
        Cv10KitPnp.Pose fitR = Cv10KitPnp.solveFromBlobs(rightLedRig, pixels, pnpIntrinsics, anchor, 5);
        float rmsL = fitL != null ? (float) fitL.rmsPixels : 9.99f;
        float rmsR = fitR != null ? (float) fitR.rmsPixels : 9.99f;
        float width = Cv10KitReport.CAMERA_WIDTH; // blob x is in a single 640-wide camera plane
        Cv10KitHandClassifier.Feature feature = Cv10KitHandClassifier.feature(
                cx, cy, width, 0f /* depth unknown here; stereo solver has it */, rmsL, rmsR, blobs.size());
        Cv10KitHandClassifier.Result verdict = handClassifier.classify(feature);
        Log.i("CV10_HAND_CLASSIFY", "visual=" + verdict + " centroid=(" + (int) cx + "," + (int) cy
                + ") rmsL=" + String.format(java.util.Locale.ROOT, "%.1f", rmsL)
                + " rmsR=" + String.format(java.util.Locale.ROOT, "%.1f", rmsR));
    }

    /**
     * Feed one hand's optical pose into its VIO filter and publish the fused HMD pose.
     * Quality is derived from the stereo/PnP inlier ratio so a weak solve nudges instead of
     * yanking the filter. On the very first measurement the filter seeds at the optical pose.
     */
    private static void fuseHandOptical(Cv10KitPnp.Pose pnp, boolean right, long nowNs) {
        if (pnp == null) return;
        Cv10KitVioFusion vio = right ? rightVio : leftVio;
        double total = Math.max(1, pnp.pairs);
        // inlier ratio alone is not enough: a fit can have 5/5 inliers yet a bad 20 px RMS and
        // yank the fused position, which shows up as a jump while the hand is held still.
        // Penalise reprojection error too.
        double inlierRatio = Math.max(0.05, Math.min(1.0, pnp.inliers / total));
        double rmsFactor = 1.0 / (1.0 + Math.max(0, pnp.rmsPixels - 2.0) / 3.0);
        double quality = Math.max(0.02, Math.min(1.0, inlierRatio * rmsFactor));
        if (right) lastOpticalQualityRight = (float) quality; else lastOpticalQualityLeft = (float) quality;
        // Camera-frame hand point (depth remapped into a plausible grip range) and the head
        // orientation at the CAMERA EXPOSURE time. Rotating the two together into a relative
        // world frame cancels head yaw, and never adding SLAM's head position removes the
        // position drift that used to drag the controller once visual SLAM engaged.
        // See Cv10KitOpticalAnchor + OpticalDriftSelfTest (old path drifted 72 cm in 2.4 s).
        float[] camPoint = Cv10KitOpticalAnchor.cameraPointFromPnp(pnp.t);
        float[] headQ = headQuatAtExposure(nowNs);
        // World-space grip is the ANCHOR (left/right separated by +/-0.20 m). Latch ONCE:
        // syntheticGripPose() is head-locked, so recomputing it would make the controller
        // follow head yaw. The anchor supplies the absolute offset; the optical delta supplies
        // real translation on top of it.
        float[] grip = right ? gripAnchorRight : gripAnchorLeft;
        if (grip == null) {
            Cv10KitReport.HmdPose g = syntheticGripPose(right);
            grip = new float[] {g.x, g.y, g.z};
            if (right) gripAnchorRight = grip; else gripAnchorLeft = grip;
        }
        Cv10KitOpticalAnchor anchor = right ? rightOpticalAnchor : leftOpticalAnchor;
        anchor.setGrip(grip);
        float[] target = anchor.observe(camPoint, headQ);
        float targetX = target[0], targetY = target[1], targetZ = target[2];
        double[] cur = vio.position();
        // Runaway guard: if the IMU integrator ever diverged (e.g. the controller clock bug
        // injected a huge dt/accel before it was classified broken), the position can hit the
        // VIO +/-30 m clamp. Physically the hand is always within ~1.5 m of the grip anchor;
        // anything beyond that is a filter failure — hard reset onto the optical target.
        double anchorDist = Math.sqrt((cur[0]-grip[0])*(cur[0]-grip[0]) +
                (cur[1]-grip[1])*(cur[1]-grip[1]) +
                (cur[2]-grip[2])*(cur[2]-grip[2]));
        if (anchorDist > 0.6) {
            vio.reset();
            vio.initialize(targetX, targetY, targetZ);
            cur = vio.position();
            Log.w("CV10_POS_DIAG", (right ? "R" : "L") +
                    String.format(java.util.Locale.ROOT, "runaway reset dist=%.2f", anchorDist));
        }
        double jump = Math.sqrt((targetX-cur[0])*(targetX-cur[0]) +
                (targetY-cur[1])*(targetY-cur[1]) +
                (targetZ-cur[2])*(targetZ-cur[2]));
        long posDiagNs = System.nanoTime();
        if (posDiagNs - lastPosDiagNs > 1_000_000_000L) {
            lastPosDiagNs = posDiagNs;
            Log.i("CV10_POS_DIAG", (right ? "R" : "L") +
                    String.format(java.util.Locale.ROOT,
                    " cam=(%.3f,%.3f,%.3f) headQ=(%.3f,%.3f,%.3f,%.3f) grip=(%.3f,%.3f,%.3f) target=(%.3f,%.3f,%.3f) cur=(%.3f,%.3f,%.3f) jump=%.3f q=%.2f acc=%b",
                    camPoint[0], camPoint[1], camPoint[2],
                    headQ[0], headQ[1], headQ[2], headQ[3],
                    grip[0], grip[1], grip[2], targetX, targetY, targetZ,
                    cur[0], cur[1], cur[2], jump, quality, jump < 0.15));
        }

        // ---- Finite-difference optical velocity (slow-translation fix C) ----
        // Two consecutive optical targets give a direct hand velocity in the same relative
        // world frame (no SLAM drift). Feed it to the VIO velocity state so predict() keeps the
        // hand moving between 15 fps optical frames instead of ZUPT-damping a ~0-accel hand to a
        // stop. Guard the dt band: a ring that drops out and reappears yields a huge dt, whose
        // velocity would be meaningless; cap speed at a physical hand ceiling.
        double velX = Double.NaN, velY = Double.NaN, velZ = Double.NaN;
        float[] prevTarget = right ? lastOpticalTargetRight : lastOpticalTargetLeft;
        long prevNs = right ? lastOpticalTargetNsRight : lastOpticalTargetNsLeft;
        if (prevTarget != null && prevNs > 0 && nowNs > prevNs) {
            double dtOpt = (nowNs - prevNs) * 1e-9;
            if (dtOpt >= 0.020 && dtOpt <= 0.250) {
                double vx = (targetX - prevTarget[0]) / dtOpt;
                double vy = (targetY - prevTarget[1]) / dtOpt;
                double vz = (targetZ - prevTarget[2]) / dtOpt;
                double speed = Math.sqrt(vx*vx + vy*vy + vz*vz);
                if (speed <= 3.0) { velX = vx; velY = vy; velZ = vz; }
            }
        }
        if (right) {
            lastOpticalTargetRight = new float[] {(float) targetX, (float) targetY, (float) targetZ};
            lastOpticalTargetNsRight = nowNs;
        } else {
            lastOpticalTargetLeft = new float[] {(float) targetX, (float) targetY, (float) targetZ};
            lastOpticalTargetNsLeft = nowNs;
        }

        double publishedX = targetX, publishedY = targetY, publishedZ = targetZ;
        if (!vio.isInitialized()) {
            vio.setMeasurementNoise(0.006);   // fix B: stronger optical pull (was 0.02)
            vio.initialize(targetX, targetY, targetZ);
        } else {
            // Fix A: clamp instead of skip. A large optical jump (fast real hand motion, or a
            // brief low-quality blob) used to be rejected outright, stalling the VIO position
            // for that frame. Clamp the target to at most MAX_OPT_STEP from the current state so
            // a real fast hand is absorbed over the next few frames while an erroneous yank is
            // still bounded — no teleport, but no dead-stop either.
            // The clamp must shrink after a GAP, not only bound an outlier. When the ring left
            // the view for a second or more and came back tens of centimetres away (the hand
            // really moved, or the arm anchor drifted), 0.15 m per fix at ~15 fps slid the pose
            // 30 cm in two frames — 2+ m/s, which reads as "it leaps across the room". Across a
            // gap the same total correction is spread over ~10 fixes instead (≈0.4 m/s).
            double gapS = (prevNs > 0 && nowNs > prevNs) ? (nowNs - prevNs) * 1e-9 : 0.1;
            final double maxStep = gapS > 0.20 ? 0.03 : 0.15;
            double ux = targetX, uy = targetY, uz = targetZ;
            if (jump > maxStep) {
                double s = maxStep / jump;
                ux = cur[0] + (targetX - cur[0]) * s;
                uy = cur[1] + (targetY - cur[1]) * s;
                uz = cur[2] + (targetZ - cur[2]) * s;
            }
            vio.updateWithVelocity(ux, uy, uz, quality, velX, velY, velZ, nowNs);
            publishedX = ux; publishedY = uy; publishedZ = uz;
        }
        // Publish the OPTICAL truth, not vio.position(). The filter state carries the whole
        // double-integrated IMU error since the last fix (measured up to ~1 m on this kit), and
        // readHand() interpolates between fixes with the bounded vIO-only increment from
        // vioIncrement(), so handing out the raw filter position here is what made the
        // controller "leap across the room" and then trip the runaway reset.
        // Snapshot the filter state so that increment starts from exactly 0 at this fix.
        double[] fused = vio.position();
        if (right) vioFixSnapRight = new float[] {(float) fused[0], (float) fused[1], (float) fused[2]};
        else vioFixSnapLeft = new float[] {(float) fused[0], (float) fused[1], (float) fused[2]};
        Cv10KitReport.HmdPose pose = Cv10KitReport.HmdPose.synthetic(
                (float) publishedX, (float) publishedY, (float) publishedZ,
                new float[] {headQ[0], headQ[1], headQ[2], headQ[3]});
        TimedPose sample = new TimedPose(nowNs, pose);
        if (right) pnpRightPose = sample; else pnpLeftPose = sample;
    }

    /** Convert a camera-frame PnP pose to a head-anchored HMD pose (approximate mounting frame). */
    /**
     * Head travel since the first published hand pose, in metres. Hand positions live in a
     * grip-relative frame whose origin is the eye plane at that moment; adding the head's
     * ABSOLUTE position (SLAM/fallback eye height ~1.08 m) instead put one hand 1 m above the
     * other whenever the two hands used different position sources. The delta keeps the
     * follow-the-headset behaviour the user asked for and drops the constant eye height.
     */
    /**
     * Keep a published hand position inside the physically reachable sphere around the head.
     * The hand frame is grip-relative (head travel only), so the head sits at headDeltaFrom()
     * in it — NOT at the world origin. Positions outside the hard radius are clamped; between
     * soft and hard radius the excess is only partially pulled back so an honest fast reach
     * still moves freely. Also returns whether a clamp actually happened, for diagnostics.
     */
    private static boolean clampArmReach(float[] p, long now) {
        float[] hd = headPoseAt(now, now);
        float[] d = headDeltaFrom(hd[0], hd[1], hd[2]);
        float rx = p[0] - d[0], ry = p[1] - d[1], rz = p[2] - d[2];
        float r = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (r <= ARM_REACH_SOFT || r < 1e-5f) return false;
        float targetR = r;
        if (r > ARM_REACH_HARD) {
            targetR = ARM_REACH_HARD;
        } else {
            // Soft band: remove only a fraction of the excess beyond the soft radius.
            targetR = ARM_REACH_SOFT + (r - ARM_REACH_SOFT) * (1f - ARM_REACH_PULL);
        }
        float s = targetR / r;
        p[0] = d[0] + rx * s;
        p[1] = d[1] + ry * s;
        p[2] = d[2] + rz * s;
        return true;
    }

    private static float[] headDeltaFrom(float hx, float hy, float hz) {
        // A missing head pose arrives as the all-zero fallback. Do NOT latch that as the
        // reference: the first real pose carries a ~1.08 m eye height and the whole hand frame
        // would jump by exactly that amount.
        if (hx == 0f && hy == 0f && hz == 0f) return new float[] {0f, 0f, 0f};
        if (!headRefSet) {
            headRefX = hx;
            headRefY = hy;
            headRefZ = hz;
            headRefSet = true;
            return new float[] {0f, 0f, 0f};
        }
        return new float[] {hx - headRefX, hy - headRefY, hz - headRefZ};
    }

    private static Cv10KitReport.HmdPose pnpToHmd(Cv10KitPnp.Pose pnp) {
        float hx = 0f, hy = 0f, hz = 0f, qx = 0f, qy = 0f, qz = 0f, qw = 1f;
        TimedPose head = latest;
        if (fresh(head, System.nanoTime())) {
            Cv10KitReport.HmdPose p = head.pose;
            hx = p.x; hy = p.y; hz = p.z;
            qx = p.qx; qy = p.qy; qz = p.qz; qw = p.qw;
        }
        // PnP depth is systematically too small on this kit (the locator cameras sit on the
        // headset shell with a 12 cm rotated baseline, so the solved |t.z| is ~0.1 m while a
        // held controller is ~0.3 m in front of the eyes). A hard clamp to 0.22 m fixed the
        // face-overlap but also erased every forward/backward change — the dominant reason
        // spatial translation felt dead. Map the raw depth around its measured centre into a
        // plausible grip range instead, so relative motion survives.
        double tx = pnp.t[0], ty = pnp.t[1], tz = pnp.t[2];
        final double RAW_CENTRE = 0.10, GRIP_CENTRE = 0.32, DEPTH_GAIN = 2.0;
        final double MIN_GRIP_Z = 0.22, MAX_GRIP_Z = 0.55;
        double absZ = Math.abs(tz);
        double mapped = GRIP_CENTRE + (absZ - RAW_CENTRE) * DEPTH_GAIN;
        mapped = Math.max(MIN_GRIP_Z, Math.min(MAX_GRIP_Z, mapped));
        long depthDiagNs = System.nanoTime();
        if (depthDiagNs - lastDepthDiagNs > 1_000_000_000L) {
            lastDepthDiagNs = depthDiagNs;
            Log.i("CV10_DEPTH_DIAG", String.format(java.util.Locale.ROOT,
                    "raw=%.3f mapped=%.3f tx=%.3f ty=%.3f", absZ, mapped, tx, ty));
        }
        tz = tz < 0 ? -mapped : mapped;
        // Camera +Z is forward, HMD -Z is forward; +Y is down in camera, up in HMD.
        float[] world = rotateByQuat(qx, qy, qz, qw,
                (float) tx, (float) -ty, (float) -tz);
        // Publish relative to the head reference, NOT head absolute + camera point. With no
        // visual SLAM the native fallback head sits at a ~1.08 m eye height, so the old
        // `hx + world[0]` produced y=+0.86 for one hand while the grip-relative optical track
        // produced y=-0.12 for the other. A hand switching source jumped ~1 m and stayed there.
        float[] headDelta = headDeltaFrom(hx, hy, hz);
        return Cv10KitReport.HmdPose.synthetic(
                headDelta[0] + world[0], headDelta[1] + world[1], headDelta[2] + world[2],
                new float[] {qx, qy, qz, qw});
    }

    /** Load the optional debug.inject replay CSV once; empty property disables it. */
    private static void ensureInjection() {
        if (injectChecked) return;
        injectChecked = true;
        String path = systemProperty("debug.cv10.inject").trim();
        if (path.isEmpty()) return;
        java.util.ArrayList<float[]> samples = new java.util.ArrayList<>();
        java.util.ArrayList<Long> times = new java.util.ArrayList<>();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(path))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("[,;\\s]+");
                if (parts.length < 7) continue;
                float[] sample = new float[6];
                long tMs = Long.parseLong(parts[0]);
                for (int i = 0; i < 6; i++) sample[i] = Float.parseFloat(parts[i + 1]);
                times.add(tMs * 1_000_000L);
                samples.add(sample);
            }
        } catch (Throwable error) {
            Log.w("CV10_INJECT", "load failed: " + error);
            return;
        }
        if (samples.size() < 2) return;
        injectSamples = samples.toArray(new float[0][]);
        injectTimesNs = new long[times.size()];
        for (int i = 0; i < times.size(); i++) injectTimesNs[i] = times.get(i);
        injectStartNs = System.nanoTime();
        Log.i("CV10_INJECT", "loaded " + samples.size() + " samples from " + path);
    }

    /** Interpolated injected position {x,y,z} for one hand, looping at the sequence end. */
    private static float[] injectedPose(boolean right, long now) {
        float[][] samples = injectSamples;
        long[] times = injectTimesNs;
        if (samples == null || times == null || samples.length < 2) return null;
        long total = times[times.length - 1];
        if (total <= 0) return null;
        long t = (now - injectStartNs) % total;
        int i = 0;
        while (i + 1 < times.length && times[i + 1] < t) i++;
        int j = Math.min(i + 1, times.length - 1);
        long span = times[j] - times[i];
        float a = span > 0 ? (float) ((t - times[i]) / (double) span) : 0f;
        int base = right ? 0 : 3;
        return new float[] {
                samples[i][base] + a * (samples[j][base] - samples[i][base]),
                samples[i][base + 1] + a * (samples[j][base + 1] - samples[i][base + 1]),
                samples[i][base + 2] + a * (samples[j][base + 2] - samples[i][base + 2])};
    }

    /**
     * Normalize a kit trigger/grip sample to 0..1 against the largest value seen for that hand.
     * The HID full-press range is not documented, so the first firm pull teaches the scale:
     * before that this behaves like the old digital press, afterwards the analog travel is
     * linear. The deadzone also removes the 0..100 resting noise measured in the captures.
     */
    private static float kitAnalog(float raw, float deadzone, boolean right, boolean trigger) {
        // The HID trigger/grip may travel in either direction; use the magnitude so a negative
        // full-press sample is not silently ignored (the vendor doc leaves this unsampled).
        raw = Math.abs(raw);
        float peak = trigger ? (right ? rightTriggerPeak : leftTriggerPeak)
                             : (right ? rightGripPeak : leftGripPeak);
        if (raw > peak) {
            peak = raw;
            if (trigger) {
                if (right) rightTriggerPeak = peak; else leftTriggerPeak = peak;
            } else {
                if (right) rightGripPeak = peak; else leftGripPeak = peak;
            }
        }
        if (raw <= deadzone) return 0f;
        float span = peak - deadzone;
        return span > 1e-3f ? Math.min(1f, (raw - deadzone) / span) : 1f;
    }

    // Home long-press gesture state, CF20-aligned (see readHand): per hand
    // Home long-press gesture state, per hand (readHand alternates L/R).
    private static final long[] homeSinceNs = new long[2];
    private static final boolean[] homeFired = new boolean[2];
    private static long[] homePulseUntilNs = new long[2];

    static long readHand(boolean right, float[] out, long[] poseTimestamp) {
        HandInput input = right ? rightInput : leftInput;
        long now = System.nanoTime();
        boolean requested = handsRequested();
        // Debug pose replay takes precedence over every live source (no controllers needed).
        if (requested) {
            ensureInjection();
            float[] injected = injectedPose(right, now);
            if (injected != null) {
                out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1;
                out[4] = 1;
                poseTimestamp[0] = now;
                // The 3D launcher waits for a controller click, not just a tracked pose.
                // Pulse the confirm/trigger bit so the injected hand can dismiss that modal
                // and demonstrate the replayed motion in the spatial desk.
                out[5] = (now % 3_000_000_000L) < 300_000_000L ? 1 : 0;
                out[6] = 0;
                out[7] = injected[0]; out[8] = injected[1]; out[9] = injected[2];
                if (out.length >= 16) {
                    out[10] = 0; out[11] = 0; out[12] = 0.5f;
                    out[13] = 0.5f; out[14] = 0; out[15] = 0;
                }
                if (now - lastInjectLogNs > 2_000_000_000L) {
                    lastInjectLogNs = now;
                    Log.i("CV10_INJECT", (right ? "R" : "L") + " injected pos=("
                            + String.format(java.util.Locale.ROOT, "%.3f,%.3f,%.3f",
                            injected[0], injected[1], injected[2]) + ")");
                }
                return now;
            }
        }
        // Hand HID reports come in bursts; allow a 1 s gap before treating the controller as
        // stale (STALE_NS=250 ms is for camera/head and is too tight here). Combined with the
        // 5 s offline reset, brief report gaps no longer freeze or reset the hand rotation.
        boolean inputFresh = input != null && now - input.arrivalNs <= 1_000_000_000L;
        if (now - lastHandStateLogNs > 2_000_000_000L) {
            lastHandStateLogNs = now;
            long imuAgeNs = now - (right ? rightImuNs : leftImuNs);
            Log.i("CV10_HAND_POSE", (right ? "R" : "L") + " requested=" + requested +
                    " input=" + (input != null) + " inputFresh=" + inputFresh +
                    " imuAgeMs=" + (rightImuNs > 0 ? imuAgeNs / 1_000_000 : -1) +
                    " imuInit=" + (right ? rightHandImu : leftHandImu).initialized() +
                    " handImuOn=" + handImuOrientationEnabled());
        }
        long lastSeen = right ? lastHandSeenNsRight : lastHandSeenNsLeft;
        // A repeated IMU payload is normal when the controller rests (this firmware sends the
        // same values until it moves), and the old `!imuFrozen` gate untracked the hand in that
        // state, which the user saw as the controller flickering. Only a zero/implausible
        // accelerometer stream means the controller actually stopped reporting.
        boolean handUsable = inputFresh && (right ? rightHandImu : leftHandImu).hasSignal();
        if (handUsable) {
            if (right) lastHandSeenNsRight = now; else lastHandSeenNsLeft = now;
        } else if (lastSeen != 0L && now - lastSeen > 5_000_000_000L) {
            // Controller reports stalled. Reset only the ARM baseline (position geometry) —
            // NEVER the IMU orientation. This kit's HID delivery is bursty and its gyro can
            // repeat a payload for a few frames, which tripped imuFrozen and reset the whole
            // quaternion to identity; the hand then snapped back instead of following rotation.
            // A genuine clock restart is handled separately in updateHand() (forceIntegrate),
            // so there is no need to throw away a perfectly good orientation here.
            if (right) rightArm.reset(); else leftArm.reset();
            OpticalTrack goneTrack = right ? rightOptical : leftOptical;
            goneTrack.reset();
            goneTrack.resetDepth();  // controller offline: the locked distance may be forgotten
            if (right) {
                opticalBaseRight = null;
                opticalBaseAtNsRight = 0L;
                publishedPosRight = null;
                publishedPosAtNsRight = 0L;
                trackOffRight = null;
                trackLastRight = null;
                trackLastNsRight = 0L;
            } else {
                opticalBaseLeft = null;
                opticalBaseAtNsLeft = 0L;
                publishedPosLeft = null;
                publishedPosAtNsLeft = 0L;
                trackOffLeft = null;
                trackLastLeft = null;
                trackLastNsLeft = 0L;
            }
            if (right) lastHandSeenNsRight = 0L; else lastHandSeenNsLeft = 0L;
            Log.i("CV10_HAND_OFFLINE", (right ? "R" : "L") + " controller offline; hand 3DoF released");
        }
        if (!requested || !handUsable) return 0;
        TimedPose sample = right ? rightPose : leftPose;
        boolean tracked = fresh(sample, now);
        String source = tracked ? "SDK" : null;
        // Fallback 1: software PnP from LED blobs — real optical translation, not a fixed offset.
        // Combine the PnP translation with this hand's own IMU orientation so this is a genuine
        // 6DoF pose (real position + real per-hand rotation), not just a translated head pose.
        // If the per-hand IMU is unavailable we still accept the PnP position (head orientation).
        if (!tracked && softwarePnpEnabled()) {
            // Prefer the VIO-fused pose: it carries high-rate IMU dead-reckoned translation
            // updated on every HID sample, and is corrected by optical fixes whenever they
            // exist. Without it the position freezes between/missing PnP solves.
            TimedPose pnpSample = vioFusionEnabled() ? (right ? vioRightPose : vioLeftPose) : null;
            if (!fresh(pnpSample, now)) pnpSample = right ? pnpRightPose : pnpLeftPose;
            if (fresh(pnpSample, now)) {
                long imuNs = right ? rightImuNs : leftImuNs;
                RigOrientation imu = right ? rightHandImu : leftHandImu;
                if (handImuOrientationEnabled() && imuNs > 0 && now - imuNs <= STALE_NS && imu.initialized()) {
                    Cv10KitReport.HmdPose p = pnpSample.pose;
                    sample = new TimedPose(pnpSample.timeNs, Cv10KitReport.HmdPose.synthetic(
                            p.x, p.y, p.z, handQuat(imu, right)));
                } else {
                    sample = pnpSample;
                }
                tracked = true;
                source = "PNP";
            }
        }
        // Fallback 2: live orientation from this hand's own IMU (acc/gyro integration). This is
        // the no-NPU equivalent of the stock libctrl3dof engine: each hand rotates independently,
        // no camera / BLE / vendor HAL needed. Position is still the head-anchored grip because
        // without optical blobs there is no absolute translation; use it only as a rotation.
        if (!tracked && handImuOrientationEnabled()) {
            long imuNs = right ? rightImuNs : leftImuNs;
            RigOrientation imu = right ? rightHandImu : leftHandImu;
            if (imuNs > 0 && now - imuNs <= STALE_NS && imu.initialized()) {
                Cv10KitReport.HmdPose grip = syntheticGripPose(right);
                sample = new TimedPose(now, Cv10KitReport.HmdPose.synthetic(
                        grip.x, grip.y, grip.z, handQuat(imu, right)));
                tracked = true;
                source = "HAND_IMU";
            }
        }
        // Fallback 3: fixed head-anchored grip — keeps the icon lit and buttons usable.
        if (!tracked && syntheticGripEnabled()) {
            Cv10KitReport.HmdPose grip = syntheticGripPose(right);
            // A fresh monotonic timestamp keeps native report_is_fresh() satisfied and is
            // strictly greater than the previous pose, so the relation history advances.
            sample = new TimedPose(now, grip);
            tracked = true;
            source = "SYNTHETIC";
        }
        // Absolute optical position: the LED ring gives a metric position in the head frame,
        // which is exactly where the controller is in space. This is the real 6DoF translation,
        // so the orientation-only arm model below is only the fallback for a hand whose ring is
        // out of view (optical state survives the LED blink gaps through its hold time).
        boolean opticalFixed = false;
        long lastCamNs = lastCameraFrameNs;
        boolean cameraStale = tune.lockPosition
                || (lastCamNs != 0L && now - lastCamNs > 1_000_000_000L);
        if (tracked && tune.absolute) {
            RigOrientation imu = right ? rightHandImu : leftHandImu;
            long imuNs = right ? rightImuNs : leftImuNs;
            OpticalTrack track = right ? rightOptical : leftOptical;
            // The optical branch may only own the position while a fix is actually LIVE. It used
            // to gate on track.valid(now), whose hold is 3 s: after the ring left the view the
            // hand kept being published at the frozen last optical point for up to THREE seconds
            // while the user moved it — measured on device as an unchanged pos with
            // optical age 1566 ms. That is the "it hangs in mid-air and will not move" report.
            // Outside this ~150-250 ms window the arm-model branch below takes over, anchored at
            // the same optical position, so the hand keeps following until the ring returns.
            TimedPose pnpNow = right ? pnpRightPose : pnpLeftPose;
            // `fresh(vioRightPose)` must NOT take part: the HID loop rewrites that pose on every
            // IMU sample, so it is always "fresh" and the optical branch would own the position
            // forever — including after the ring left the view (that was the 3 s freeze).
            // A latched optical base also keeps this branch alive while the LED ring is only
            // briefly out of view; without it the pose fell through to OpticalTrack.position(),
            // whose camera-frame scale (~0.15 m) does not include the +/-0.20 m grip anchor and
            // made the two hands disagree about where "front" is.
            float[] latchedBase = right ? opticalBaseRight : opticalBaseLeft;
            boolean opticalLive = fresh(pnpNow, now) || (track.live(now) && latchedBase != null);
            if (handImuOrientationEnabled() && opticalLive && !cameraStale
                    && imuNs > 0 && now - imuNs <= STALE_NS && imu.initialized()) {
                // TRUE 6DoF position source: the anti-drift optical pose written by
                // fuseHandOptical()/Cv10KitOpticalAnchor. It rotates the camera-frame point by the
                // head pose at CAMERA EXPOSURE and never adds SLAM's drifting head position, so a
                // physically still hand stays put when visual SLAM engages. It is the optical
                // TRUTH only — the filter's absolute state never reaches this path (see
                // fuseHandOptical), which is why it stays inside the physical grip range.
                float[] pos = null;
                long fixNs = 0L;
                boolean freshTruth = fresh(pnpNow, now);
                if (freshTruth) {
                    Cv10KitReport.HmdPose op = pnpNow.pose;
                    pos = new float[] {op.x, op.y, op.z};
                    fixNs = pnpNow.timeNs;
                } else if (latchedBase != null) {
                    // Ring is out of view for a few frames: hold the last world-space fix. The
                    // track's own position() is in the camera/grip-relative frame (it is ~0.15 m
                    // deep and carries no +/-0.20 m grip offset), so mixing it with the PnP world
                    // position put the two hands in different frames.
                    pos = new float[] {latchedBase[0], latchedBase[1], latchedBase[2]};
                    fixNs = right ? opticalBaseAtNsRight : opticalBaseAtNsLeft;
                }
                if (pos == null) {
                    pos = track.position(now);
                    fixNs = now;
                }
                // Deadband against the last ACCEPTED raw optical position, not against the last
                // published one. Comparing with the published value deadlocks: the accepted
                // value is copied into the published value, so the difference stays under the
                // 1.5 cm gate forever and a hand moving slower than ~1.5 cm per frame never
                // moves the controller again ("it hangs in space and will not move"). Measuring
                // against the last accepted sample lets slow travel accumulate until it crosses
                // the gate while a resting controller's +/-1 cm circle-fit wander still cannot.
                float[] lastAccepted = right ? lastRawOpticalRight : lastRawOpticalLeft;
                if (lastAccepted == null) {
                    if (right) lastRawOpticalRight = pos; else lastRawOpticalLeft = pos;
                } else {
                    float ddx = pos[0] - lastAccepted[0];
                    float ddy = pos[1] - lastAccepted[1];
                    float ddz = pos[2] - lastAccepted[2];
                    if (ddx * ddx + ddy * ddy + ddz * ddz < 0.015f * 0.015f) {
                        // Inside the noise gate: keep the LAST ACCEPTED optical position, not the
                        // last PUBLISHED one. The published value also carries the arm-model
                        // delta, which is 0 while an optical fix is fresh and up to ~25 cm when
                        // it is not — copying it here made the pose alternate between
                        // "optical" and "optical+arm" every few frames, i.e. a visible stutter
                        // while the hand was physically still.
                        pos = new float[] {lastAccepted[0], lastAccepted[1], lastAccepted[2]};
                    } else if (right) {
                        lastRawOpticalRight = pos;
                    } else {
                        lastRawOpticalLeft = pos;
                    }
                }
                // Store the optical truth in its own slot: the arm-model branch below anchors on
                // it, and the timestamp is the REAL fix time (not `now`), because it gates both
                // the 150 ms optical-ownership window and the VIO increment window. Only a real
                // PnP solve may latch it — the track's position() does not share this frame and
                // must never become the anchor the arm model is measured from.
                if (freshTruth) {
                    if (right) {
                        opticalBaseRight = pos;
                        opticalBaseAtNsRight = fixNs;
                        armZeroResetPendingRight = true;
                    } else {
                        opticalBaseLeft = pos;
                        opticalBaseAtNsLeft = fixNs;
                        armZeroResetPendingLeft = true;
                    }
                }
                // Interpolate between fixes. The optical track only delivers ~15 poses/s while the
                // rest of the pipeline publishes at HID rate, so publishing the bare fix left the
                // controller stepping in 65 ms increments ("stuttery, then it jumps"). Add the
                // filter's displacement since that fix — bounded, and zero at the fix itself.
                // NOTE: this branch does NOT publish a position any more. It only records the
                // fix; the arm branch below owns the position for EVERY frame (anchor + ring
                // travel), so there is exactly one pipeline and no source-switch step.
                source = source + "+OPTICAL";
            }
        }
        // Orientation-only arm geometry: replace the noisy VIO/PnP position with a wrist
        // position derived purely from head + hand rotation (the native CF20 arm model). This
        // is stable (no IMU double integration, no optical noise) AND responds to real hand
        // motion — raising/lowering/pointing the controller moves the wrist in VR.
        if (tracked && armModelEnabled() && handImuOrientationEnabled()) {
            long imuNs = right ? rightImuNs : leftImuNs;
            RigOrientation imu = right ? rightHandImu : leftHandImu;
            TimedPose head = latest;
            long armDiagNs = System.nanoTime();
            if (armDiagNs - lastArmDiagNs > 2_000_000_000L) {
                lastArmDiagNs = armDiagNs;
                Log.i("CV10_ARM_DIAG", (right ? "R" : "L") + " enabled=" + armModelEnabled() +
                        " imuNs=" + imuNs + " imuAge=" + (imuNs > 0 ? (now - imuNs)/1_000_000 : -1) +
                        " initialized=" + imu.initialized() + " head="
                        + (head != null ? (now - head.timeNs)/1_000_000 + "ms" : "null"));
            }
            if (imuNs > 0 && now - imuNs <= STALE_NS && imu.initialized()) {
                Cv10KitArmModel arm = right ? rightArm : leftArm;
                // With no fresh head SLAM pose (HID-only kit), latest stays null. The native
                // kit head path clears POSITION_VALID (cv10_device.c), so the compositor views
                // the world from the local origin — not from a 1.5 m standing eye height.
                // Anchoring at 0 m puts the wrists ~0.75-1.15 m below the level view (bottom
                // edge); at 1.5 m they sit above it (top edge). A mid eye height of 0.75 m
                // places the wrists just in front of the user, where HelloXR shows them.
                // Only hand/torso ORIENTATION may drive the arm wrist. Including the live head
                // POSITION made an untracked hand follow the head: when the user moved one
                // controller and turned toward it, the other hand slid along (its wrist is
                // headPos + offsets). This path only publishes wrist - armZero, so a constant
                // head position cancels out and the hand follows its own rotation alone.
                float[] hp = new float[] {0f, 0f, 0f};
                float[] hq = head != null
                        ? new float[] {head.pose.qx, head.pose.qy, head.pose.qz, head.pose.qw}
                        : new float[] {0f, 0f, 0f, 1f};
                float[] hqRot = handQuat(imu, right);
                float[] wrist = arm.apply(now, hp, hq, right, hqRot);
                // The arm model starts from whatever pose each hand's IMU reported first, so
                // left and right wrists begin at different heights. Latch that first posture
                // and use only its CHANGE from here on, mounted at a symmetric grip position.
                long zeroAt = right ? armWristZeroAtNsRight : armWristZeroAtNsLeft;
                if (zeroAt == 0L) {
                    zeroAt = now;
                    if (right) armWristZeroAtNsRight = zeroAt; else armWristZeroAtNsLeft = zeroAt;
                }
                float[] armZero = right ? armWristZeroRight : armWristZeroLeft;
                // The arm model's torso heading settles over the first couple of seconds;
                // latching the very first frame would bake that warm-up drift into the home
                // position. Hold the symmetric home until it has settled, then latch.
                float ax = 0f, ay = 0f, az = 0f;
                // An optical fix landed since the last arm frame? Re-latch the zero onto the
                // CURRENT wrist so the arm displacement added to the optical position starts at
                // exactly zero. Previously the zero was latched once (plus an 8 s ease), so when
                // the ring dropped out the suppressed-then-released arm delta was already
                // saturated at the clamp and the published pose jumped ~10 cm in one frame.
                boolean pendingZeroReset = right ? armZeroResetPendingRight : armZeroResetPendingLeft;
                if (pendingZeroReset) {
                    if (right) armZeroResetPendingRight = false; else armZeroResetPendingLeft = false;
                    armZero = wrist.clone();
                    if (right) armWristZeroRight = armZero; else armWristZeroLeft = armZero;
                    if (right) armZeroEaseNsRight = now; else armZeroEaseNsLeft = now;
                }
                if (now - zeroAt >= 2_000_000_000L) {
                    if (armZero == null) {
                        armZero = wrist.clone();
                        if (right) armWristZeroRight = armZero; else armWristZeroLeft = armZero;
                    } else {
                        // Slowly re-center the arm zero toward the current wrist. The arm model
                        // starts from each hand's first IMU posture, so a latched zero bakes in a
                        // constant offset: with the hand at rest the controller sat ~0.4 m away
                        // from the grip ("drifted"). With an 8 s time constant the zero cannot
                        // follow deliberate movement (so raising/lowering/side-to-side still
                        // moves the controller), but a resting hand slowly returns to the grip
                        // point instead of parking at an arbitrary startup offset. Never resets
                        // orientation — that path is handled separately on genuine offline.
                        long easeAt = right ? armZeroEaseNsRight : armZeroEaseNsLeft;
                        double dtn = easeAt > 0L && now > easeAt ? (now - easeAt) * 1e-9 : 0;
                        float ease = (float) (1.0 - Math.exp(-dtn / 8.0));
                        armZero[0] += ease * (wrist[0] - armZero[0]);
                        armZero[1] += ease * (wrist[1] - armZero[1]);
                        armZero[2] += ease * (wrist[2] - armZero[2]);
                    }
                    if (right) armZeroEaseNsRight = now; else armZeroEaseNsLeft = now;
                    // Arm-model wrist geometry is NOT a linear displacement: pointing swings the
                    // geometric wrist on an arc that reaches well past half a metre even when the
                    // hand barely translated. Keep a small cap (6 cm): this path only runs when
                    // the ring was never optically acquired, and a large cap made rotating the
                    // controller in place look like the hand teleporting.
                    // Cap the arm-model contribution hard (7 cm, was 25 cm). Measured on device:
                    // a 90 deg wrist rotation in 400 ms is normal aiming motion, and the arm
                    // geometry swings the wrist on a ~0.6 m arc, so a 0.40 gain saturated the old
                    // 0.25 m clamp and published a 0.35-0.49 m step — the user's "it jumps far
                    // away". This path cannot tell translation from rotation, so it is now only a
                    // hint on top of the ring offset, never the motion itself.
                    ax = clampWristDelta(wrist[0] - armZero[0], 0.20f, 0.07f);
                    ay = clampWristDelta(wrist[1] - armZero[1], 0.20f, 0.07f);
                    az = clampWristDelta(wrist[2] - armZero[2], 0.20f, 0.07f);
                    // The kit hand IMU's pitch axis is inverted relative to the handle frame the
                    // arm model expects (the CF20 model was fed a vendor-calibrated quaternion;
                    // the kit path feeds the raw IMU integration). On device, raising the
                    // controller produced a NEGATIVE wrist Y, so the model went down. Invert the
                    // vertical displacement for both hands, and keep X/Z unchanged.
                    ay = -ay;
                }
                // Low-pass the arm delta only enough to reject single-frame spikes. A long
                // (150 ms) filter made deliberate hand motion feel laggy and muted compared to
                // the 1:1 response of 3DoF rotation; 50 ms keeps it responsive while the clamp
                // above still bounds any pathological rotation swing.
                {
                    float[] armSm = right ? smoothedArmRight : smoothedArmLeft;
                    long armSmAt = right ? smoothedArmAtNsRight : smoothedArmAtNsLeft;
                    if (armSm == null) {
                        armSm = new float[] {ax, ay, az};
                        if (right) smoothedArmRight = armSm; else smoothedArmLeft = armSm;
                    } else {
                        float alpha = 1f;
                        if (armSmAt != 0L && now > armSmAt) {
                            double dtn = (now - armSmAt) * 1e-9;
                            alpha = (float) (1.0 - Math.exp(-dtn / 0.05));
                        }
                        armSm[0] += alpha * (ax - armSm[0]);
                        armSm[1] += alpha * (ay - armSm[1]);
                        armSm[2] += alpha * (az - armSm[2]);
                        ax = armSm[0]; ay = armSm[1]; az = armSm[2];
                    }
                    if (right) smoothedArmAtNsRight = now; else smoothedArmAtNsLeft = now;
                }
                float homeX = right ? 0.22f : -0.22f;
                final float homeY = -0.25f, homeZ = -0.35f;
                Cv10KitReport.HmdPose p = sample.pose;
                // Re-apply the optical/VIO relative displacement captured before this override.
                // It is measured against the latched grip anchor, so it adds true translation
                // (left/right, up/down, forward/back) without disturbing the symmetric mount.
                float[] anchor = right ? gripAnchorRight : gripAnchorLeft;
                float dx = 0f, dy = 0f, dz = 0f;
                if (anchor != null) {
                    // Prefer the raw optical solve over the VIO pose: the Kalman filter is
                    // tuned for stability and lags fast hand movement by hundreds of ms.
                    TimedPose optical = right ? pnpRightPose : pnpLeftPose;
                    float opticalQuality = right ? lastOpticalQualityRight : lastOpticalQualityLeft;
                    // The camera alternates between real LED clusters and ~20 false blobs from
                    // screen reflections. A low-quality solve must not yank the wrist; hold the
                    // last good translation until a confident PnP fix arrives.
                    boolean useOptical = fresh(optical, now) && opticalQuality >= 0.05f;
                    Cv10KitReport.HmdPose sourcePose = useOptical ? optical.pose : p;
                    float rx = clampWristDelta(sourcePose.x - anchor[0], 2.0f, 0.4f);
                    float ry = clampWristDelta(sourcePose.y - anchor[1], 2.0f, 0.4f);
                    float rz = clampWristDelta(sourcePose.z - anchor[2], 1.0f, 0.25f);
                    // 25 ms low-pass: enough to remove per-frame detector noise, short enough
                    // that the controller follows the hand instead of trailing it.
                    long smoothAt = right ? smoothedDeltaAtNsRight : smoothedDeltaAtNsLeft;
                    float[] smooth = right ? smoothedDeltaRight : smoothedDeltaLeft;
                    if (smooth == null) {
                        smooth = new float[] {rx, ry, rz};
                        if (right) smoothedDeltaRight = smooth; else smoothedDeltaLeft = smooth;
                    } else {
                        // No confident optical fix: keep the previous translation instead of
                        // following the VIO pose, which is driven by the same noisy blobs.
                        if (!useOptical) {
                            rx = smooth[0]; ry = smooth[1]; rz = smooth[2];
                        }
                        float alpha = 1f;
                        if (smoothAt != 0L && now > smoothAt) {
                            double dt = (now - smoothAt) * 1e-9;
                            alpha = (float) (1.0 - Math.exp(-dt / 0.025));
                        }
                        smooth[0] += alpha * (rx - smooth[0]);
                        smooth[1] += alpha * (ry - smooth[1]);
                        smooth[2] += alpha * (rz - smooth[2]);
                    }
                    if (right) smoothedDeltaAtNsRight = now; else smoothedDeltaAtNsLeft = now;
                    // The locator camera's X/Y axes are mirrored relative to the HMD on this
                    // kit: physical left/right and up/down produced reversed optical deltas.
                    // Keep Z (forward/back) unchanged.
                    dx = -smooth[0]; dy = -smooth[1]; dz = smooth[2];
                }
                // Use the fused VIO position as the world-anchored base: it already contains
                // the optical delta relative to gripAnchor. Adding the raw optical delta again
                // double-counts it and mixes the grip frame with the arm-model wrist frame.
                // The arm model only contributes its change from the latched first posture.
                // The world-anchored base MUST carry real translation, otherwise the hand only
                // rotates (3DoF) and never follows the controller moving through space. The VIO
                // fusion filter is that translation: it integrates gravity-compensated hand IMU
                // acceleration at HID rate and is corrected by every optical fix. With no optical
                // fix it still dead-reckons from the grip anchor, so it is the only base that
                // tracks physical translation. Using a fixed OpticalTrack last-fix here (the old
                // behaviour) froze translation completely: dx/dy/dz below were computed but never
                // applied to the published pose, so the wrist sat at the anchor + arm rotation.
                // 3DoF-style stable position: anchor the hand at a FIXED world grip point and
                // let the arm model (head + hand orientation -> geometric wrist) supply ALL
                // translation. The arm model never integrates acceleration, so unlike VIO it
                // cannot drift — it is the same reason 3DoF controllers feel rock-solid: the
                // pose comes from gyro orientation + geometry, never from double-integrated IMU.
                // VIO translation was tried here and always crept away (accel bias integrated
                // twice), so it is deliberately NOT used as the base. Optical, when available,
                // is handled by the opticalFixed branch above and never reaches this code.
                // World-locked grip for a hand with no optical fix. This used to be recomputed
                // from the live head pose every frame, so turning the head to look at one
                // controller dragged the OTHER (untracked) controller along with the view —
                // the user reads that as "moving one hand moves the other". Latch the first
                // world grip once and keep the hand still until its own ring shows up.
                float[] opticalBase = right ? opticalBaseRight : opticalBaseLeft;
                // The camera can be closed/stopped while the hand IMUs keep running. A stale
                // optical base from when the handle was close to the glasses then parked the
                // controller against the face forever. With no camera frames for >1 s, fall
                // back to the fixed arm-length anchor instead.
                // With position lock requested, ignore any latched optical fix entirely: the
                // user wants the controller pinned to the head-relative arm grip (fixed to the
                // arm, following the headset). A stale opticalBase would otherwise take priority
                // in the basePos selection below and leave the hand parked at an arbitrary
                // world point instead of following the view.
                if (cameraStale || (lastCameraFrameNs != 0L
                        && System.nanoTime() - lastCameraFrameNs > 1_000_000_000L)) {
                    opticalBase = null;
                }
                float[] worldAnchor = right ? gripAnchorRight : gripAnchorLeft;
                if (worldAnchor == null) {
                    // A world-fixed grip. This used to take syntheticGripPose(), which rotates a
                    // 45 cm offset by the FULL head orientation: a hand whose first frame
                    // arrived while the user looked up was anchored above the head (measured
                    // y=+0.69) and, with the timed release removed, stayed there forever —
                    // the "it floats up" report. A fixed offset cannot drift.
                    worldAnchor = new float[] {right ? 0.20f : -0.20f, -0.22f, -0.45f};
                    if (right) gripAnchorRight = worldAnchor; else gripAnchorLeft = worldAnchor;
                }
                // A hand that has never been optically tracked would otherwise sit at the fixed
                // grip, which is 27 cm behind a tracked hand (device: z=-0.406 vs -0.139). Once
                // the other hand has a real optical base, put this hand beside it at the same
                // depth (+/-30 cm in the head frame). It is a symmetric prior, not a drift:
                // it is latched once and replaced by this hand's own optical fix when one comes.
                float[] otherBase = right ? opticalBaseLeft : opticalBaseRight;
                boolean anchorFromOther = right ? rightAnchorFromOther : leftAnchorFromOther;
                if (opticalBase == null && otherBase != null && !anchorFromOther) {
                    float[] hd = headPoseAt(now, now);
                    float[] lateral = rotateByQuat(hd[3], hd[4], hd[5], hd[6],
                            right ? 0.30f : -0.30f, 0f, 0f);
                    worldAnchor = new float[] {
                            otherBase[0] + lateral[0],
                            otherBase[1] + lateral[1],
                            otherBase[2] + lateral[2]};
                    if (right) {
                        gripAnchorRight = worldAnchor;
                        rightAnchorFromOther = true;
                    } else {
                        gripAnchorLeft = worldAnchor;
                        leftAnchorFromOther = true;
                    }
                }
                if (cameraStale) {
                    // Head-relative arm anchor: follow the headset and keep the hand at arm's
                    // length in front of it, instead of a world-fixed point that the user
                    // leaves behind when walking or turning.
                    // Only the head's TRAVEL and orientation may enter here. The head's
                    // absolute position carries the SLAM/fallback eye height (~1.08 m); adding
                    // it parked this hand at y=+0.86 while the optical track (grip-relative)
                    // put the other hand at y=-0.12, i.e. one controller hung a metre above
                    // the other and never came down. Keep the local vertical offset alone.
                    float[] hd = headPoseAt(now, now);
                    float[] local = rotateByQuat(hd[3], hd[4], hd[5], hd[6],
                            right ? 0.20f : -0.20f, -0.22f, -0.45f);
                    float[] headDelta = headDeltaFrom(hd[0], hd[1], hd[2]);
                    worldAnchor = new float[] {
                            headDelta[0] + local[0], local[1], headDelta[2] + local[2]};
                }
                double[] basePos;
                // ONE position pipeline for every frame: a fixed grip anchor + the hand's real
                // ring travel + (small) arm-model response. This replaces the previous design,
                // which switched between "optical base + VIO increment", "world anchor" and a
                // rotation-driven arm arc; each switch was a step of 10-40 cm and the arm arc
                // alone converted a 90 deg wrist rotation (measured: 90 deg in 400 ms) into a
                // 0.4 m position jump because it swings a wrist on a ~0.6 m arc.
                float[] ringOff = trackOffset(right, now);
                float[] anchorNow = worldAnchor;
                // A real PnP fix is absolute. Re-centre the anchor onto (fix - ringOff) at a
                // limited rate instead of publishing it directly: the anchor then converges to
                // the true position within a few fixes while a single bad solve can move it by
                // at most ANCHOR_FIX_MAX_STEP, and the frame-to-frame pose stays continuous.
                TimedPose anchorFix = right ? pnpRightPose : pnpLeftPose;
                if (fresh(anchorFix, now)) {
                    float wx = anchorFix.pose.x - ringOff[0];
                    float wy = anchorFix.pose.y - ringOff[1];
                    float wz = anchorFix.pose.z - ringOff[2];
                    float ex = wx - anchorNow[0];
                    float ey = wy - anchorNow[1];
                    float ez = wz - anchorNow[2];
                    float em = (float) Math.sqrt(ex * ex + ey * ey + ez * ez);
                    if (em > 1e-3f) {
                        float s = Math.min(ANCHOR_FIX_MAX_STEP, em * ANCHOR_FIX_GAIN) / em;
                        anchorNow = new float[] {
                                anchorNow[0] + ex * s,
                                anchorNow[1] + ey * s,
                                anchorNow[2] + ez * s};
                        if (right) gripAnchorRight = anchorNow; else gripAnchorLeft = anchorNow;
                    }
                }
                basePos = new double[] {
                        anchorNow[0] + ringOff[0],
                        anchorNow[1] + ringOff[1],
                        anchorNow[2] + ringOff[2]};
                TimedPose liveVio = right ? vioRightPose : vioLeftPose;
                boolean vioBase = vioFusionEnabled() && !cameraStale && fresh(liveVio, now);
                // Is the filter actually translating? A forced-zero acceleration plus no optical
                // fix leaves the state exactly where it was, but predict() still timestamps it
                // every HID sample, so `fresh()` says yes while nothing moves. Compared against a
                // reference sampled VIO_MOVE_WINDOW_NS ago: a hand moving 5 cm/s covers 1.5 cm in
                // that window (the threshold), an idle filter covers only a few millimetres.
                boolean vioTranslating = false;
                if (vioBase) {
                    float vx = liveVio.pose.x, vy = liveVio.pose.y, vz = liveVio.pose.z;
                    float[] ref = right ? vioMoveRefRight : vioMoveRefLeft;
                    long refNs = right ? vioMoveRefAtNsRight : vioMoveRefAtNsLeft;
                    if (ref == null || now < refNs || now - refNs > VIO_MOVE_WINDOW_NS) {
                        ref = new float[] {vx, vy, vz};
                        if (right) { vioMoveRefRight = ref; vioMoveRefAtNsRight = now; }
                        else { vioMoveRefLeft = ref; vioMoveRefAtNsLeft = now; }
                    }
                    float mdx = vx - ref[0], mdy = vy - ref[1], mdz = vz - ref[2];
                    if (mdx * mdx + mdy * mdy + mdz * mdz >= VIO_MOVE_MIN * VIO_MOVE_MIN) {
                        // Latch the moment real translation was seen. The reference is reset every
                        // window, so a steady 10 cm/s hand covers 3 cm per window and crosses the
                        // 1.5 cm threshold only in the second half of each one — without this hold
                        // the arm-delta suppression would flicker on/off every 300 ms and the
                        // published position would jerk.
                        if (right) vioMoveAtNsRight = now; else vioMoveAtNsLeft = now;
                    }
                    long movedAt = right ? vioMoveAtNsRight : vioMoveAtNsLeft;
                    vioTranslating = movedAt != 0L && now >= movedAt
                            && now - movedAt <= VIO_MOVE_HOLD_NS;
                }
                if (now - lastArmBaseLogNs > 2_000_000_000L) {
                    lastArmBaseLogNs = now;
                    float[] hd = headPoseAt(now, now);
                    Log.i("CV10_ARM_BASE", (right ? "R " : "L ") + String.format(java.util.Locale.ROOT,
                            "base=(%.3f,%.3f,%.3f) vioT=%b off=(%.3f,%.3f,%.3f) wrist=(%.3f,%.3f,%.3f) armDelta=(%.3f,%.3f,%.3f) anchor=(%.3f,%.3f,%.3f) headQ=(%.3f,%.3f,%.3f,%.3f)",
                            basePos[0], basePos[1], basePos[2], vioTranslating,
                            ringOff[0], ringOff[1], ringOff[2],
                            wrist[0], wrist[1], wrist[2], ax, ay, az,
                            anchorNow[0], anchorNow[1], anchorNow[2],
                            hd[3], hd[4], hd[5], hd[6]));
                }
                // Head-anchored grip + arm-model delta: the grip point tracks the head (so the
                // controller stays in front of the view), while the arm geometry supplies real
                // up/down/left/right response as the hand moves — the "3DoF-style" feel the user
                // expects, where the icon follows the hand instead of sitting frozen. The arm
                // zero now slowly re-centers (see above), so this motion never accumulates into
                // the permanent offset that previously read as drift. Rotation still follows the
                // gyro 1:1 with dynamic extrapolation below. Optical fixes, when available, take
                // the separate opticalFixed branch above.
                // When the base is a real optical position, do NOT add the arm-model delta: that
                // geometry is derived from the hand rotation, so rotating the controller in place
                // swung the published position by up to the 15 cm clamp - read as teleporting.
                // Optical fixes already carry the true translation.
                // Optical fixes arrive in short bursts on this kit (the LED ring is only in view
                // for 2-3 s at a time). A permanently latched optical base froze the hand
                // completely between bursts, which the user experienced as "it cannot move".
                // While fixes are fresh keep the base exactly at the optical position (no arm
                // delta: rotating in place must not swing the wrist). Once the ring has been
                // gone for a second, keep the last optical position as the base but re-enable
                // the arm-model displacement, so the hand still follows orientation until the
                // ring returns.
                // Once a real optical position exists it IS the controller's world position.
                // This branch used to re-add the arm-model delta after 1 s without a fix, which
                // swings the hand up to 6 cm with every wrist rotation and glides it back when
                // the ring reappears: on device that reads as "the controller always floats".
                // Keep the last optical position and wait for the ring instead.
                // The arm-model delta is suppressed whenever a real translation source exists, so
                // a wrist rotation cannot swing the published position (that read as teleporting).
                // But a STALE VIO base is not a translation source: with both the accelerometer
                // residual and the optical ring unavailable the filter holds its last position
                // forever, and suppressing the arm delta on top of that froze the controller
                // outright. This is what the user described as "it hangs in space and cannot be
                // moved" — the hand was waving (measured), the published pose never changed.
                // When VIO is not translating, let the arm geometry supply the movement again;
                // as soon as the filter or an optical fix really moves, the delta drops out.
                // The arm-model delta must ONLY be dropped while a REAL translation source is
                // fresh. `opticalBase != null` was used instead, and an optical base is latched
                // for the rest of the session (it is only cleared on hand offline), so after the
                // FIRST ring ever seen the arm delta was suppressed forever. With a lost ring and
                // a VIO filter that is not translating (slow hand motion below the ZUPT floor),
                // basePos was frozen and no delta was added: hand waving, controller nailed to a
                // point — the "stuck in mid-air" report. Use the AGE of the last optical fix.
                boolean opticalFreshNow = opticalBase != null
                        && (right ? opticalBaseAtNsRight : opticalBaseAtNsLeft) != 0L
                        && now - (right ? opticalBaseAtNsRight : opticalBaseAtNsLeft)
                                < OPTICAL_FRESH_NS;
                // Only a LIVE optical fix may suppress the arm delta. `vioBase && vioTranslating`
                // used to be part of this test, but the filter's "translation" is computed from
                // its own absolute state — which is exactly the quantity that double-integrates
                // away on this kit. A drifting filter therefore claimed to be translating and
                // suppressed the only signal that was still physically meaningful.
                // Also suppressed while the ring is actually delivering fixes: the ring offset is
                // integrated into basePos every frame, so the arm term can only double-count. On
                // device the arm term sat pinned at its +/-7 cm clamp for entire recordings (the
                // wrist is never at the latched zero), which read as a constant 7 cm wobble on
                // top of a hand that was otherwise following correctly.
                boolean ringLive = (right ? rightOptical : leftOptical).live(now);
                boolean armDeltaSuppressed = opticalFreshNow || ringLive || cameraStale;
                float axUse = armDeltaSuppressed ? 0f : ax;
                float ayUse = armDeltaSuppressed ? 0f : ay;
                float azUse = armDeltaSuppressed ? 0f : az;
                sample = new TimedPose(now, Cv10KitReport.HmdPose.synthetic(
                        (float) (basePos[0] + axUse), (float) (basePos[1] + ayUse), (float) (basePos[2] + azUse),
                        new float[] {p.qx, p.qy, p.qz, p.qw}));
                source = source + "+ARM";
            }
        }
        if (tracked) {
            // Huawei VrPoseState::predictPose: extrapolate from the sample time to the photon
            // time using the gyro-derived angular velocity and the VIO velocity. This removes
            // the remaining pipeline lag without amplifying optical noise.
            // Dynamic extrapolation: use the ACTUAL age of this hand's IMU sample. The loop's
            // age is bimodal (5-10 ms when idle, 50-90 ms when a camera frame was processed),
            // so a fixed 70 ms would overshoot on fresh samples and still lag on stale ones.
            // Clamp to [0,100] ms so a broken/stalled clock cannot spin the prediction.
            long imuSampleNs = right ? rightImuNs : leftImuNs;
            long ageNs = imuSampleNs > 0 ? now - imuSampleNs : PREDICT_NS;
            if (ageNs < 0L) ageNs = 0L;
            if (ageNs > 100_000_000L) ageNs = 100_000_000L;
            Cv10KitReport.HmdPose pose = sample.pose;
            // No position extrapolation: VIO velocity is double-integrated IMU and would
            // reintroduce the very drift this arm-model path avoids. Rotation is still
            // extrapolated below from the gyro (3DoF-style, stable).
            RigOrientation poseImu = right ? rightHandImu : leftHandImu;
            float px = pose.x, py = pose.y, pz = pose.z;
            float[] wHandle = handOmega(poseImu, right);
            float wx = wHandle[0], wy = wHandle[1], wz = wHandle[2];
            // OEM VrPoseState::predictPose anti-drift guard (see Cv10KitPosePredictor):
            // the old "omega > 1e-4f" extrapolated the residual gyro bias every frame, which
            // integrated into a slowly rotating controller when held still. The OEM keeps the
            // pose when the predicted turn <= 0.004 rad, and shortens the window at high rate.
            // dt is this hand's sample age in ns; pass it straight through (class clamps 0..100ms).
            float[] predicted = Cv10KitPosePredictor.predict(
                    pose.qx, pose.qy, pose.qz, pose.qw, wx, wy, wz, ageNs);
            float qx = predicted[0], qy = predicted[1], qz = predicted[2], qw = predicted[3];
            float yawOffset = right ? kitYawOffsetRight : kitYawOffsetLeft;
            if (Math.abs(yawOffset) > 1e-4f) {
                float[] yawQ = quatMul(0f, (float) Math.sin(yawOffset * 0.5f), 0f,
                        (float) Math.cos(yawOffset * 0.5f), qx, qy, qz, qw);
                float len = (float) Math.sqrt(yawQ[0]*yawQ[0] + yawQ[1]*yawQ[1] +
                        yawQ[2]*yawQ[2] + yawQ[3]*yawQ[3]);
                qx = yawQ[0] / len; qy = yawQ[1] / len; qz = yawQ[2] / len; qw = yawQ[3] / len;
            }
            sample = new TimedPose(now, Cv10KitReport.HmdPose.synthetic(
                    px, py, pz, new float[] {qx, qy, qz, qw}));
        }
        // Glide the published position: the optical position, the fused VIO position and the
        // arm-model base are three different answers, and the ring drops in and out every few
        // frames, so a hard switch made the controller teleport ("it jumps far away").
        // Two limits, applied together:
        //   * a short 30 ms low-pass for optical noise;
        //   * a SPEED limit (0.5 m/s) that only engages on a large discrepancy. A pure
        //     exponential glide is worst exactly where it matters: on a 30 cm step it covers
        //     63 % of the distance in the first time constant, which still looks like a jump.
        //     Rate-limiting spreads that step over 0.6 s of even motion. Small discrepancies
        //     (normal hand travel, <= 8 cm per frame) bypass the limit entirely, so real motion
        //     keeps its full responsiveness.
        if (tracked) {
            float[] target = new float[] {sample.pose.x, sample.pose.y, sample.pose.z};
            // The position pipeline integrates ring travel onto an anchor that PnP re-centres;
            // a run of bad-depth fixes could walk it far outside arm's reach. Clamp to the
            // reachable sphere around the head BEFORE smoothing so the glide cannot drag a
            // multi-metre target back through the view.
            clampArmReach(target, now);
            float[] smooth = right ? publishedPosRight : publishedPosLeft;
            long smoothAt = right ? publishedPosAtNsRight : publishedPosAtNsLeft;
            if (smooth == null) {
                smooth = target;
                if (right) publishedPosRight = smooth; else publishedPosLeft = smooth;
            } else {
                float alpha = 0f;
                if (smoothAt != 0L && now > smoothAt) {
                    // Clamp the step interval: this method is called several times per display
                    // frame by the runtime, so consecutive calls can share the same `now` (dt=0)
                    // and a long stall must not release a large jump. dt is bounded to
                    // [5,60] ms, which caps a single correction at PUBLISH_MAX_SPEED*0.06 m.
                    double dtn = (now - smoothAt) * 1e-9;
                    if (dtn < 0.005) dtn = 0.005;
                    if (dtn > 0.060) dtn = 0.060;
                    double dx = target[0] - smooth[0], dy = target[1] - smooth[1], dz = target[2] - smooth[2];
                    double jump = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    double alphaLp = 1.0 - Math.exp(-dtn / 0.03);
                    if (jump <= PUBLISH_FREE_JUMP) {
                        alpha = (float) alphaLp;
                    } else {
                        double alphaRate = PUBLISH_MAX_SPEED * dtn / jump;
                        alpha = (float) Math.min(alphaLp, alphaRate);
                    }
                }
                smooth[0] += alpha * (target[0] - smooth[0]);
                smooth[1] += alpha * (target[1] - smooth[1]);
                smooth[2] += alpha * (target[2] - smooth[2]);
            }
            if (right) publishedPosAtNsRight = now; else publishedPosAtNsLeft = now;
            sample = new TimedPose(sample.timeNs, Cv10KitReport.HmdPose.synthetic(
                    smooth[0], smooth[1], smooth[2],
                    new float[] {sample.pose.qx, sample.pose.qy, sample.pose.qz, sample.pose.qw}));
        }
        if (tracked && now - lastHandTrackedLogNs > tune.poseLogMs * 1_000_000L) {
            lastHandTrackedLogNs = now;
            Log.i("CV10_HAND_POSE", (right ? "R" : "L") + " " + source +
                    " imuAgeMs=" + (now - (right ? rightImuNs : leftImuNs)) / 1_000_000 +
                    " optical=" + opticalDiag(right, now) +
                    " pos=(" + sample.pose.x + "," + sample.pose.y + "," + sample.pose.z + ") quat=(" +
                    sample.pose.qx + "," + sample.pose.qy + "," + sample.pose.qz + "," + sample.pose.qw + ")");
        }
        out[4] = tracked ? 1 : 0;
        poseTimestamp[0] = tracked ? sample.timeNs : 0;
        // Keep the original Simple-select trigger behavior: the launcher has always used the
        // raw sign here, and the analog deadzone below must not disable a physical click.
        out[5] = (input.data.buttons & Cv10KitReport.Hand.CONFIRM) != 0 || input.data.trigger > 0 ? 1 : 0;
        out[6] = (input.data.buttons & Cv10KitReport.Hand.BACK) != 0 ? 1 : 0;
        // Diagnostic: log the first trigger/grip presses so the actual HID range and direction
        // can be read from logcat without guessing (at most 5 Hz while a control is held).
        if ((Math.abs(input.data.trigger) > 80f || Math.abs(input.data.grip) > 120f ||
                input.data.buttons != 0 || (input.data.touches & 0x10) != 0 ||
                input.data.gripTouch != 0) &&
                now - lastKitInputLogNs > 200_000_000L) {
            lastKitInputLogNs = now;
            Log.i("CV10_KIT_INPUT", (right ? "R" : "L") + " trigger=" + input.data.trigger
                    + " grip=" + input.data.grip + " buttons=0x" + Integer.toHexString(input.data.buttons)
                    + " touches=0x" + Integer.toHexString(input.data.touches)
                    + " gripTouch=" + input.data.gripTouch
                    + " stick=(" + input.data.stickX + "," + input.data.stickY + ")");
        }
        // Extra kit hardware the Simple controller profile cannot express (ALVR/SteamVR bind
        // the Oculus Touch profile): trigger/grip normalized to 0..1, stick axes, button and
        // touch masks. Native kit devices expose these as XRT_INPUT_TOUCH_* so every suggested
        // ALVR binding finds a source instead of being rejected. out[0..9] keeps the old
        // 10-float contract used by the JVM self-tests; only the 16-float buffer gets these.
        if (out.length >= 16) {
            out[10] = kitAnalog(input.data.trigger, KIT_TRIGGER_DEADZONE, right, true);
            out[11] = kitAnalog(input.data.grip, KIT_GRIP_DEADZONE, right, false);
            out[12] = input.data.stickX;
            out[13] = tune.stickYInvert ? 1f - input.data.stickY : input.data.stickY;
            // Home gesture aligned with CF20/phone: while held the HOME bit
            // (0x02 in the kit mask) is withheld; a long press fires the
            // native view recenter and emits nothing, a short press pulses
            // on release.
            int kitButtons = input.data.buttons;
            int hi = right ? 1 : 0;
            if ((kitButtons & 0x02) != 0) {
                if (homeSinceNs[hi] == 0) {
                    homeSinceNs[hi] = now;
                } else if (!homeFired[hi] && now - homeSinceNs[hi] > 600_000_000L) {
                    homeFired[hi] = true;
                    Cv10ControllerLauncherInput.requestViewRecenterNow();
                    Log.i("Cv10KitTracking", "long-press HOME recentered view");
                }
                kitButtons &= ~0x02;
            } else {
                if (homeSinceNs[hi] != 0 && !homeFired[hi]) {
                    homePulseUntilNs[hi] = now + 200_000_000L;
                }
                homeSinceNs[hi] = 0;
                homeFired[hi] = false;
                if (now < homePulseUntilNs[hi]) kitButtons |= 0x02;
            }
            out[14] = kitButtons;
            // 0x22 bit0 is a grip/contact state, not the trigger: in the motion3/motion4
            // captures (pushing the hand back and forth, no trigger press) it stays high for
            // 34-44% of the samples. Pack it for diagnostics but do NOT let native turn it
            // into a trigger. The analog trigger now reaches native through out[10].
            out[15] = input.data.touches | (input.data.gripTouch << 8);
        }
        if (tracked) {
            Cv10KitReport.HmdPose pose = sample.pose;
            out[0] = pose.qx;
            out[1] = pose.qy;
            out[2] = pose.qz;
            out[3] = pose.qw;
            out[7] = pose.x + (right ? tune.posXRight : tune.posXLeft);
            float outY = pose.y + (right ? tune.posYRight : tune.posYLeft);
            out[8] = tune.invertY ? -outY : outY;
            out[9] = pose.z + (right ? tune.posZRight : tune.posZLeft);
        }
        return input.arrivalNs;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        boolean handsRequested = intent.getBooleanExtra(EXTRA_HANDS, false);
        // A session can be started head-only (START OPENXR HEAD TRACKING) before the
        // capability probe or the 6DoF KIT button asks for hands. The hand SDK is built
        // once when the worker starts, so a head-only worker can never serve hands.
        // Upgrade it in place: stop the old worker, release the camera/USB, and start a
        // fresh one with hands enabled. Without this the late hands=true intent was
        // silently dropped and SteamVR never saw a controller (trackingHands stayed false).
        if (worker != null) {
            if (handsRequested && !trackingHands) {
                Thread old = worker;
                Log.i("CV10_HAND_POSE", "upgrading locator worker to hands mode");
                old.interrupt();
                try {
                    old.join(2000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                worker = null;
                trackingWorker = null;
                trackingHands = false;
                leftInput = rightInput = null;
                leftPose = rightPose = null;
                pnpLeftPose = pnpRightPose = null;
                vioLeftPose = vioRightPose = null;
                vioMoveRefLeft = vioMoveRefRight = null;
                vioFixSnapLeft = vioFixSnapRight = null;
                vioMoveAtNsLeft = vioMoveAtNsRight = 0L;
                leftVio.reset();
                rightVio.reset();
                leftOpticalAnchor.reset();
                rightOpticalAnchor.reset();
                gripAnchorLeft = gripAnchorRight = null;
                leftAnchorFromOther = rightAnchorFromOther = false;
                armWristZeroLeft = armWristZeroRight = null;
                armWristZeroAtNsLeft = armWristZeroAtNsRight = 0L;
                armZeroEaseNsLeft = armZeroEaseNsRight = 0L;
                armZeroResetPendingLeft = armZeroResetPendingRight = false;
                smoothedDeltaLeft = smoothedDeltaRight = null;
                smoothedDeltaAtNsLeft = smoothedDeltaAtNsRight = 0L;
                smoothedArmLeft = smoothedArmRight = null;
                smoothedArmAtNsLeft = smoothedArmAtNsRight = 0L;
                opticalBaseLeft = opticalBaseRight = null;
                opticalBaseAtNsLeft = opticalBaseAtNsRight = 0L;
                publishedPosLeft = publishedPosRight = null;
                publishedPosAtNsLeft = publishedPosAtNsRight = 0L;
                trackOffLeft = trackOffRight = null;
                trackLastLeft = trackLastRight = null;
                trackLastNsLeft = trackLastNsRight = 0L;
                lastRawOpticalLeft = lastRawOpticalRight = null;
                headRefSet = false;
                ringOwner = -1;
                ringOwnerU = ringOwnerV = 0f;
                ringOwnerNs = 0L;
                lastHomeEaseNsLeft = lastHomeEaseNsRight = 0L;
                lastOpticalQualityLeft = lastOpticalQualityRight = 0f;
                lastOpticalTargetLeft = lastOpticalTargetRight = null;
                lastOpticalTargetNsLeft = lastOpticalTargetNsRight = 0L;
                lastHandSeenNsLeft = lastHandSeenNsRight = 0L;
                lastHeadYaw = Float.NaN;
                kitYawOffsetLeft = kitYawOffsetRight = 0f;
                leftHandYawAlign = rightHandYawAlign = 0f;
                leftHandYawAligned = rightHandYawAligned = false;
                leftHandZeroInv = rightHandZeroInv = null;
                leftHandRestCal = rightHandRestCal = null;
                leftHandZeroed = rightHandZeroed = false;
            } else {
                return START_NOT_STICKY;
            }
        }
        try {
            showNotification();
            if (trackingWorker != null) throw new IOException("Wait for the previous locator session to close.");
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            UsbManager usb = getSystemService(UsbManager.class);
            if (device == null || usb == null || device.getVendorId() != Cv10KitReport.VENDOR_ID ||
                    device.getProductId() != Cv10KitReport.PRODUCT_ID || !usb.hasPermission(device)) {
                throw new IOException("Android USB permission is required for the locator.");
            }
            status = "Starting OpenXR locator tracking…";
            boolean hands = handsRequested;
            trackingHands = hands;
            kit = device;
            worker = new Thread(() -> runTracking(usb, device, hands), "CV10 locator tracking");
            trackingWorker = worker;
            worker.start();
        } catch (IOException | RuntimeException failure) {
            status = "OpenXR locator tracking failed: " + failure.getMessage();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void showNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "CV10 6DoF locator",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, Cv10KitTrackingService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("CV10 6DoF locator")
                .setContentText("OpenXR head tracking is using the external camera.")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }

    private void runTracking(UsbManager usb, UsbDevice device, boolean useHands) {
        Thread job = Thread.currentThread();
        Log.i("CV10_6DOF_PROBE", "worker enter: hands=" + useHands);
        try (Cv10KitHid hid = Cv10KitHid.open(usb, device)) {
            Log.i("CV10_6DOF_PROBE", "HID opened");
            Cv10KitCalibration.Calibration locator = Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LOCATOR);
            Log.i("CV10_6DOF_PROBE", "locator calibration=" + (locator != null));
            if (locator == null) throw new IOException("The locator did not supply SLAM calibration.");
            Cv10KitCalibration.CameraCalibration[] cameras = Cv10KitCalibration.locatorCameras(locator.data);
            Cv10KitCalibration.ImuCalibration imu = Cv10KitCalibration.locatorImu(locator.data);
            headImuCal = imu;
            // Camera0 -> locator/head body extrinsic (Tbc). The locator cameras are mounted at a
            // large angle to the locator IMU (measured ~50 deg yaw plus a pitch), so treating a
            // camera point as a head point put a controller held in front ABOVE the head.
            if (cameras.length > 0 && cameras[0].tbc != null && cameras[0].tbc.length >= 7) {
                double[] q = {cameras[0].tbc[0], cameras[0].tbc[1], cameras[0].tbc[2], cameras[0].tbc[3]};
                Cv10KitPnp.normalize(q);
                cameraToBodyQ = q;
                cameraToBodyT = new double[] {cameras[0].tbc[4], cameras[0].tbc[5], cameras[0].tbc[6]};
                bodyToHeadR = bodyToHeadFromTbc(cameras[0].tbc);
            }
            byte[] parameters = Cv10KitSlamParameters.encode(cameras, imu);
            byte[] handsParameters = null;
            // The stock HAND SDK (libVR6Dof.so) links the HiAI/NPU stack and rejects every
            // frame on Snapdragon hosts (nativeStereo -1 / state 255), so cv10.no_stock_sdk
            // skips it. The HEAD SLAM module (libarvr_slam.so) is different: its DT_NEEDED
            // list has only stock Android libraries and it has no NPU dependency at all, so
            // it is safe — and required for real head 6DoF — on the same hosts. We therefore
            // gate the two independently: cv10.head_slam (default on) controls head SLAM,
            // cv10.no_stock_sdk (default on) controls only the hand SDK. If head SLAM fails
            // to open we still run the locator-IMU 3DoF head with software hand fallbacks.
            final boolean noStockSdk = !"0".equals(System.getProperty("cv10.no_stock_sdk", "1"));
            // Hand calibration feeds two things: the stock SDK (needs all bytes, strict) and
            // the software PnP LED rig (best-effort). Reading it can take ~24 s and occasionally
            // fails on this kit; in pure-software mode a failure must not kill the worker —
            // the synthetic-grip fallback does not need calibration at all.
            if (useHands) {
                try {
                    Cv10KitCalibration.HandCalibration left = readHandCalibration(hid, Cv10KitCalibration.Component.LEFT);
                    Cv10KitCalibration.HandCalibration right = readHandCalibration(hid, Cv10KitCalibration.Component.RIGHT);
                    if (left != null && right != null) {
                        // Some CV10 kits ship with an empty (all-zero) LED-position field in
                        // their HID hand calibration. PnP cannot solve without a 3D LED rig,
                        // so substitute a nominal ring layout (matches the 16 LED count) and
                        // let the solver recover the hand pose from the observed blobs.
                        leftLedRig = ledRigUsable(left.ledPositions) ? left.ledPositions : syntheticLedRig(false);
                        rightLedRig = ledRigUsable(right.ledPositions) ? right.ledPositions : syntheticLedRig(true);
                        // Do NOT apply imuToHandle to the published orientation. That extrinsic is
                        // the IMU->LED rigid transform the PnP rig needs, not the OpenXR handle
                        // pose: the left value is a ~130 deg yaw and the right a ~180 deg X
                        // rotation, and applying them left the right controller rolled upside
                        // down (and both hands yawed ~130 deg off). Keep the orientation in the
                        // raw IMU frame; gravity fixes roll/pitch and the head-yaw alignment
                        // below fixes yaw.
                        // Keep the factory IMU->handle extrinsics available; handQuat applies
                        // them only when debug.cv10.imu_extrinsic selects a direction.
                        leftImuToHandle = quatFloats(left.imuToHandle);
                        rightImuToHandle = quatFloats(right.imuToHandle);
                        // Apply each hand's OEM IMU calibration to its Java orientation rig, so
                        // the SDK-less fallback integrates the same compensated IMU the stock
                        // libVR6Dof.so would have used.
                        leftHandImu.configureImuCalibration(left.imu, tune.imuCalibrate);
                        rightHandImu.configureImuCalibration(right.imu, tune.imuCalibrate);
                        Log.i("CV10_HAND_FRAME", String.format(java.util.Locale.ROOT,
                                "extrinsic (PnP only) L=(%.3f,%.3f,%.3f,%.3f) R=(%.3f,%.3f,%.3f,%.3f)",
                                left.imuToHandle[0], left.imuToHandle[1], left.imuToHandle[2], left.imuToHandle[3],
                                right.imuToHandle[0], right.imuToHandle[1], right.imuToHandle[2],
                                right.imuToHandle[3]));
                        Log.i("CV10_PNP", "LED rig source left=" +
                                (ledRigUsable(left.ledPositions) ? "calibration" : "SYNTHETIC") + " right=" +
                                (ledRigUsable(right.ledPositions) ? "calibration" : "SYNTHETIC"));
                        Cv10KitCalibration.CameraCalibration cam0 = cameras[0];
                        pnpIntrinsics = new Cv10KitPnp.Intrinsics(
                                cam0.intrinsics[0], cam0.intrinsics[1], cam0.intrinsics[2], cam0.intrinsics[3]);
                        pnpIntrinsics1 = cameras.length >= 2
                                ? new Cv10KitPnp.Intrinsics(cameras[1].intrinsics[0], cameras[1].intrinsics[1],
                                        cameras[1].intrinsics[2], cameras[1].intrinsics[3])
                                : pnpIntrinsics;
                        // Both cameras' Tbc (camera -> locator IMU) give the stereo baseline:
                        // camera1-in-camera0 relative pose. Only use it if the translation is a
                        // plausible baseline (a few cm); a zero/invalid Tbc disables stereo PnP.
                        if (cameras.length >= 2 && cameras[0].tbc != null && cameras[1].tbc != null) {
                            Cv10KitStereoPnp.RelativePose rel =
                                    Cv10KitStereoPnp.relativeFromTbc(cameras[0].tbc, cameras[1].tbc);
                            double baseline = Math.sqrt(rel.t[0]*rel.t[0] + rel.t[1]*rel.t[1] + rel.t[2]*rel.t[2]);
                            if (baseline > 0.005 && baseline < 0.5 && Double.isFinite(baseline)) {
                                stereoRel = rel;
                                Log.i("CV10_PNP", String.format(java.util.Locale.ROOT,
                                        "stereo baseline=%.4f m tbc0=%s tbc1=%s",
                                        baseline, java.util.Arrays.toString(cameras[0].tbc),
                                        java.util.Arrays.toString(cameras[1].tbc)));
                            } else {
                                stereoRel = null;
                                Log.w("CV10_PNP", "stereo baseline implausible (" + baseline + "), using monocular PnP");
                            }
                        }
                        Log.i("CV10_PNP", "calibration loaded: LEDs=" + left.ledPositions.length);
                        // Self-contained capture metadata: offline replay/regression tools need
                        // the intrinsics and stereo baseline that were actually in use.
                        if (pnpIntrinsics != null) {
                            Cv10KitPnp.Intrinsics k1 = pnpIntrinsics1 != null ? pnpIntrinsics1 : pnpIntrinsics;
                            Cv10KitStereoPnp.RelativePose rel = stereoRel;
                            Log.i("CV10_CALIB", String.format(java.util.Locale.ROOT,
                                    "cam0 k=[%.4f,%.4f,%.4f,%.4f]; cam1 k=[%.4f,%.4f,%.4f,%.4f]; "
                                            + "ring_radius=%.4f; tbc0=[%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f]",
                                    pnpIntrinsics.fx, pnpIntrinsics.fy, pnpIntrinsics.cx, pnpIntrinsics.cy,
                                    k1.fx, k1.fy, k1.cx, k1.cy, tune.ringRadius,
                                    cameras[0].tbc[0], cameras[0].tbc[1], cameras[0].tbc[2], cameras[0].tbc[3],
                                    cameras[0].tbc[4], cameras[0].tbc[5], cameras[0].tbc[6]));
                            if (rel != null) {
                                Log.i("CV10_CALIB", String.format(java.util.Locale.ROOT,
                                        "rel q=[%.6f,%.6f,%.6f,%.6f] t=[%.6f,%.6f,%.6f]",
                                        rel.q[0], rel.q[1], rel.q[2], rel.q[3],
                                        rel.t[0], rel.t[1], rel.t[2]));
                            }
                        }
                        {
                            double minX=1e9,maxX=-1e9,minY=1e9,maxY=-1e9,minZ=1e9,maxZ=-1e9;
                            for (double[] led : left.ledPositions) {
                                minX=Math.min(minX,led[0]); maxX=Math.max(maxX,led[0]);
                                minY=Math.min(minY,led[1]); maxY=Math.max(maxY,led[1]);
                                minZ=Math.min(minZ,led[2]); maxZ=Math.max(maxZ,led[2]);
                            }
                            Log.i("CV10_PNP", "LED rig L x=["+String.format("%.4f,%.4f",minX,maxX)+
                                    "] y=["+String.format("%.4f,%.4f",minY,maxY)+
                                    "] z=["+String.format("%.4f,%.4f",minZ,maxZ)+"]"+
                                    " L0="+String.format("%.4f,%.4f,%.4f",left.ledPositions[0][0],left.ledPositions[0][1],left.ledPositions[0][2])+
                                    " intrinsics="+String.format("%.2f,%.2f,%.2f,%.2f",cam0.intrinsics[0],cam0.intrinsics[1],cam0.intrinsics[2],cam0.intrinsics[3])+
                                    " imgW="+Cv10KitReport.CAMERA_WIDTH+" imgH="+Cv10KitReport.CAMERA_HEIGHT);
                        }
                        if (!noStockSdk) {
                            handsParameters = Cv10KitHandParameters.encode(Cv10KitHands.template(this), parameters,
                                    cameras[0], imu, left, right);
                        }
                    }
                } catch (IOException | RuntimeException failure) {
                    Log.w("CV10_PNP", "hand calibration unavailable: " + failure.getMessage());
                    if (!noStockSdk) throw failure;
                }
                // This kit does not expose HID hand calibration, but the locator camera
                // calibration is available. Without a rig/intrinsics solveSoftwarePnp() returns
                // null immediately, so optical translation is exactly zero and the controller
                // only follows the arm model. Install a synthetic LED rig + camera intrinsics.
                if (leftLedRig == null) leftLedRig = syntheticLedRig(false);
                if (rightLedRig == null) rightLedRig = syntheticLedRig(true);
                if (pnpIntrinsics == null && cameras.length > 0) {
                    Cv10KitCalibration.CameraCalibration cam0 = cameras[0];
                    pnpIntrinsics = new Cv10KitPnp.Intrinsics(
                            cam0.intrinsics[0], cam0.intrinsics[1], cam0.intrinsics[2], cam0.intrinsics[3]);
                }
                Log.i("CV10_PNP", "fallback rig installed: L=" + (leftLedRig != null) +
                        " R=" + (rightLedRig != null) + " intrinsics=" + (pnpIntrinsics != null));
            }
            Cv10KitSlam slam = null;
            String slamFailure = null;
            if (headSlamEnabled()) {
                try {
                    slam = new Cv10KitSlam(this, parameters);
                    Log.i("CV10_6DOF_PROBE", "head SLAM session created (real head 6DoF available)");
                } catch (IOException | RuntimeException failure) {
                    slamFailure = String.valueOf(failure.getMessage());
                    Log.i("CV10_6DOF_PROBE", "head SLAM unavailable, falling back to locator-IMU 3DoF head: " + slamFailure);
                    // Head SLAM is optional: the locator IMU still provides a 3DoF head and the
                    // software hand fallbacks keep both controllers live. Never kill the worker
                    // here — the old head-only throw was what froze controllers grey on hosts
                    // where the (now unnecessary) NPU path had failed.
                }
            } else {
                Log.i("CV10_6DOF_PROBE", "head SLAM disabled by cv10.head_slam=0 (3DoF IMU head)");
            }
            Cv10KitHands hands = null;
            if (useHands && !noStockSdk) {
                try {
                    hands = new Cv10KitHands(this, handsParameters);
                    handsUnavailable = false;
                } catch (IOException | RuntimeException failure) {
                    handsUnavailable = true;
                    throw failure;
                }
            }
            // Optional diagnostic blob detector. Purely best-effort: it never feeds pose, and if
            // TFLite or the model asset is missing it quietly becomes a no-op.
            try (Cv10KitSlam openSlam = slam; Cv10KitHands openHands = hands;
                 Cv10KitBlobDetector blobDetector = Cv10KitBlobDetector.create(this)) {
                status = slam == null ? "Hand tracker loaded without head SLAM. Starting camera…"
                        : hands == null ? "Starting external Y8 camera for OpenXR head tracking…"
                        : "Hand tracker loaded. Starting external Y8 camera…";
                Log.i("CV10_6DOF_PROBE", "entering track loop: slam=" + (slam != null) + " hands=" + (hands != null));
                main.post(() -> startCamera(job));
                track(hid, slam, hands, blobDetector, cameras, imu);
                usbRetryCount = 0;
            }
        } catch (InterruptedException stopped) {
            job.interrupt();
        } catch (IOException | RuntimeException failure) {
            if (!job.isInterrupted()) {
                String message = String.valueOf(failure.getMessage());
                // The glasses reset their USB link whenever the controllers are switched on/off:
                // the kernel re-enumerates the device (a new /dev/bus/usb path), the old bulk
                // endpoint stops answering and read() throws "HID input request failed". That used
                // to kill the tracking worker for the rest of the session, so the hands fell back
                // to the arm model and never recovered until the app was restarted. Retry a few
                // times against the freshly enumerated device instead.
                if (usbRetryCount < USB_RETRY_MAX && isUsbLinkFailure(message)) {
                    usbRetryCount++;
                    status = "Locator USB link dropped, reconnecting (" + usbRetryCount + "/" + USB_RETRY_MAX + ")…";
                    Log.w("CV10_6DOF_PROBE", "tracking worker USB link lost: " + message + " -> reconnect "
                            + usbRetryCount + "/" + USB_RETRY_MAX);
                    UsbDevice fresh = findLocator(usb);
                    if (fresh != null) {
                        trackingRetry = true;
                        main.postDelayed(() -> {
                            if (worker != null) return;
                            Thread again = new Thread(() -> runTracking(usb, fresh, useHands), "CV10 locator tracking");
                            trackingWorker = again;
                            worker = again;
                            again.start();
                        }, USB_RETRY_DELAY_MS);
                    }
                } else {
                    status = "OpenXR locator tracking failed: " + message;
                    Log.e("CV10_6DOF_PROBE", "tracking worker failed: " + message, failure);
                }
            }
        } finally {
            latest = null;
            clearHands();
            main.post(() -> {
                if (trackingWorker == job) {
                    trackingHands = false;
                    trackingWorker = null;
                }
                if (worker == job) {
                    worker = null;
                    closeCamera();
                    // A scheduled reconnect keeps the service (and its camera) alive; stopping it
                    // here would also cancel the pending retry on some ROMs.
                    if (trackingRetry) {
                        trackingRetry = false;
                    } else {
                        usbRetryCount = 0;
                        stopSelf();
                    }
                }
            });
        }
    }

    /** Failure text that means the USB link vanished rather than a protocol/parse error. */
    private static boolean isUsbLinkFailure(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(java.util.Locale.ROOT);
        return m.contains("hid input request failed") || m.contains("could not open the locator")
                || m.contains("could not claim") || m.contains("no hid interrupt in endpoint")
                || m.contains("device not found") || m.contains("no such device");
    }

    /** The locator after a re-enumeration: match by VID/PID, the UsbDevice instance is stale. */
    private static UsbDevice findLocator(UsbManager usb) {
        if (usb == null) return null;
        for (UsbDevice candidate : usb.getDeviceList().values()) {
            if (candidate.getVendorId() == Cv10KitReport.VENDOR_ID
                    && candidate.getProductId() == Cv10KitReport.PRODUCT_ID
                    && usb.hasPermission(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** True when a calibrated LED rig has a non-degenerate 3D extent. */
    private static boolean ledRigUsable(double[][] leds) {
        if (leds == null || leds.length < 4) return false;
        double maxR = 0;
        for (double[] led : leds) {
            maxR = Math.max(maxR, Math.hypot(Math.hypot(led[0], led[1]), led[2]));
        }
        return maxR > 0.002; // rig must span at least 2 mm
    }

    /** Nominal 16-LED hand rig used when the kit calibration LED positions are all zero. */
    // Real 16-LED faceplate geometry from the PC assistant's vrglass-handler.xml
    // (Handler-Default/Handler1 = left, Handler2 = right, Y-mirrored). This kit's HID
    // calibration returns all-zero LED positions, so these factory defaults are the
    // authoritative rig. Validated on the JVM: PnP solves to rms=0 with these values.
    private static final double[][] FACTORY_LEFT_RIG = {
        {-0.03461199999, -0.01824500039, -0.0004009999975},
        {-0.02458499931, -0.02863300033, 0.01512499992},
        {-0.02280299924, -0.03153999895, -0.0006489999942},
        {-0.01320699975, -0.03861699998, 0.007300000172},
        {0.02163100056, -0.04873700067, -0.0004689999914},
        {0.02324599959, -0.04717199877, 0.0147040002},
        {0.04557599872, -0.03809799999, -0.0001979999943},
        {0.05782699957, -0.01700400002, 0.01553000044},
        {0.05781399831, 0.017368, 0.002092000097},
        {0.05349399894, 0.02955600061, 0.01378799975},
        {0.04351000115, 0.03948900104, -0.0009319999954},
        {0.02411299944, 0.0469009988, 0.01507699955},
        {0.01345700026, 0.04914300144, 0.004269999918},
        {-0.01466600038, 0.0375970006, -5.600000077e-05},
        {-0.02023000084, 0.03164200112, 0.01525500044},
        {-0.03329300135, 0.02099700086, 0.002231999999},
    };

    /** Factory LED rig for the degenerate-calibration fallback; right hand is Y-mirrored. */
    private static double[][] syntheticLedRig(boolean right) {
        double[][] rig = new double[FACTORY_LEFT_RIG.length][];
        for (int i = 0; i < FACTORY_LEFT_RIG.length; i++) {
            double[] p = FACTORY_LEFT_RIG[i];
            rig[i] = new double[] {p[0], right ? -p[1] : p[1], p[2]};
        }
        return rig;
    }

    private static Cv10KitCalibration.HandCalibration readHandCalibration(Cv10KitHid hid,
            Cv10KitCalibration.Component side) throws IOException, InterruptedException {
        Cv10KitCalibration.Calibration data = Cv10KitCalibration.read(hid, side);
        if (data == null) throw new IOException("Calibration unavailable for the " + side.filename + " controller.");
        if (data.data.length >= 0xb0) {
            // Scan for runs of plausible LED-like doubles (|value| in 0.001..0.5 m) anywhere in
            // the calibration blob; the kit firmware may place the LED rig at a different offset.
            StringBuilder runs = new StringBuilder();
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(data.data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int runStart = -1, runLen = 0;
            for (int off = 0; off + 8 <= data.data.length; off += 8) {
                double val = bb.getDouble(off);
                boolean plausible = Double.isFinite(val) && Math.abs(val) > 0.0005 && Math.abs(val) < 0.5;
                if (plausible) { if (runStart < 0) runStart = off; runLen++; }
                else if (runStart >= 0) { if (runLen >= 6) runs.append(String.format(" [0x%x:%d]", runStart, runLen)); runStart = -1; runLen = 0; }
            }
            if (runStart >= 0 && runLen >= 6) runs.append(String.format(" [0x%x:%d]", runStart, runLen));
            StringBuilder sb = new StringBuilder();
            for (int i = 0x98; i < 0xb0; i++) sb.append(String.format("%02x", data.data[i] & 0xff));
            Log.i("CV10_CAL_RAW", side.filename + " len=" + data.data.length + " dialect=" + data.protocol() +
                    " bytes[0x98..0xaf]=" + sb.toString() + " plausibleDoubleRuns=" + runs.toString());
        }
        return Cv10KitCalibration.hand(data.data);
    }

    private void track(Cv10KitHid hid, Cv10KitSlam slam, Cv10KitHands hands,
            Cv10KitBlobDetector blobDetector,
            Cv10KitCalibration.CameraCalibration[] cameras,
            Cv10KitCalibration.ImuCalibration imu) throws IOException {
        long lastHidArrival = System.nanoTime(), lastStereoArrival = lastHidArrival;
        long lastImu = 0, lastStereo = 0, offset = 0, lastPoseTime = 0;
        long handFrameTime = 0;
        // AI blob detection now feeds PnP hand tracking (no longer diagnostic-only).
        // The 160x120 TFLite model is cheap enough to run every camera frame (~15fps),
        // which is required for smooth controller motion; the old 1-in-30 throttle
        // updated the pose only every ~2 seconds.
        long blobSampleCountdown = 0;
        long lastBlobLogNs = 0;
        byte[] poseBuffer = new byte[Cv10KitReport.HeadPose.BYTES];
        ByteBuffer handOutput = hands == null ? null
                : ByteBuffer.allocate(2 * Cv10KitReport.HAND_POSE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        // A missing/blocked UVC camera must NOT kill the worker: the locator HID IMU still
        // gives a live 3DoF head orientation and the per-hand IMU gives live controller
        // orientations (HAND_IMU fallback). Only optical translation (SLAM/PnP) is lost.
        // Killing the worker here used to clear trackingHands and grey out both controllers.
        boolean cameraOk = true;
        long lastCameraRestartNs = 0;
        // Keep the locator's own orientation whenever hands are requested: a SLAM session can
        // open successfully and still never return a valid pose, in which case the hand SDK must
        // be fed with the synthesized pose instead of waiting on SLAM forever.
        RigOrientation rig = hands != null ? new RigOrientation() : null;
        if (rig != null) rig.configureImuCalibration(headImuCal, tune.imuCalibrate);
        // Parallax odometry fallback for the head pose (used by readPose when
        // the SLAM module yields nothing on this device).
        StereoOdometry odometry = null;
        GyroTrace gyroTrace = null;
        ParallaxRuntimePose parallaxPose = null;
        try {
            boolean opencvOk = org.opencv.android.OpenCVLoader.initLocal();
            Log.i("Cv10KitTracking", "parallax odometry init opencv=" + opencvOk);
            if (opencvOk) {
                byte[] odomParameters = Cv10KitSlamParameters.encode(cameras, imu);
                parallaxPose = new ParallaxRuntimePose(ParallaxRuntimePose.DEFAULT_EYE_HEIGHT_M, true);
                gyroTrace = new GyroTrace(odomParameters, parallaxPose::publish);
                odometry = new StereoOdometry(odomParameters);
                parallaxPoseShared = parallaxPose;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            Log.w("Cv10KitTracking", "parallax odometry unavailable", failure);
            odometry = null;
            gyroTrace = null;
            parallaxPose = null;
        }
        final AtomicReference<Cv10KitReport.StereoFrame> pendingLong = new AtomicReference<>();
        final StereoOdometry odometryFinal = odometry;
        final GyroTrace gyroFinal = gyroTrace;
        if (odometryFinal != null && gyroFinal != null) {
            Thread odomThread = new Thread(() -> {
                boolean tracking = false;
                int index = 0;
                int failStreak = 0;
                int solvedCount = 0;
                long lastOdomLogNs = 0;
                while (!Thread.currentThread().isInterrupted()) {
                    Cv10KitReport.StereoFrame f = pendingLong.getAndSet(null);
                    if (f == null) {
                        try {
                            Thread.sleep(2);
                        } catch (InterruptedException e) {
                            return;
                        }
                        continue;
                    }
                    try {
                        if (!tracking) {
                            if (index % 5 == 3) {
                                odometryFinal.considerKeyframe(index, f.camera0, f.camera1);
                            }
                            if (index + 1 >= 15 && odometryFinal.landmarkCount() >= 24) {
                                tracking = true;
                            }
                        } else if ((index & 1) == 0) {
                            StereoOdometry.Pose visualPose = odometryFinal.pose(f.camera0);
                            if (visualPose != null) {
                                failStreak = 0;
                                solvedCount++;
                                gyroFinal.visual(f.frame.deviceNs, visualPose);
                            } else if (++failStreak > 60) {
                                odometryFinal.resetMap();
                                tracking = false;
                                index = 0;
                                failStreak = 0;
                            }
                        }
                    } catch (RuntimeException failure) {
                        return;
                    }
                    if (System.nanoTime() - lastOdomLogNs > 2_000_000_000L) {
                        lastOdomLogNs = System.nanoTime();
                        Log.i("CV10_ODOM", "tracking=" + tracking
                                + " landmarks=" + odometryFinal.landmarkCount()
                                + " solved=" + solvedCount + " failStreak=" + failStreak);
                    }
                    index++;
                }
            }, "CV10 odometry");
            odomThread.setDaemon(true);
            odomThread.start();
        }
        Cv10KitReport.StereoFrame frame = null;
        Cv10KitReport.StereoFrame handPending = null;
        byte[] handPendingHead = null;
        while (!Thread.currentThread().isInterrupted()) {
            // Reload debug.cv10.* here, not only inside the optical path: with absolute=0 that
            // path never runs, so a later setprop could never switch the controllers back to
            // optical translation.
            maybeReloadTunables(System.nanoTime());
            if (cameraFailure != null && cameraOk) {
                // Degrade to HID-only: keep the worker alive so the controllers stay tracked.
                Log.w("CV10_6DOF_PROBE", "camera unavailable, degrading to HID-IMU 3DoF head + "
                        + "per-hand IMU controllers: " + cameraFailure);
                cameraOk = false;
                status = "Camera unavailable — HID-IMU tracking (no optical 6DoF).";
            }
            byte[] report = hid.read(50);
            // A USB request can complete with zero bytes (ZLP or a device reset mid-transfer).
            // Treat anything shorter than a report header as "no report" instead of feeding it
            // to the parsers/diagnostics.
            if (report != null && report.length < 34) report = null;
            long arrival = System.nanoTime();
            if (arrival - lastHidDumpCheckNs > 1_000_000_000L) {
                lastHidDumpCheckNs = arrival;
                boolean on = "1".equals(systemProperty("debug.cv10.dump_hid").trim());
                if (on != hidDumpOn) {
                    hidDumpOn = on;
                    closeHidDump();
                }
            }
            if (report != null && hidDumpOn) dumpHid(report, arrival);
            if (report != null) {
                // HID input must be parsed even when the stock SDK is skipped: readHand()'s
                // synthetic-grip fallback depends on a fresh HandInput to feed the controllers.
                leftInput = updateHand(hands, report, false, arrival, leftInput);
                rightInput = updateHand(hands, report, true, arrival, rightInput);
            }
            Cv10KitReport.Head head = report == null ? null : Cv10KitReport.head(report);
            if (head != null && head.deviceNs > lastImu) {
                long observed = arrival - head.deviceNs;
                offset = lastImu == 0 ? observed : Math.min(observed, offset + (head.deviceNs - lastImu) / 1000);
                if (slam != null) slam.push(head);
                if (rig != null) rig.integrate(head);
                if (parallaxPose != null) parallaxPose.observe(head.deviceNs, arrival);
                if (gyroFinal != null) gyroFinal.imu(head.deviceNs, head.gx, head.gy, head.gz);
                lastImu = head.deviceNs;
                lastHidArrival = arrival;
            } else if (head != null && lastImu - head.deviceNs > STALE_NS) {
                throw new IOException("Locator IMU clock restarted. Start locator tracking again.");
            }
            if (!cameraOk) {
                // The raw UVC stream wedges after ~30 s on this device; retry
                // opening it (throttled) instead of degrading forever.
                if (arrival - lastCameraRestartNs > 5_000_000_000L) {
                    lastCameraRestartNs = arrival;
                    closeCamera();
                    cameraFailure = null;
                    startCamera(Thread.currentThread());
                    if (cameraFailure == null) {
                        cameraOk = true;
                        lastStereoArrival = arrival;
                        Log.i("CV10_6DOF_PROBE", "camera restarted");
                    }
                }
                // HID-only fallback: publish a live 3DoF head from the locator IMU so the
                // head-linked synthetic grips and HAND_IMU controllers keep moving. No absolute
                // translation is available without the camera, so keep the nominal eye height.
                if (rig != null && rig.initialized()) {
                    float defaultEyeHeight = 1.5f;
                    Cv10KitReport.HmdPose fallback = Cv10KitReport.HmdPose.synthetic(
                            0f, defaultEyeHeight, 0f,
                            new float[] {rig.qx(), rig.qy(), rig.qz(), rig.qw()});
                    latest = new TimedPose(arrival, fallback);
                }
                continue;
            }
            if (arrival - lastHidArrival > INPUT_TIMEOUT_NS || arrival - lastStereoArrival > INPUT_TIMEOUT_NS) {
                // The UVC stream can stall after a USB re-enumeration while the locator HID and
                // the hand IMUs keep reporting. Killing the worker here made both controllers
                // disappear until the kit was physically re-plugged; fall back to HID-IMU
                // tracking instead so orientation, buttons and the arm model stay usable.
                cameraFailure = "External Y8 frames stopped.";
            }
            if (frame == null) frame = stereo.getAndSet(null);
            if (frame == null || frame.frame.deviceNs > lastImu) continue;
            if (frame.frame.deviceNs > lastStereo) {
                if (slam != null) slam.push(frame);
                if (frame.frame.frameMarker == 0) pendingLong.set(frame);
                lastStereo = frame.frame.deviceNs;
                lastStereoArrival = arrival;
                lastCameraFrameNs = arrival;
                // AI blob detection feeds software-PnP hand pose: run on every camera frame
                // so the controllers track smoothly instead of jumping every ~2 seconds.
                if (--blobSampleCountdown <= 0
                        && (tune.absolute || (blobDetector != null && blobDetector.isAvailable()))) {
                    blobSampleCountdown = 1; // next frame
                    // Diagnostics: dump the raw camera plane on demand (debug.cv10.dump_frames=N,
                    // N>0 = dump every Nth detected frame) so we can see whether the hand LEDs
                    // are actually in view or the detector only sees fixed room reflections.
                    int dumpEvery = (int) property("debug.cv10.dump_frames", 0f);
                    // The locator alternates short (LED) and long (room) exposures. Only the
                    // short-exposure frame is useful for hand LEDs: the room is black and every
                    // LED is a compact saturated spot. On bright frames the LED heatmap model
                    // finds room reflections instead, which is what used to fit "rings" onto
                    // paper/lamps and teleport the controllers.
                    int mean = frameMean(frame.camera0);
                    boolean ledFrame = mean <= 15;
                    java.util.List<Cv10KitBlobDetector.Blob> blobs = null;
                    String blobSource = "spot";
                    if (ledFrame) {
                        // Raw-pixel spots: the 16 px heatmap merges 4-6 neighbouring LEDs into
                        // one cell, leaving too few points to fit the ring radius reliably.
                        // 50 (was 60): the right controller's ring is dimmer and often only a
                        // few grey levels above the old floor at arm's length.
                        blobs = Cv10KitBlobDetector.detectSpots(frame.camera0, 50);
                        blobs = removeDenseLines(blobs);
                        // A real LED frame has ~14-32 controller dots. A room light strip or a
                        // screen reflection can put 100-180 spots on one "dark" frame, and the
                        // exhaustive circle RANSAC is O(n^3): it blocked the tracking worker for
                        // >5 s and then tripped the HID/frame sync timeout. Treat that frame as
                        // unusable instead of hanging.
                        if (blobs != null && blobs.size() > MAX_SPOT_BLOBS) {
                            long skipNs = System.nanoTime();
                            if (skipNs - lastBlobCapDiagNs > 2_000_000_000L) {
                                lastBlobCapDiagNs = skipNs;
                                Log.w("CV10_OPTICAL", "skip cluttered spot frame: spots="
                                        + blobs.size() + " (limit " + MAX_SPOT_BLOBS + ")");
                            }
                            blobs = null;
                        }
                    } else if (!tune.absolute && blobDetector != null && blobDetector.isAvailable()) {
                        blobSource = "heatmap";
                        blobs = blobDetector.detect(frame.camera0, 0.6f);
                        Cv10KitBlobDetector.refine(frame.camera0, blobs);
                    }
                    // Dump only frames where the detector saw blobs, so we inspect the exact
                    // image that produced them (the next raw frame may be a dark/exposure gap).
                    if (dumpEvery > 0 && blobs != null && !blobs.isEmpty()
                            && frame.frame.frameNumber % dumpEvery == 0) {
                        try {
                            java.io.File out = new java.io.File(getFilesDir(),
                                    "cam_" + frame.frame.frameNumber + ".y8");
                            try (java.io.FileOutputStream os = new java.io.FileOutputStream(out)) {
                                os.write(frame.camera0, 0, Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT);
                            }
                            java.io.File out1 = new java.io.File(getFilesDir(),
                                    "cam1_" + frame.frame.frameNumber + ".y8");
                            try (java.io.FileOutputStream os = new java.io.FileOutputStream(out1)) {
                                os.write(frame.camera1, 0, Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT);
                            }
                            Log.i("CV10_DUMP", "saved " + out.getName() + " blobs=" + blobs.size());
                        } catch (Throwable ignored) { }
                    }
                    // Correlate detector output with the actual image brightness: a detector
                    // emitting high-confidence blobs on an all-black frame is hallucinating
                    // (model/input-preprocess bug), not seeing real LEDs or room reflections.
                    if (blobs != null && !blobs.isEmpty() && (System.nanoTime() - lastBlobLogNs > 2_000_000_000L)) {
                        Log.i("CV10_BLOB_INPUT", "frame=" + frame.frame.frameNumber
                                + " imgMean=" + mean
                                + " blobs=" + blobs.size());
                    }
                    if (blobs != null && (System.nanoTime() - lastBlobLogNs > 2_000_000_000L)) {
                        lastBlobLogNs = System.nanoTime();
                        StringBuilder where = new StringBuilder();
                        for (int i = 0; i < blobs.size() && i < 16; i++) {
                            Cv10KitBlobDetector.Blob b = blobs.get(i);
                            where.append('(').append(b.pixelX()).append(',').append(b.pixelY())
                                    .append(":").append(String.format("%.2f", b.confidence)).append(')');
                        }
                        Log.i("CV10_BLOB_DETECT", "frame=" + frame.frame.frameNumber
                                + " src=" + blobSource + " blobs=" + blobs.size()
                                + (blobs.isEmpty() ? " [NO LED IN VIEW]" : " " + where));
                    }
                    // Software PnP: turn the detected blobs into a real hand translation. This is
                    // the pure-software replacement for the NPU-only hand SDK and does NOT need
                    // `hands` (libVR6Dof.so) at all — it only uses the detected blobs, the per-hand
                    // LED rig and the camera intrinsics, all loaded from HID calibration above.
                    // The old `hands != null` guard made this branch dead whenever no_stock_sdk=1
                    // (the default), silently discarding real optical translation. solveSoftwarePnp
                    // self-checks ledRig/intrinsics/blob count, so guard here on blobs only.
                    // Absolute ring-geometry tracking places each controller where its LED ring
                    // actually is. It needs a single blob (to keep the static mask current), so
                    // it replaces the relative PnP/VIO path, which only runs when disabled.
                    if (blobs != null && tune.absolute) {
                        // Detect the same frame in camera1 so each ring's depth can come from
                        // disparity triangulation instead of its apparent (foreshortened) size.
                        // Only the LED frames are meaningful for this (same raw-spot detector).
                        java.util.List<Cv10KitBlobDetector.Blob> blobs1 = null;
                        if (stereoPnpEnabled() && stereoRel != null) {
                            blobs1 = Cv10KitBlobDetector.detectSpots(frame.camera1, 50);
                            if (blobs1.size() < 4) blobs1 = null;
                            long cam1DiagNs = System.nanoTime();
                            if (cam1DiagNs - lastCam1DiagNs > 2_000_000_000L) {
                                lastCam1DiagNs = cam1DiagNs;
                                Log.i("CV10_CAM1_DIAG", "cam0=" + blobs.size()
                                        + " cam1=" + (blobs1 == null ? -1 : blobs1.size()));
                            }
                        }
                        measureOpticalHands(blobs, blobs1, frame.frame.deviceNs + offset, ledFrame);
                    } else if (softwarePnpEnabled() && blobs != null && blobs.size() >= 5) {
                        // Timestamp the optical fix at the CAMERA frame time, not at the end of
                        // blob detection + PnP. Huawei's ImuPreProc::CompensateImu does the same:
                        // the image was exposed ~tens of ms before solve() returns, and pretending
                        // it is "now" bakes that lag into every controller pose.
                        long solvedNs = frame.frame.deviceNs + offset;
                        long solveWallNs = System.nanoTime();
                        if (solveWallNs - lastTimeDiagNs > 1_000_000_000L) {
                            lastTimeDiagNs = solveWallNs;
                            Log.i("CV10_TIME_DIAG", String.format(java.util.Locale.ROOT,
                                    "captureToSolveMs=%.1f frame=%d",
                                    (solveWallNs - solvedNs) / 1e6, frame.frame.frameNumber));
                        }
                        // Stereo path: detect LEDs in camera1 too and triangulate for real depth.
                        // Falls back to monocular per hand when stereo fails (one view empty,
                        // implausible depth, or too few matched pairs).
                        java.util.List<Cv10KitBlobDetector.Blob> blobs1 = null;
                        boolean tryStereo = stereoPnpEnabled() && stereoRel != null;
                        if (tryStereo) {
                            blobs1 = blobDetector.detect(frame.camera1, 0.6f);
                            Cv10KitBlobDetector.refine(frame.camera1, blobs1);
                            tryStereo = blobs1 != null && blobs1.size() >= 5;
                            long cam1DiagNs = System.nanoTime();
                            if (cam1DiagNs - lastCam1DiagNs > 2_000_000_000L) {
                                lastCam1DiagNs = cam1DiagNs;
                                Log.i("CV10_CAM1_DIAG", "cam0=" + blobs.size() +
                                        " cam1=" + (blobs1 == null ? -1 : blobs1.size()) +
                                        " stereo=" + tryStereo);
                            }
                        }
                        Cv10KitPnp.Pose rightPnp = tryStereo ? solveStereoHand(blobs, blobs1, true) : null;
                        Cv10KitPnp.Pose leftPnp = tryStereo ? solveStereoHand(blobs, blobs1, false) : null;
                        if (rightPnp == null) rightPnp = solveSoftwarePnp(blobs, true);
                        if (leftPnp == null) leftPnp = solveSoftwarePnp(blobs, false);

                        // Vision-based left/right classification: an INDEPENDENT visual opinion
                        // on which hand the LED cluster belongs to, cross-checked against the
                        // authoritative HID partition (never a BLE fallback). It feeds a
                        // quality signal and a wiring/mirror-fault warning to the log.
                        classifyHandsVisual(blobs, solvedNs);

                        if (vioFusionEnabled()) {
                            // Low-rate optical correction: feed each hand's fused position into
                            // its VIO filter, then publish the smoothed pose for readHand().
                            fuseHandOptical(rightPnp, true, solvedNs);
                            fuseHandOptical(leftPnp, false, solvedNs);
                        } else {
                            if (rightPnp != null) pnpRightPose = new TimedPose(solvedNs, pnpToHmd(rightPnp));
                            if (leftPnp != null) pnpLeftPose = new TimedPose(solvedNs, pnpToHmd(leftPnp));
                        }
                    }
                }
                if (hands != null) {
                    if (handFrameTime != 0 && readHandFrame(hands, handOutput, handFrameTime, offset)) {
                        handFrameTime = 0;
                    }
                    // Hand SDK needs a head pose with every frame. Prefer the SLAM pose, but
                    // fall back to the locator IMU orientation as soon as SLAM has no valid
                    // pose; otherwise nativeStereo() rejects the frame and no hands are tracked.
                    byte[] headPose = null;
                    Cv10KitReport.HeadPose slamPose = slam == null ? null : slam.readPose(poseBuffer);
                    if (slamPose == null || !nonZeroPosition(poseBuffer)) {
                        headPose = Cv10KitHands.headPose(frame.frame.deviceNs, rig.x, rig.y, rig.z, rig.w);
                    }
                    if (handPending != null && hands.push(handPending, handPendingHead)) handFrameTime = handPending.frame.deviceNs;
                    handPending = frame;
                    handPendingHead = headPose;
                }
                if (slam != null) {
                    Cv10KitReport.HeadPose headPose = slam.readPose(poseBuffer);
                    if (headPose != null) {
                        long mapped = (long) (headPose.deviceSeconds * 1e9) + offset;
                        if (System.nanoTime() - lastHeadDiagNs > 2_000_000_000L) {
                            lastHeadDiagNs = System.nanoTime();
                            Log.i("CV10_HEAD_DIAG", "mapped=" + mapped + " arrival=" + arrival +
                                    " delta=" + (arrival - mapped) + " lastPoseTime=" + lastPoseTime +
                                    " pos=(" + String.format("%.3f,%.3f,%.3f", headPose.x, headPose.y, headPose.z) +
                                    ") accept=" + (mapped > lastPoseTime && mapped <= arrival && arrival - mapped <= STALE_NS));
                        }
                        if (mapped > lastPoseTime && mapped <= arrival && arrival - mapped <= STALE_NS) {
                            Cv10KitReport.HmdPose headHmd = headPose.toHmd();
                            latest = new TimedPose(mapped, headHmd);
                            lastPoseTime = mapped;
                            // Track the helmet yaw delta (Huawei mDletaHelmetYaw) and feed it to
                            // both kit hands so a world re-centre does not leave them behind.
                            float headYaw = yawOf(new float[] {
                                    headHmd.qx, headHmd.qy, headHmd.qz, headHmd.qw});
                            if (!Float.isNaN(lastHeadYaw)) {
                                float delta = (float) Math.IEEEremainder(headYaw - lastHeadYaw, 2 * Math.PI);
                                if (Float.isFinite(delta) && Math.abs(delta) < 0.5f) {
                                    kitYawOffsetLeft += delta;
                                    kitYawOffsetRight += delta;
                                }
                            }
                            lastHeadYaw = headYaw;
                        }
                    } else if (System.nanoTime() - lastHeadDiagNs > 2_000_000_000L) {
                        lastHeadDiagNs = System.nanoTime();
                        Log.i("CV10_HEAD_DIAG", "slam.readPose=NULL");
                    }
                }
                status = fresh(latest, arrival)
                        ? "OpenXR locator tracking has a head pose." : "Receiving HID and Y8 · waiting for a head pose.";
                if (hands != null) status += "\nOptical hands · left " + (fresh(leftPose, arrival) ? "tracked" : "waiting")
                        + " · right " + (fresh(rightPose, arrival) ? "tracked" : "waiting");
            }
            frame = null;
        }
    }

    /** The hand SDK rejects an all-zero head position; see Cv10KitHands.headPose(). */
    private static boolean nonZeroPosition(byte[] pose) {
        ByteBuffer data = ByteBuffer.wrap(pose).order(ByteOrder.LITTLE_ENDIAN);
        return data.getFloat(0x10) != 0 && data.getFloat(0x14) != 0 && data.getFloat(0x18) != 0;
    }

    private static HandInput updateHand(Cv10KitHands hands, byte[] report, boolean right, long arrival,
            HandInput previous) throws IOException {
        long entryDiagNs = System.nanoTime();
        if (entryDiagNs - (right ? lastUpdateHandDiagR : lastUpdateHandDiagL) > 1_000_000_000L) {
            if (right) lastUpdateHandDiagR = entryDiagNs; else lastUpdateHandDiagL = entryDiagNs;
            Log.i("CV10_UPDATE_HAND", (right ? "R" : "L") + " called hands=" + (hands != null) +
                    " imuOn=" + handImuOrientationEnabled() + " reportLen=" + report.length);
        }
        Cv10KitReport.Hand current = Cv10KitReport.hand(report, right, arrival);
        if (current == null) {
            long nullDiagNs = System.nanoTime();
            if (nullDiagNs - lastHandNullDiagNs > 2_000_000_000L) {
                lastHandNullDiagNs = nullDiagNs;
                Log.i("CV10_HAND_IMU", (right ? "R" : "L") + " hand()=NULL reportLen=" + report.length +
                        " hdr=" + (report.length > 0x30
                                ? String.format("%02x", report[0x30] & 0xff) : "short"));
            }
            return previous;
        }
        {
            long updDiagNs = System.nanoTime();
            if (updDiagNs - lastHandUpdDiagNs > 2_000_000_000L) {
                lastHandUpdDiagNs = updDiagNs;
                long dNs = previous == null ? -1 : current.deviceNs - previous.data.deviceNs;
                Log.i("CV10_HAND_IMU", (right ? "R" : "L") + " hand()=OK clock=" + current.deviceNs +
                        " dNs=" + dNs + " prevArrivalAgeMs=" + (previous == null ? -1 :
                        (System.nanoTime() - previous.arrivalNs) / 1_000_000));
            }
        }
        // Some kit firmware freezes the controller IMU clock at a non-zero value while the
        // low-power magnetometer/stick keep streaming. In that case deviceNs never advances,
        // and the old de-dup made the hand look stale forever (readHand rejected it, so even
        // the synthetic-grip fallback was skipped and SteamVR drew that controller grey).
        // A freshly arrived HID report is live input regardless of the device timestamp: keep
        // the payload but refresh its arrival time so freshness checks and the fallback work.
        // A controller clock may FREEZE (==) or JUMP BACKWARDS (<) — e.g. on reconnect, or
        // when the firmware reports a 1.34e12 ns stamp and then resets to 5.5e11 ns. The old
        // `==` check only handled freezes; on a backward jump the de-dup condition below was
        // never true again (current < previous) while arrival stayed fresh, so integrate()
        // never ran, per-hand IMU went stale, and readHand fell back to a fixed SYNTHETIC
        // grip — the controller appeared frozen even though HID reports kept arriving.
        // Treat any non-advancing clock as a new epoch: keep the payload, refresh its arrival
        // time, and reset the gyro integrator so the next dt is not computed across the jump.
        boolean forceIntegrate = false;
        // This kit's controller firmware clock is broken: it FREEZES and periodically JUMPS
        // BACKWARDS by ~1650 s on EVERY frame. Comparing raw deviceNs frame-to-frame then always
        // looked like a backward jump, so reset() ran every frame, RigOrientation.lastNs was
        // permanently 0, integrate() returned at its lastNs==0 guard, and world accel stayed 0
        // forever — no IMU translation at all. Once we detect a broken clock, switch this hand
        // permanently to the monotonic HID arrival time for both de-dup and integration dt.
        boolean clockBroken = right ? rightHandClockBroken : leftHandClockBroken;
        if (!clockBroken && previous != null && current.deviceNs <= previous.data.deviceNs) {
            clockBroken = true;
            if (right) rightHandClockBroken = true; else leftHandClockBroken = true;
            (right ? rightHandImu : leftHandImu).reset();
        }
        if (clockBroken) {
            // Always use the monotonic arrival clock; accept every fresh report.
            current = current.withArrivalTime(arrival);
            forceIntegrate = true;
        } else if (previous != null && current.deviceNs == previous.data.deviceNs) {
            // Clock frozen but not yet classified broken: re-stamp and integrate.
            forceIntegrate = true;
            current = current.withArrivalTime(arrival);
        }
        // The u32 clock can roll over or reset if a controller reconnects. When the firmware
        // leaves clockTicks stopped, hand() substituted the HID arrival time so the tracker
        // still receives timestamped samples (its visual PnP does not need device IMU time).
        if (forceIntegrate || previous == null || current.deviceNs > previous.data.deviceNs || arrival - previous.arrivalNs > STALE_NS) {
            if (hands != null) hands.push(current, right);
            // Integrate each hand's own IMU into an independent orientation. This runs even
            // when the stock SDK is skipped, so readHand() has a live, per-hand rotation source.
            if (handImuOrientationEnabled()) {
                if (right) {
                    rightHandImu.side = "R ";
                    rightHandImu.integrate(current);
                    rightImuNs = arrival;
                } else {
                    leftHandImu.side = "L ";
                    leftHandImu.integrate(current);
                    leftImuNs = arrival;
                }
            }
            // VIO high-rate prediction: propagate this hand's fused position with its own
            // gravity-compensated IMU acceleration between the low-rate optical corrections.
            if (vioFusionEnabled()) {
                RigOrientation imu = right ? rightHandImu : leftHandImu;
                Cv10KitVioFusion vio = right ? rightVio : leftVio;
                if (!vio.isInitialized()) {
                    // Seed from the LATCHED world anchor (same one fuseHandOptical uses), not a
                    // per-frame head-anchored grip — otherwise the base would track head yaw.
                    float[] anchor = right ? gripAnchorRight : gripAnchorLeft;
                    if (anchor == null) {
                        Cv10KitReport.HmdPose g = syntheticGripPose(right);
                        anchor = new float[] {g.x, g.y, g.z};
                        if (right) gripAnchorRight = anchor; else gripAnchorLeft = anchor;
                    }
                    vio.initialize(anchor[0], anchor[1], anchor[2]);
                }
                {
                    long imuDiagNs = System.nanoTime();
                    long last = right ? lastImuAccelDiagNsR : lastImuAccelDiagNsL;
                    if (imuDiagNs - last > 1_000_000_000L) {
                        if (right) lastImuAccelDiagNsR = imuDiagNs;
                        else lastImuAccelDiagNsL = imuDiagNs;
                        Log.i("CV10_IMU_ACCEL", (right ? "R" : "L") +
                                String.format(java.util.Locale.ROOT,
                                " world=(%.3f,%.3f,%.3f) mag=%.3f",
                                imu.axWorld(), imu.ayWorld(), imu.azWorld(),
                                Math.sqrt(imu.axWorld()*imu.axWorld() + imu.ayWorld()*imu.ayWorld() + imu.azWorld()*imu.azWorld())));
                    }
                }
                vio.predict(arrival, imu.axWorld(), imu.ayWorld(), imu.azWorld());
                // Runaway guard on the IMU-only path too: an early bad dt/accel can slam the
                // filter into its +/-30 m clamp even before any optical fix arrives. Without
                // this guard the controller stays pinned at the clamp forever when PnP never
                // solves for that hand. Reset onto the world anchor when physically impossible.
                if (vio.isInitialized()) {
                    double[] fusedCheck = vio.position();
                    float[] anchor = right ? gripAnchorRight : gripAnchorLeft;
                    if (anchor != null) {
                        double ad = Math.sqrt((fusedCheck[0]-anchor[0])*(fusedCheck[0]-anchor[0]) +
                                (fusedCheck[1]-anchor[1])*(fusedCheck[1]-anchor[1]) +
                                (fusedCheck[2]-anchor[2])*(fusedCheck[2]-anchor[2]));
                        if (ad > 0.6) {
                            vio.reset();
                            vio.initialize(anchor[0], anchor[1], anchor[2]);
                            Log.w("CV10_POS_DIAG", (right ? "R" : "L") +
                                    String.format(java.util.Locale.ROOT, "imu runaway reset dist=%.2f", ad));
                        }
                    }
                }
                // Publish the predicted position. Without this, the filter integrates IMU
                // internally but readHand() never sees it — with no optical fix the hand
                // stays at the last PnP value (or SYNTHETIC), i.e. translation appears frozen
                // even though dead-reckoning has a live trajectory. Rotation comes from this
                // hand's IMU, so this is a genuine IMU-driven 6DoF pose between optical fixes.
                if (vio.isInitialized()) {
                    double[] fused = vio.position();
                    Cv10KitReport.HmdPose pose = Cv10KitReport.HmdPose.synthetic(
                            (float) fused[0], (float) fused[1], (float) fused[2],
                            handQuat(imu, right));
                    TimedPose sample = new TimedPose(arrival, pose);
                    if (right) vioRightPose = sample;
                    else vioLeftPose = sample;
                }
            }
            return new HandInput(arrival, current);
        }
        return new HandInput(arrival, previous.data);
    }

    private static long lastHandQueryLogNs;
    private static boolean readHandFrame(Cv10KitHands hands, ByteBuffer output, long deviceNs, long offset) {
        int query = hands.poses(deviceNs, output.array());
        long now = System.nanoTime();
        if (now - lastHandQueryLogNs > 2_000_000_000L) {
            lastHandQueryLogNs = now;
            Log.i("CV10_HAND_POSE", "query=" + query + " L state=" + output.getInt(4) + " R state="
                    + output.getInt(Cv10KitReport.HAND_POSE_BYTES + 4));
        }
        if (query != 0) return false;
        for (int entry = 0; entry < 2; entry++) {
            int at = entry * Cv10KitReport.HAND_POSE_BYTES;
            boolean right = output.get(at) == '1';
            if (!right && output.get(at) != '0') continue;
            Cv10KitReport.HmdPose pose = Cv10KitReport.handPose(output, at, right);
            TimedPose sample = pose == null ? null : new TimedPose(deviceNs + offset, pose);
            if (right) rightPose = sample;
            else leftPose = sample;
        }
        return true;
    }

    private static void clearHands() {
        leftInput = null;
        rightInput = null;
        leftPose = null;
        rightPose = null;
        pnpLeftPose = null;
        pnpRightPose = null;
        vioLeftPose = null;
        vioRightPose = null;
        vioMoveRefLeft = vioMoveRefRight = null;
        vioMoveAtNsLeft = vioMoveAtNsRight = 0L;
        vioFixSnapLeft = vioFixSnapRight = null;
        leftVio.reset();
        rightVio.reset();
        leftArm.reset();
        rightArm.reset();
        leftOptical.reset();
        rightOptical.reset();
        leftOptical.resetDepth();
        rightOptical.resetDepth();
        staticMask.reset();
        leftImuNs = rightImuNs = 0L;
        leftHandClockBroken = rightHandClockBroken = false;
        leftHandImu.reset();
        rightHandImu.reset();
        leftLedRig = null;
        rightLedRig = null;
        leftImuToHandle = rightImuToHandle = null;
        pnpIntrinsics = null;
        armWristZeroLeft = armWristZeroRight = null;
        armWristZeroAtNsLeft = armWristZeroAtNsRight = 0L;
        armZeroResetPendingLeft = armZeroResetPendingRight = false;
        smoothedDeltaLeft = smoothedDeltaRight = null;
        smoothedDeltaAtNsLeft = smoothedDeltaAtNsRight = 0L;
        opticalBaseLeft = opticalBaseRight = null;
        opticalBaseAtNsLeft = opticalBaseAtNsRight = 0L;
        publishedPosLeft = publishedPosRight = null;
        publishedPosAtNsLeft = publishedPosAtNsRight = 0L;
        trackOffLeft = trackOffRight = null;
        trackLastLeft = trackLastRight = null;
        trackLastNsLeft = trackLastNsRight = 0L;
        lastRawOpticalLeft = lastRawOpticalRight = null;
        headRefSet = false;
        lastOpticalQualityLeft = lastOpticalQualityRight = 0f;
        lastOpticalTargetLeft = lastOpticalTargetRight = null;
        lastOpticalTargetNsLeft = lastOpticalTargetNsRight = 0L;
        lastHandSeenNsLeft = lastHandSeenNsRight = 0L;
        lastHeadYaw = Float.NaN;
        kitYawOffsetLeft = kitYawOffsetRight = 0f;
        leftHandYawAlign = rightHandYawAlign = 0f;
        leftHandYawAligned = rightHandYawAligned = false;
        leftHandZeroInv = rightHandZeroInv = null;
                leftHandRestCal = rightHandRestCal = null;
        leftHandZeroed = rightHandZeroed = false;
    }

    private void startCamera(Thread job) {
        if (worker != job || job.isInterrupted()) return;
        boolean camera2 = false;
        try {
            camera2 = Cv10KitCamera.find(this) != null;
        } catch (CameraAccessException | RuntimeException ignored) {
            // Fall through to the direct V4L2 reader.
        }
        if (camera2) {
            camera = new Cv10KitCamera(main, this);
            try {
                camera.open(this);
            } catch (CameraAccessException | RuntimeException failure) {
                onFailure(failure.getMessage());
            }
            return;
        }
        // Some Camera HALs never list the kit's UVC interface although the kernel binds
        // uvcvideo to it. Read the capture node directly in that case; where the
        // node is not app-openable (stock SELinux), fall back to raw UVC over the
        // app-owned USB connection (Cv10KitCamera's no-Camera2 path). Once V4L2
        // has failed on this device, don't re-probe it on every restart: the
        // node scan itself disturbs the USB device and shortens raw sessions.
        if (!v4l2Failed) {
            try {
                v4l2 = Cv10KitV4l2.open(kit, this);
                return;
            } catch (IOException | RuntimeException failure) {
                v4l2Failed = true;
                android.util.Log.w("Cv10KitTracking", "V4L2 unavailable, raw UVC fallback: " + failure.getMessage());
            }
        }
        {
            camera = new Cv10KitCamera(main, this);
            try {
                camera.open(this);
            } catch (CameraAccessException | RuntimeException rawFailure) {
                onFailure("Locator cameras: " + rawFailure.getMessage());
            }
        }
    }

    /** V4L2 frames arrive on the reader thread; the buffer is reused right after we return. */
    @Override
    public void onFrame(ByteBuffer data) {
        Cv10KitReport.StereoFrame frame = Cv10KitReport.stereo(data, Cv10KitReport.FRAME_WIDTH, 1);
        if (frame != null) stereo.set(frame);
    }

    @Override
    public void onStereo(Cv10KitReport.StereoFrame frame) {
        if (frame != null) stereo.set(frame);
    }

    @Override
    public void onImage(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        Cv10KitReport.StereoFrame frame =
                Cv10KitReport.stereo(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride());
        if (frame != null) stereo.set(frame);
    }

    @Override
    public void onFailure(String message) { cameraFailure = message == null ? "External Y8 camera failed." : message; }

    private void closeCamera() {
        if (camera != null) camera.close();
        camera = null;
        if (v4l2 != null) v4l2.close();
        v4l2 = null;
        stereo.set(null);
    }

    @Override
    public void onDestroy() {
        latest = null;
        clearHands();
        if (worker != null) {
            worker.interrupt();
            status = "OpenXR locator tracking is stopped.";
        }
        closeCamera();
        super.onDestroy();
    }
}
