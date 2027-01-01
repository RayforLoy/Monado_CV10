// Copyright 2026, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Dual-ratio pinch gate for Mercury hand joint sets (Gate 1 port).
 * @ingroup tracking
 */

#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace xrt::tracking::hand::mercury {

/*!
 * Configuration of the dual-ratio pinch gate.
 *
 * Gate 1 tuning (hand-pointer docs/l3-gate1-tune.md) measured on the 12-clip
 * L3 suite that the 3D thumb-index gap of Mercury joints is inflated by
 * thumb/index depth disagreement (|dz|): on clip 02 at 52 cm a real pinch had
 * an image-plane gap of 28.7 mm (same as MediaPipe's 27.9 mm) while the 3D gap
 * was 63.6 mm because dz was 57 mm. A single 3D ratio gate missed 2 of 3
 * pinches at distance and 1 of 3 at low light.
 *
 * Pressing therefore needs BOTH:
 *   image-plane gap / palm < enter_ratio_image   (0.48)
 *   3D gap / palm         < enter_ratio_3d      (0.58, loose upper bound)
 * and releasing needs EITHER gap past its release ratio (0.58 / 0.68). The
 * 3D gate blocks frames where occlusion or overlapping hands shrink the
 * projected gap without a real pinch (clip 11: r2 0.45 but r3 0.61).
 *
 * Palm length is Mercury's wrist -> middle proximal MCP (XRT joints 1 -> 12),
 * the definition Gate 1 was tuned on. (hand-pointer's PinchStateMachine uses
 * wrist -> index MCP instead, hence its rescaled 0.465/0.565 and 0.56/0.66.)
 */
struct PinchGateConfig
{
	/// Image-plane (x/y) gap / palm thresholds.
	double enter_ratio_image = 0.48;
	double release_ratio_image = 0.58;
	/// 3D gap / palm thresholds; loose bounds that reject depth-inconsistent frames.
	double enter_ratio_3d = 0.58;
	double release_ratio_3d = 0.68;
	/// Absolute millimetre fallback when the palm length is unusable.
	double enter_mm = 45.0;
	double release_mm = 55.0;
	/// Samples in the gap median window (trailing window, causal).
	int median_window = 3;
	/// Consecutive frames past release before a pinch ends.
	int release_confirm_frames = 2;
	/// Frames after a press during which another press is suppressed.
	int refractory_frames = 6;
	/// Minimum |index_tip - wrist| / palm_width for the index finger to count as
	/// extended (a fist also has a small thumb-index gap). <= 0 to skip.
	double min_index_extension = 1.9;
	/// Below this a palm length is a degenerate landmark set, not a hand.
	double min_palm_length_mm = 30.0;
	/// Missing-frame coasting: frames and duration before a press is given up.
	int min_missing_frames = 1;
	double max_missing_ms = 450.0;
	/// Optional side-view (edge-on palm) adaptive ratios, disabled by default:
	/// side_nz_threshold <= 0 keeps the front ratios for every frame.
	/// When > 0 and |palm_normal . optical_axis| < threshold for the current
	/// sample (palm normal from index/little/middle proximal points), these
	/// looser ratios replace the front enter/release ratios. Tuned offline on
	/// the L3 12-clip suite (hand-pointer docs/l3-pinch-side-gate-2027-01-01.md):
	/// 07/08 side clips 3/3+3/3 with 01-04 12/12, 10 2/2 and 09/11/12 0 FP.
	double side_nz_threshold = 0.0;
	double side_enter_ratio_image = 0.58;
	double side_release_ratio_image = 0.64;
	double side_enter_ratio_3d = 0.80;
	double side_release_ratio_3d = 0.90;
};

/// One hand sample in metres, Monado/OpenXR local frame (z is the optical axis).
struct PinchSample
{
	bool valid = false;
	float index_tip[3] = {0.0f, 0.0f, 0.0f};
	float thumb_tip[3] = {0.0f, 0.0f, 0.0f};
	float wrist[3] = {0.0f, 0.0f, 0.0f};
	float middle_proximal[3] = {0.0f, 0.0f, 0.0f};
	/// Palm points used only for the optional side-view gate (palm normal).
	/// Leaving them zero/equal makes the sample non-side (front ratios).
	float index_proximal[3] = {0.0f, 0.0f, 0.0f};
	float little_proximal[3] = {0.0f, 0.0f, 0.0f};
	/// Metres, > 0 enables the folded-index gate (e.g. index proximal to little proximal).
	float palm_width = 0.0f;
	int64_t timestamp_ns = 0;
};

struct PinchGateOutput
{
	bool pressed = false;
	bool released = false;
};

