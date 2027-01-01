// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Mobile Mercury hand pipeline for Cv10HandTrackingService (Gate 2 Step 2).
 *
 * Owns one Mercury t_hand_tracking_sync instance plus the Gate 1 dual-ratio
 * pinch gate. Input is the raw 615,680-byte CV10 UVC frame (row-interleaved
 * 640x480 stereo + 1280-byte metadata), the exact format the Java service
 * already reassembles for the MediaPipe JNI. Output is the same 24-float
 * layout as hand-pointer's NativeBridge so the Java service keeps one sample
 * path and one driver contract (cv10_hand.c reads Cv10HandTrackingService).
 *
 * Joint coordinates are converted from Mercury's OpenXR camera convention
 * (x right, y up, z back) to hand-pointer's OpenCV optical convention
 * (x right, y down, z forward) before clamping the geometry into the outputs,
 * because CameraToHmd in the service is calibrated for the latter.
 *
 * Pinch uses hg_pinch.hpp (Mercury palm wrist -> middle proximal, dual image /
 * 3D ratio gate) fed with Mercury frame joints. Gestures use hg_gesture.hpp
 * (rule-based classifier + majority-vote stabilizer, the same ids cv10_hand.c
 * consumes); they are emitted on tracked bright frames and reset on loss.
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "xrt/xrt_defines.h"
#include "tracking/t_hand_tracking.h"
#include "tracking/t_tracking.h"

namespace hvrg {

class MercuryHandPipeline
{
public:
	static constexpr int kWidth = 640;
	static constexpr int kHeight = 480;
	static constexpr std::size_t kPlaneBytes = static_cast<std::size_t>(kWidth) * kHeight;
	static constexpr std::size_t kMetaBytes = 1280;
	static constexpr std::size_t kFrameBytes = kPlaneBytes * 2 + kMetaBytes;
	static constexpr std::uint16_t kBrightExposureUs = 500;
	static constexpr int kOutSize = 24;

	// Same indices as hand-pointer's NativeBridge / nativeProcess.
	enum OutIndex : int
	{
		kOutTracked = 0,
		kOutPressed = 1,
		kOutReleased = 2,
		kOutPinched = 3,
		kOutPalmX = 4,
		kOutPalmY = 5,
		kOutPalmZ = 6,
		kOutHasPalm = 7,
		kOutIndexX = 8,
		kOutIndexY = 9,
		kOutIndexZ = 10,
		kOutGestureRaw = 11,
		kOutGestureStable = 12,
		kOutGapMm = 13,
		kOutPalmLenMm = 14,
		kOutSelfCheck = 15,
		kOutAccepted = 16,
		kOutLeftMode = 17,
		kOutRightMode = 18,
		kOutProcessed = 19,
		kOutWristX = 20,
		kOutWristY = 21,
		kOutWristZ = 22,
	};

	MercuryHandPipeline() = default;
	~MercuryHandPipeline();

	MercuryHandPipeline(const MercuryHandPipeline &) = delete;
	MercuryHandPipeline &operator=(const MercuryHandPipeline &) = delete;

	/**
	 * Load the locator calibration file, create the Mercury tracker and load
	 * both ONNX models from models_dir. Returns false with *error set.
	 */
	bool init(const std::string &models_dir,
	          const std::string &calibration_path,
	          bool side_pinch,
	          std::string *error);

	/**
	 * Process one raw CV10 frame.
	 * Returns 1 when a bright frame was processed, 0 when skipped (dark or
	 * invalid metadata), -1 on error. out must hold kOutSize floats.
	 */
	int process(const std::uint8_t *raw, std::size_t size, std::int64_t timestamp_ns, float *out);

	void shutdown();

private:
	::t_hand_tracking_sync *sync_ = nullptr;
	::t_stereo_camera_calibration *calib_ = nullptr;

	// Non-PinchGate type would pull the header into every caller; keep it opaque.
	struct PinchState;
	PinchState *pinch_ = nullptr;

	struct GestureState;
	GestureState *gestures_ = nullptr;

	std::vector<std::uint8_t> left_;
	std::vector<std::uint8_t> right_;

	bool side_pinch_ = false;
	int processed_ = 0;
	int tracked_ = 0;
};

/**
 * Validate a CV10 locator calibration file. Returns the stereo baseline in
 * metres (> 0), or negative: -1 unreadable, -2 parse error, -3 implausible.
 */
float
mercury_validate_calibration(const std::string &calibration_path);

} // namespace hvrg
