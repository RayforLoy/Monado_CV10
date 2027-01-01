// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Mobile Mercury hand pipeline implementation. See mercury_hand_pipeline.hpp.
 */

#include "mercury_hand_pipeline.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <new>
#include <vector>

#include "hg_gesture.hpp"
#include "hg_interface.h"
#include "hg_pinch.hpp"
#include "tracking/t_hand_tracking.h"
#include "xrt/xrt_frame.h"

namespace hvrg {

struct MercuryHandPipeline::GestureState
{
	xrt::tracking::hand::mercury::GestureStabilizer stabilizer;
};

struct MercuryHandPipeline::PinchState
{
	// Production frontend (hg_image_ops 4:1 box downscale + our CLAHE) shifts
	// the occlusion clip's 3D ratio slightly above Gate 1's 0.58 (probe used
	// OpenCV warpAffine/CLAHE), so the 3D press bound is 0.565 here; true
	// presses in the L3 suite peak at 0.549 on this same frontend.
	static xrt::tracking::hand::mercury::PinchGateConfig
	config(bool side_pinch)
	{
		xrt::tracking::hand::mercury::PinchGateConfig c;
		c.enter_ratio_3d = 0.565;
		// Side-view adaptive ratios (off by default, see hg_pinch.hpp and
		// hand-pointer docs/l3-pinch-side-gate-2027-01-01.md). The threshold
		// and side ratios are the offline-tuned values. On Android the switch
		// comes from the hvrg_pinch_side global setting via nativeCreate;
		// MERCURY_PINCH_SIDE=1 is kept for local diagnostic runs.
		bool side = side_pinch;
		if (!side) {
			const char *side_env = std::getenv("MERCURY_PINCH_SIDE");
			if (side_env != nullptr && *side_env != '\0' && std::strcmp(side_env, "0") != 0) {
				side = true;
			}
		}
		if (side) {
			c.side_nz_threshold = 0.42;
		}
		return c;
	}

	explicit PinchState(bool side_pinch) : gate(config(side_pinch)) {}