/*!
 * State machine mirroring hand_pointer::PinchStateMachine (causal median
 * window, latch/armed hysteresis, release confirmation, refractory) with the
 * Mercury palm definition and Gate 1 thresholds.
 */
class PinchGate
{
public:
	static constexpr int kMaxMedianWindow = 9;

	explicit PinchGate(PinchGateConfig config = {}) : config_(config)
	{
		config_.median_window = std::clamp(config_.median_window, 1, kMaxMedianWindow);
		config_.release_confirm_frames = std::max(config_.release_confirm_frames, 1);
		config_.refractory_frames = std::max(config_.refractory_frames, 0);
		config_.min_missing_frames = std::max(config_.min_missing_frames, 0);
		config_.max_missing_ms = std::max(config_.max_missing_ms, 0.0);
	}

	void
	reset()
	{
		pinched_ = false;
		armed_ = false;
		has_pressed_ = false;
		open_frames_ = 0;
		gap_count_ = 0;
		missing_frames_ = 0;
		missing_ms_ = 0.0;
		hole_start_ns_ = 0;
		frame_ = 0;
		last_press_frame_ = 0;
	}

	bool
	pinched() const
	{
		return pinched_;
	}

	PinchGateOutput
	update(const PinchSample &sample)
	{
		PinchGateOutput out;
		if (!sample.valid) {
			return on_missing(sample.timestamp_ns);
		}

		const double dx = static_cast<double>(sample.index_tip[0]) - sample.thumb_tip[0];
		const double dy = static_cast<double>(sample.index_tip[1]) - sample.thumb_tip[1];
		const double dz = static_cast<double>(sample.index_tip[2]) - sample.thumb_tip[2];
		const double gap_mm = std::sqrt(dx * dx + dy * dy + dz * dz) * 1000.0;
		// The optical axis is z: the image-plane component is x/y only.
		const double image_gap_mm = std::hypot(dx, dy) * 1000.0;
		const double px = static_cast<double>(sample.wrist[0]) - sample.middle_proximal[0];
		const double py = static_cast<double>(sample.wrist[1]) - sample.middle_proximal[1];
		const double pz = static_cast<double>(sample.wrist[2]) - sample.middle_proximal[2];
		const double palm_mm = std::sqrt(px * px + py * py + pz * pz) * 1000.0;
		if (!std::isfinite(gap_mm) || !std::isfinite(image_gap_mm) || !std::isfinite(palm_mm)) {
			return on_missing(sample.timestamp_ns);
		}

		missing_frames_ = 0;
		missing_ms_ = 0.0;
		hole_start_ns_ = 0;
		push_gap(gap_mm, image_gap_mm);
		++frame_;

		const double gap = median_of(gaps_, gap_count_);
		const double image_gap = median_of(image_gaps_, gap_count_);

		bool side = false;
		if (config_.side_nz_threshold > 0.0) {
			const double ax = static_cast<double>(sample.index_proximal[0]) - sample.middle_proximal[0];
			const double ay = static_cast<double>(sample.index_proximal[1]) - sample.middle_proximal[1];
			const double az = static_cast<double>(sample.index_proximal[2]) - sample.middle_proximal[2];
			const double bx = static_cast<double>(sample.little_proximal[0]) - sample.middle_proximal[0];
			const double by = static_cast<double>(sample.little_proximal[1]) - sample.middle_proximal[1];
			const double bz = static_cast<double>(sample.little_proximal[2]) - sample.middle_proximal[2];
			const double nx = ay * bz - az * by;
			const double ny = az * bx - ax * bz;
			const double nz = ax * by - ay * bx;
			const double nlen = std::sqrt(nx * nx + ny * ny + nz * nz);
			if (std::isfinite(nlen) && nlen > 1e-12) {
				side = std::fabs(nz) / nlen < config_.side_nz_threshold;
			}
		}

		Gate gate;
		gate.enter_mm = config_.enter_mm;
		gate.release_mm = config_.release_mm;
		gate.image_active = false;
		if (palm_mm >= config_.min_palm_length_mm) {
			const double enter_ratio_3d = side ? config_.side_enter_ratio_3d : config_.enter_ratio_3d;
			const double release_ratio_3d = side ? config_.side_release_ratio_3d : config_.release_ratio_3d;
			const double enter_ratio_image = side ? config_.side_enter_ratio_image : config_.enter_ratio_image;
			const double release_ratio_image =
			    side ? config_.side_release_ratio_image : config_.release_ratio_image;
			gate.enter_mm = enter_ratio_3d * palm_mm;
			gate.release_mm = release_ratio_3d * palm_mm;
			gate.enter_image_mm = enter_ratio_image * palm_mm;
			gate.release_image_mm = release_ratio_image * palm_mm;
			gate.image_active = true;
		}

		const bool past_release = gap > gate.release_mm ||
		                          (gate.image_active && image_gap > gate.release_image_mm);
		const bool below_enter =
		    gap < gate.enter_mm && (!gate.image_active || image_gap < gate.enter_image_mm);

		if (pinched_) {
			if (past_release) {
				++open_frames_;
				if (open_frames_ >= config_.release_confirm_frames) {
					pinched_ = false;
					armed_ = true;
					open_frames_ = 0;
					out.released = true;
				}
			} else {
				open_frames_ = 0;
			}
			return out;
		}
		open_frames_ = 0;

		if (past_release) {
			armed_ = true;
			return out;
		}
		if (!armed_) {
			return out;
		}
		if (gap_count_ < config_.median_window) {
			return out;
		}
		if (!below_enter) {
			return out;
		}
		// A folded index finger also has a small thumb-index gap.
		if (sample.palm_width > 0.0f && config_.min_index_extension > 0.0) {
			const double rx = static_cast<double>(sample.index_tip[0]) - sample.wrist[0];
			const double ry = static_cast<double>(sample.index_tip[1]) - sample.wrist[1];
			const double rz = static_cast<double>(sample.index_tip[2]) - sample.wrist[2];
			const double extension = std::sqrt(rx * rx + ry * ry + rz * rz) / sample.palm_width;
			if (extension <= config_.min_index_extension) {
				return out;
			}
		}
		if (has_pressed_ && (frame_ - last_press_frame_) < config_.refractory_frames) {
			return out;
		}

		pinched_ = true;
		armed_ = false;
		has_pressed_ = true;
		last_press_frame_ = frame_;
		out.pressed = true;
		return out;
	}

private:
	struct Gate
	{
		double enter_mm = 0.0;
		double release_mm = 0.0;
		double enter_image_mm = 0.0;
		double release_image_mm = 0.0;
		bool image_active = false;
	};