	xrt::tracking::hand::mercury::PinchGate gate;
};

namespace {

struct CameraBlock
{
	double fx = 0.0, fy = 0.0, cx = 0.0, cy = 0.0;
	double k[8] = {};
	// Stored qx qy qz qw, then translation. Identity for the left camera.
	double q[4] = {0.0, 0.0, 0.0, 1.0};
	double t[3] = {};
};

std::uint64_t
read_u64(const std::uint8_t *bytes)
{
	std::uint64_t value = 0;
	for (int i = 0; i < 8; ++i) {
		value |= static_cast<std::uint64_t>(bytes[i]) << (8 * i);
	}
	return value;
}

std::uint32_t
read_u32(const std::uint8_t *bytes)
{
	std::uint32_t value = 0;
	for (int i = 0; i < 4; ++i) {
		value |= static_cast<std::uint32_t>(bytes[i]) << (8 * i);
	}
	return value;
}

double
read_double(const std::uint8_t *bytes)
{
	const std::uint64_t bits = read_u64(bytes);
	double value = 0.0;
	std::memcpy(&value, &bits, sizeof(value));
	return value;
}

bool
parse_camera_block(const std::uint8_t *bytes, CameraBlock *out)
{
	std::size_t offset = 1; // camera id
	const int width = static_cast<int>(read_u32(bytes + offset));
	offset += 4;
	const int height = static_cast<int>(read_u32(bytes + offset));
	offset += 4;
	offset += 4; // fps
	++offset;    // rolling shutter mode
	offset += 24; // readout time, exposure shift, camera-to-imu delay

	out->fx = read_double(bytes + offset);
	out->fy = read_double(bytes + offset + 8);
	out->cx = read_double(bytes + offset + 16);
	out->cy = read_double(bytes + offset + 24);
	offset += 32;

	++offset; // needs undistortion
	++offset; // distortion model byte
	for (int i = 0; i < 8; ++i) {
		out->k[i] = read_double(bytes + offset);
		offset += 8;
	}

	offset += 4 + 4 * 4; // autofocus code + compensation
	offset += 7 * 8;     // tracking body to camera

	out->q[0] = read_double(bytes + offset);
	out->q[1] = read_double(bytes + offset + 8);
	out->q[2] = read_double(bytes + offset + 16);
	out->q[3] = read_double(bytes + offset + 24);
	offset += 32;
	out->t[0] = read_double(bytes + offset);
	out->t[1] = read_double(bytes + offset + 8);
	out->t[2] = read_double(bytes + offset + 16);

	return width == 640 && height == 480 && out->fx > 0.0 && out->fy > 0.0 &&
	       std::isfinite(out->fx) && std::isfinite(out->fy);
}

// Quaternion (x, y, z, w) to a 3x3 row-major rotation matrix.
void
quat_to_matrix(const double q[4], double out[3][3])
{
	const double x = q[0], y = q[1], z = q[2], w = q[3];
	out[0][0] = 1.0 - 2.0 * (y * y + z * z);
	out[0][1] = 2.0 * (x * y - z * w);
	out[0][2] = 2.0 * (x * z + y * w);
	out[1][0] = 2.0 * (x * y + z * w);
	out[1][1] = 1.0 - 2.0 * (x * x + z * z);
	out[1][2] = 2.0 * (y * z - x * w);
	out[2][0] = 2.0 * (x * z - y * w);
	out[2][1] = 2.0 * (y * z + x * w);
	out[2][2] = 1.0 - 2.0 * (x * x + y * y);
}

bool
read_file(const std::string &path, std::vector<std::uint8_t> *bytes)
{
	std::ifstream input(path, std::ios::binary);
	if (!input) {
		return false;
	}
	bytes->assign(std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>());
	return !bytes->empty();
}

bool
parse_locator_calibration(const std::string &path, CameraBlock out[2], std::string *error)
{
	std::vector<std::uint8_t> bytes;
	if (!read_file(path, &bytes)) {
		if (error != nullptr) {
			*error = "cannot read calibration " + path;
		}
		return false;
	}
	if (bytes.size() < 0x280) {
		if (error != nullptr) {
			*error = "calibration file too small";
		}
		return false;
	}
	if (!parse_camera_block(bytes.data() + 0x40, &out[0]) ||
	    !parse_camera_block(bytes.data() + 0x170, &out[1])) {
		if (error != nullptr) {
			*error = "calibration block did not parse as two 640x480 cameras";
		}
		return false;
	}
	return true;
}

// Mercury reports joints in OpenXR camera space (x right, y up, z back).
// hand-pointer's observation contract and the service's CameraToHmd expect
// OpenCV optical space (x right, y down, z forward).
inline std::array<float, 3>
to_optical(const xrt_vec3 &v)
{
	return {v.x, -v.y, -v.z};
}

inline const xrt_vec3 &
joint(const xrt_hand_joint_set &set, enum xrt_hand_joint which)
{
	return set.values.hand_joint_set_default[which].relation.pose.position;
}

} // namespace

MercuryHandPipeline::~MercuryHandPipeline()
{
	shutdown();
}

void
MercuryHandPipeline::shutdown()
{
	if (sync_ != nullptr) {
		sync_->destroy(sync_);
		sync_ = nullptr;
	}
	if (calib_ != nullptr) {
		t_stereo_camera_calibration_reference(&calib_, nullptr);
		calib_ = nullptr;
	}
	delete pinch_;
	pinch_ = nullptr;
	delete gestures_;
	gestures_ = nullptr;
}

bool
MercuryHandPipeline::init(const std::string &models_dir,
                          const std::string &calibration_path,
                          bool side_pinch,
                          std::string *error)
{
	shutdown();

	CameraBlock blocks[2];
	if (!parse_locator_calibration(calibration_path, blocks, error)) {
		return false;
	}

	::t_stereo_camera_calibration *calib = nullptr;
	t_stereo_camera_calibration_alloc(&calib, T_DISTORTION_FISHEYE_KB4);
	if (calib == nullptr) {
		if (error != nullptr) {
			*error = "failed to allocate stereo calibration";
		}
		return false;
	}

	for (int view = 0; view < 2; ++view) {
		const CameraBlock &block = blocks[view];
		calib->view[view].image_size_pixels.w = kWidth;
		calib->view[view].image_size_pixels.h = kHeight;
		t_camera_calibration_fill_intrinsics(&calib->view[view], block.fx, block.fy, block.cx, block.cy);
		calib->view[view].distortion_model = T_DISTORTION_FISHEYE_KB4;
		// The kit stores raw[2] as a skipped slot; Mercury/Gate 1 use raw 0,1,3,4.
		calib->view[view].kb4.k1 = block.k[0];
		calib->view[view].kb4.k2 = block.k[1];
		calib->view[view].kb4.k3 = block.k[3];
		calib->view[view].kb4.k4 = block.k[4];
	}
	// Right camera pose in the left camera frame, as recorded (same as probe).
	quat_to_matrix(blocks[1].q, calib->camera_rotation);
	for (int i = 0; i < 3; ++i) {
		calib->camera_translation[i] = blocks[1].t[i];
	}

	struct t_hand_tracking_create_info info = {};
	info.cams_info.views[0].boundary_type = HT_IMAGE_BOUNDARY_NONE;
	info.cams_info.views[0].camera_orientation = CAMERA_ORIENTATION_0;
	info.cams_info.views[1].boundary_type = HT_IMAGE_BOUNDARY_NONE;
	info.cams_info.views[1].camera_orientation = CAMERA_ORIENTATION_0;
	info.masks_sink = nullptr;

	::t_hand_tracking_sync *sync = t_hand_tracking_sync_mercury_create(calib, info, models_dir.c_str());
	if (sync == nullptr) {
		if (error != nullptr) {
			*error = "Mercury tracker creation failed (models: " + models_dir + ")";
		}
		t_stereo_camera_calibration_reference(&calib, nullptr);
		return false;
	}

	calib_ = calib;
	sync_ = sync;
	side_pinch_ = side_pinch;
	pinch_ = new PinchState(side_pinch);
	gestures_ = new GestureState();
	left_.resize(kPlaneBytes);
	right_.resize(kPlaneBytes);
	processed_ = 0;
	tracked_ = 0;
	return true;
}

int
MercuryHandPipeline::process(const std::uint8_t *raw, std::size_t size, std::int64_t timestamp_ns, float *out)
{
	if (sync_ == nullptr || pinch_ == nullptr || gestures_ == nullptr || raw == nullptr || out == nullptr ||
	    size != kFrameBytes) {
		return -1;
	}
	std::memset(out, 0, sizeof(float) * kOutSize);

	const std::uint8_t *meta = raw + kPlaneBytes * 2;
	const std::uint16_t exposure_us =
	    static_cast<std::uint16_t>(meta[0x16]) | (static_cast<std::uint16_t>(meta[0x17]) << 8);
	out[kOutProcessed] = static_cast<float>(processed_);
	out[kOutAccepted] = static_cast<float>(tracked_);
	if (exposure_us <= kBrightExposureUs) {
		// Dark IR-illuminator frames carry no usable image; skip them before
		// touching the tracker or pinch gate, like the MediaPipe JNI path.
		out[kOutPinched] = pinch_->gate.pinched() ? 1.0f : 0.0f;
		return 0;
	}

	// Row-interleaved: 480 rows x (left 640 bytes, right 640 bytes).
	for (int row = 0; row < kHeight; ++row) {
		const std::uint8_t *src = raw + static_cast<std::size_t>(row) * kWidth * 2;
		std::memcpy(left_.data() + static_cast<std::size_t>(row) * kWidth, src, kWidth);
		std::memcpy(right_.data() + static_cast<std::size_t>(row) * kWidth, src + kWidth, kWidth);
	}

	struct xrt_frame left_frame = {};
	left_frame.width = kWidth;
	left_frame.height = kHeight;
	left_frame.stride = kWidth;
	left_frame.size = kPlaneBytes;
	left_frame.data = left_.data();
	left_frame.format = XRT_FORMAT_L8;
	left_frame.stereo_format = XRT_STEREO_FORMAT_NONE;
	left_frame.timestamp = timestamp_ns;
	left_frame.source_timestamp = timestamp_ns;

	struct xrt_frame right_frame = left_frame;
	right_frame.data = right_.data();

	struct xrt_hand_joint_set left_hand = {};
	struct xrt_hand_joint_set right_hand = {};
	std::int64_t out_ts = 0;
	t_ht_sync_process(sync_, &left_frame, &right_frame, &left_hand, &right_hand, &out_ts);
	processed_++;

	xrt::tracking::hand::mercury::PinchSample sample;
	sample.valid = false;
	sample.timestamp_ns = timestamp_ns;

	const struct xrt_hand_joint_set *hand = nullptr;
	if (right_hand.is_active) {
		hand = &right_hand;
	} else if (left_hand.is_active) {
		hand = &left_hand;
	}

	if (hand != nullptr) {
		tracked_++;
		const auto wrist = to_optical(joint(*hand, XRT_HAND_JOINT_WRIST));
		const auto index_tip = to_optical(joint(*hand, XRT_HAND_JOINT_INDEX_TIP));
		const auto thumb_tip = to_optical(joint(*hand, XRT_HAND_JOINT_THUMB_TIP));
		const auto middle_prox = to_optical(joint(*hand, XRT_HAND_JOINT_MIDDLE_PROXIMAL));
		const auto index_prox = to_optical(joint(*hand, XRT_HAND_JOINT_INDEX_PROXIMAL));
		const auto little_prox = to_optical(joint(*hand, XRT_HAND_JOINT_LITTLE_PROXIMAL));

		sample.valid = true;
		std::memcpy(sample.index_tip, index_tip.data(), sizeof(sample.index_tip));
		std::memcpy(sample.thumb_tip, thumb_tip.data(), sizeof(sample.thumb_tip));
		std::memcpy(sample.wrist, wrist.data(), sizeof(sample.wrist));
		std::memcpy(sample.middle_proximal, middle_prox.data(), sizeof(sample.middle_proximal));
		std::memcpy(sample.index_proximal, index_prox.data(), sizeof(sample.index_proximal));
		std::memcpy(sample.little_proximal, little_prox.data(), sizeof(sample.little_proximal));
		const float wx = index_prox[0] - little_prox[0];
		const float wy = index_prox[1] - little_prox[1];
		const float wz = index_prox[2] - little_prox[2];
		sample.palm_width = std::sqrt(wx * wx + wy * wy + wz * wz);

		const float gx = index_tip[0] - thumb_tip[0];
		const float gy = index_tip[1] - thumb_tip[1];
		const float gz = index_tip[2] - thumb_tip[2];
		const float px = wrist[0] - middle_prox[0];
		const float py = wrist[1] - middle_prox[1];
		const float pz = wrist[2] - middle_prox[2];

		out[kOutTracked] = 1.0f;
		out[kOutHasPalm] = 1.0f;
		// Same palm centre as the MediaPipe path: midpoint wrist / middle MCP.
		out[kOutPalmX] = 0.5f * (wrist[0] + middle_prox[0]);
		out[kOutPalmY] = 0.5f * (wrist[1] + middle_prox[1]);
		out[kOutPalmZ] = 0.5f * (wrist[2] + middle_prox[2]);
		out[kOutWristX] = wrist[0];
		out[kOutWristY] = wrist[1];
		out[kOutWristZ] = wrist[2];
		out[kOutIndexX] = index_tip[0];
		out[kOutIndexY] = index_tip[1];
		out[kOutIndexZ] = index_tip[2];
		out[kOutGapMm] = std::sqrt(gx * gx + gy * gy + gz * gz) * 1000.0f;
		out[kOutPalmLenMm] = std::sqrt(px * px + py * py + pz * pz) * 1000.0f;
		// Rule-based gesture classification on the same 21-point layout
		// hand-pointer's MediaPipe path used. Mercury joints are mapped to
		// wrist / thumb CMC..TIP / index..little MCP..TIP; METACARPAL joints
		// sit inside the palm and are not part of the 21-point layout. The
		// classifier assumes y grows downwards, which to_optical() provides.
		std::array<xrt::tracking::hand::mercury::GestureVec3, 21> landmarks = {};
		std::array<bool, 21> gesture_valid = {};
		static constexpr enum xrt_hand_joint kGestureJoints[21] = {
		    XRT_HAND_JOINT_WRIST,              // 0
		    XRT_HAND_JOINT_THUMB_METACARPAL,   // 1  thumb CMC
		    XRT_HAND_JOINT_THUMB_PROXIMAL,     // 2  thumb MCP
		    XRT_HAND_JOINT_THUMB_DISTAL,       // 3  thumb IP
		    XRT_HAND_JOINT_THUMB_TIP,          // 4
		    XRT_HAND_JOINT_INDEX_PROXIMAL,     // 5  index MCP
		    XRT_HAND_JOINT_INDEX_INTERMEDIATE, // 6  PIP
		    XRT_HAND_JOINT_INDEX_DISTAL,       // 7  DIP
		    XRT_HAND_JOINT_INDEX_TIP,          // 8
		    XRT_HAND_JOINT_MIDDLE_PROXIMAL,    // 9  middle MCP
		    XRT_HAND_JOINT_MIDDLE_INTERMEDIATE,// 10 PIP
		    XRT_HAND_JOINT_MIDDLE_DISTAL,      // 11 DIP
		    XRT_HAND_JOINT_MIDDLE_TIP,         // 12
		    XRT_HAND_JOINT_RING_PROXIMAL,      // 13 ring MCP
		    XRT_HAND_JOINT_RING_INTERMEDIATE,  // 14 PIP
		    XRT_HAND_JOINT_RING_DISTAL,        // 15 DIP
		    XRT_HAND_JOINT_RING_TIP,           // 16
		    XRT_HAND_JOINT_LITTLE_PROXIMAL,    // 17 little MCP
		    XRT_HAND_JOINT_LITTLE_INTERMEDIATE,// 18 PIP
		    XRT_HAND_JOINT_LITTLE_DISTAL,      // 19 DIP
		    XRT_HAND_JOINT_LITTLE_TIP,         // 20
		};
		for (int i = 0; i < 21; ++i) {
			const auto pt = to_optical(joint(*hand, kGestureJoints[i]));
			landmarks[static_cast<std::size_t>(i)] = {pt[0], pt[1], pt[2]};
			gesture_valid[static_cast<std::size_t>(i)] = 1;
		}
		const auto gesture_result = xrt::tracking::hand::mercury::classify_gesture(landmarks, gesture_valid);
		const auto gesture_decision = gestures_->stabilizer.update(gesture_result, timestamp_ns);
		out[kOutGestureRaw] = static_cast<float>(static_cast<int>(gesture_result.gesture));
		out[kOutGestureStable] = static_cast<float>(static_cast<int>(gesture_decision.gesture));
	} else {
		// Hand lost on a bright frame: let the vote window coast on just like
		// the MediaPipe JNI does; raw/stable outputs stay 0 for this frame.
		gestures_->stabilizer.update_missing(timestamp_ns);
	}

	const auto pinch_event = pinch_->gate.update(sample);
	out[kOutPinched] = pinch_->gate.pinched() ? 1.0f : 0.0f;
	out[kOutPressed] = pinch_event.pressed ? 1.0f : 0.0f;
	out[kOutReleased] = pinch_event.released ? 1.0f : 0.0f;

	// Offline pinch-gate tuning aid: MERCURY_PINCH_DUMP=<path> writes one row
	// per bright frame with the exact PinchSample fed to the gate.
	{
		static bool dump_checked = false;
		static std::FILE *dump_file = nullptr;
		if (!dump_checked) {
			dump_checked = true;
			const char *dump_path = std::getenv("MERCURY_PINCH_DUMP");
			if (dump_path != nullptr && *dump_path != '\0') {
				dump_file = std::fopen(dump_path, "w");
				if (dump_file != nullptr) {
					std::fprintf(dump_file,
					             "processed,ts_ns,valid,ix,iy,iz,tx,ty,tz,wx,wy,wz,mx,my,mz,palm_width,ipx,ipy,ipz,lpx,lpy,lpz\n");
				}
			}
		}
		if (dump_file != nullptr) {
			float ip[3] = {0.0f, 0.0f, 0.0f};
			float lp[3] = {0.0f, 0.0f, 0.0f};
			if (hand != nullptr) {
				const auto ipv = to_optical(joint(*hand, XRT_HAND_JOINT_INDEX_PROXIMAL));
				const auto lpv = to_optical(joint(*hand, XRT_HAND_JOINT_LITTLE_PROXIMAL));
				std::memcpy(ip, ipv.data(), sizeof(ip));
				std::memcpy(lp, lpv.data(), sizeof(lp));
			}
			std::fprintf(dump_file,
			             "%d,%lld,%d,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,"
			             "%.9g,%.9g,%.9g,%.9g,%.9g,%.9g\n",
			             processed_, (long long)sample.timestamp_ns, sample.valid ? 1 : 0,
			             sample.index_tip[0], sample.index_tip[1], sample.index_tip[2],
			             sample.thumb_tip[0], sample.thumb_tip[1], sample.thumb_tip[2],
			             sample.wrist[0], sample.wrist[1], sample.wrist[2],
			             sample.middle_proximal[0], sample.middle_proximal[1], sample.middle_proximal[2],
			             sample.palm_width, ip[0], ip[1], ip[2], lp[0], lp[1], lp[2]);
		}
	}
	out[kOutProcessed] = static_cast<float>(processed_);
	out[kOutAccepted] = static_cast<float>(tracked_);
	return 1;
}

float
mercury_validate_calibration(const std::string &calibration_path)
{
	CameraBlock blocks[2];
	std::string error;
	if (!parse_locator_calibration(calibration_path, blocks, &error)) {
		// Match hand-pointer's codes as closely as the error string allows.
		return error.rfind("cannot read", 0) == 0 ? -1.0f : -2.0f;
	}
	const double bx = blocks[1].t[0], by = blocks[1].t[1], bz = blocks[1].t[2];
	const double baseline_m = std::sqrt(bx * bx + by * by + bz * bz);
	if (!(baseline_m > 0.10 && baseline_m < 0.15)) {
		return -3.0f;
	}
	return static_cast<float>(baseline_m);
}

} // namespace hvrg