	PinchGateOutput
	on_missing(int64_t timestamp_ns)
	{
		PinchGateOutput out;
		++frame_;
		if (missing_frames_ == 0) {
			hole_start_ns_ = timestamp_ns;
			missing_ms_ = 0.0;
		}
		++missing_frames_;
		if (hole_start_ns_ > 0 && timestamp_ns > hole_start_ns_) {
			missing_ms_ = static_cast<double>(timestamp_ns - hole_start_ns_) / 1e6;
		}
		if (missing_frames_ <= config_.min_missing_frames || missing_ms_ < config_.max_missing_ms) {
			return out; // coast
		}
		// Long hole: the hand may genuinely be gone; end the press and rebuild
		// the median window from frames of the new hand.
		if (pinched_) {
			out.released = true;
		}
		pinched_ = false;
		armed_ = false;
		open_frames_ = 0;
		gap_count_ = 0;
		return out;
	}

	void
	push_gap(double gap_mm, double image_gap_mm)
	{
		const int window = config_.median_window;
		if (gap_count_ < window) {
			gaps_[gap_count_] = gap_mm;
			image_gaps_[gap_count_] = image_gap_mm;
			++gap_count_;
			return;
		}
		std::move(gaps_.begin() + 1, gaps_.begin() + window, gaps_.begin());
		gaps_[window - 1] = gap_mm;
		std::move(image_gaps_.begin() + 1, image_gaps_.begin() + window, image_gaps_.begin());
		image_gaps_[window - 1] = image_gap_mm;
	}

	double
	median_of(const std::array<double, kMaxMedianWindow> &window, int count) const
	{
		std::array<double, kMaxMedianWindow> sorted{};
		std::copy_n(window.begin(), count, sorted.begin());
		const int middle = count / 2;
		std::nth_element(sorted.begin(), sorted.begin() + middle, sorted.begin() + count);
		return sorted[static_cast<std::size_t>(middle)];
	}

	PinchGateConfig config_;
	bool pinched_ = false;
	bool armed_ = false;
	bool has_pressed_ = false;
	int open_frames_ = 0;
	int frame_ = 0;
	int last_press_frame_ = 0;
	int missing_frames_ = 0;
	double missing_ms_ = 0.0;
	int64_t hole_start_ns_ = 0;
	std::array<double, kMaxMedianWindow> gaps_{};
	std::array<double, kMaxMedianWindow> image_gaps_{};
	int gap_count_ = 0;
};

} // namespace xrt::tracking::hand::mercury
