// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Rule-based hand gesture classification for the Mercury native path.
 *
 * Port of hand-pointer's gesture_classifier.cpp + gesture_stabilizer.cpp
 * (docs/android-capture-runbook.md §9.9 / WP4 Tier 2 shortcuts) so the
 * Mercury backend emits the same GESTURE_RAW / GESTURE_STABLE ids that
 * cv10_hand.c consumes. No model is involved: the rules read the same 3D
 * joint geometry Mercury already outputs, so they cost microseconds.
 *
 * Input landmarks follow MediaPipe's 21-point layout (wrist 0, thumb
 * CMC/MCP/IP/TIP 1..4, then MCP/PIP/DIP/TIP for index 5..8, middle 9..12,
 * ring 13..16, little 17..20) in hand-pointer's optical camera space
 * (x right, y down, z forward), which caller derives from Mercury's XRT
 * joints after the same to_optical() flip used for wrist/index_tip.
 *
 * The bend / reach / axis rules are orientation-invariant; the only
 * direction-dependent rule is Thumb_Up vs Thumb_Down, which assumes y grows
 * downwards (an up-pointing thumb has thumb_tip.y < wrist.y).
 */
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace xrt::tracking::hand::mercury {

struct GestureVec3
{
	float x = 0.0f;
	float y = 0.0f;
	float z = 0.0f;

	GestureVec3 operator-(const GestureVec3 &other) const
	{
		return {x - other.x, y - other.y, z - other.z};
	}
	float
	norm() const
	{
		return std::sqrt(x * x + y * y + z * z);
	}
	float
	dot(const GestureVec3 &other) const
	{
		return x * other.x + y * other.y + z * other.z;
	}
};

/// Same numeric ids as hand-pointer's HandGesture and cv10_hand.c's
/// enum cv10_hand_gesture (0 = None, 1..7 = the seven canned gestures).
enum class HandGesture : int
{
	kNone = 0,
	kClosedFist = 1,
	kOpenPalm = 2,
	kPointingUp = 3,
	kThumbDown = 4,
	kThumbUp = 5,
	kVictory = 6,
	kILoveYou = 7,
};

inline const char *
gesture_name(HandGesture gesture)
{
	switch (gesture) {
	case HandGesture::kClosedFist:
		return "Closed_Fist";
	case HandGesture::kOpenPalm:
		return "Open_Palm";
	case HandGesture::kPointingUp:
		return "Pointing_Up";
	case HandGesture::kThumbDown:
		return "Thumb_Down";
	case HandGesture::kThumbUp:
		return "Thumb_Up";
	case HandGesture::kVictory:
		return "Victory";
	case HandGesture::kILoveYou:
		return "ILoveYou";
	case HandGesture::kNone:
	default:
		return "None";
	}
}

struct GestureFingerState
{
	bool thumb = false;
	bool index = false;
	bool middle = false;
	bool ring = false;
	bool pinky = false;
};

struct GestureResult
{
	HandGesture gesture = HandGesture::kNone;
	GestureFingerState fingers;
	/// Bend angles in degrees (thumb/index/middle/ring/pinky), -1 when the
	/// joints needed for that finger were not measured.
	double bend_deg[5] = {-1.0, -1.0, -1.0, -1.0, -1.0};
	double thumb_mcp_bend_deg = -1.0;
	double thumb_spread = -1.0;
	double thumb_axis_alignment = -2.0;
};

/// MediaPipe 21-landmark layout constants.
static constexpr int kGestureLandmarkCount = 21;

/// Classify one frame from the 21 landmarks. `valid[i] == false` marks a
/// landmark that was not measured; rules that need it fall back or return
/// kNone, mirroring hand-pointer's HandObservation::landmark_measured.
inline GestureResult
classify_gesture(const std::array<GestureVec3, kGestureLandmarkCount> &landmarks,
                 const std::array<bool, kGestureLandmarkCount> &valid)
{
	// Same thresholds as hand-pointer/core/src/gesture_classifier.cpp; the
	// rationale lives there (bend angle instead of tip/wrist ratios, thumb
	// reach instead of IP bend because the IP bend sits on the 45 deg line
	// for both tucked and extended thumbs on live data).
	constexpr double kExtendedBendDeg = 45.0;
	constexpr double kThumbExtendedBendDeg = 45.0;
	constexpr double kThumbMinSpread = 0.70;

	const auto measured = [&](int index, GestureVec3 *out) -> bool {
		if (index < 0 || index >= kGestureLandmarkCount || !valid[static_cast<std::size_t>(index)]) {
			return false;
		}
		*out = landmarks[static_cast<std::size_t>(index)];
		return true;
	};
	const auto bend_degrees = [&](int a, int middle, int b, double *out_deg) -> bool {
		GestureVec3 pa, pm, pb;
		if (!measured(a, &pa) || !measured(middle, &pm) || !measured(b, &pb)) {
			return false;
		}
		const GestureVec3 incoming = pm - pa;
		const GestureVec3 outgoing = pb - pm;
		const double lengths = static_cast<double>(incoming.norm()) * static_cast<double>(outgoing.norm());
		if (lengths <= 1e-12) {
			return false;
		}
		double cosine = static_cast<double>(incoming.dot(outgoing)) / lengths;
		cosine = std::clamp(cosine, -1.0, 1.0);
		*out_deg = std::acos(cosine) * 180.0 / 3.14159265358979323846;
		return true;
	};

	GestureResult result;
	// A hand without the wrist landmark is not a measurable hand (the caller
	// only has all-or-nothing XRT joints today, but keep the guard explicit).
	if (!valid[0]) {
		return result;
	}

	// Thumb chain: MCP(2) -> IP(3) -> TIP(4).
	double bend = 0.0;
	const bool have_thumb_bend = bend_degrees(2, 3, 4, &bend);
	if (have_thumb_bend) {
		result.bend_deg[0] = bend;
	}
	double thumb_mcp_bend = 0.0;
	if (bend_degrees(1, 2, 3, &thumb_mcp_bend)) {
		result.thumb_mcp_bend_deg = thumb_mcp_bend;
	}
	GestureVec3 wrist, index_mcp, thumb_tip;
	const bool have_wrist = measured(0, &wrist);
	const bool have_index_mcp = measured(5, &index_mcp);
	const bool have_thumb_tip = measured(4, &thumb_tip);
	if (have_wrist && have_index_mcp && have_thumb_tip) {
		const double palm = (index_mcp - wrist).norm();
		if (palm > 1e-6) {
			result.thumb_spread = (thumb_tip - index_mcp).norm() / palm;
		}
	}
	GestureVec3 thumb_mcp, middle_mcp;
	if (have_wrist && measured(9, &middle_mcp) && measured(2, &thumb_mcp) && have_thumb_tip) {
		const GestureVec3 axis = middle_mcp - wrist;
		const GestureVec3 thumb_dir = thumb_tip - thumb_mcp;
		const double lengths = static_cast<double>(axis.norm()) * static_cast<double>(thumb_dir.norm());
		if (lengths > 1e-12) {
			result.thumb_axis_alignment =
			    std::clamp(static_cast<double>(axis.dot(thumb_dir)) / lengths, -1.0, 1.0);
		}
	}
	if (result.thumb_spread >= 0.0) {
		result.fingers.thumb = result.thumb_spread >= kThumbMinSpread;
	} else if (have_thumb_bend) {
		result.fingers.thumb = bend < kThumbExtendedBendDeg;
	}

	// Finger chains: MCP -> PIP -> TIP.
	const int finger_joints[4][3] = {{5, 6, 8}, {9, 10, 12}, {13, 14, 16}, {17, 18, 20}};
	bool *const finger_flags[4] = {
	    &result.fingers.index, &result.fingers.middle, &result.fingers.ring, &result.fingers.pinky};
	for (int i = 0; i < 4; ++i) {
		if (bend_degrees(finger_joints[i][0], finger_joints[i][1], finger_joints[i][2], &bend)) {
			result.bend_deg[i + 1] = bend;
			*finger_flags[i] = bend < kExtendedBendDeg;
		}
	}

	const GestureFingerState &f = result.fingers;
	const int extended_fingers = static_cast<int>(f.index) + static_cast<int>(f.middle) +
	                             static_cast<int>(f.ring) + static_cast<int>(f.pinky);

	// Specific shapes first, then the two broad ones (mirrors hand-pointer).
	if (f.thumb && f.index && f.pinky && !f.middle && !f.ring) {
		result.gesture = HandGesture::kILoveYou;
	} else if (f.index && f.middle && !f.ring && !f.pinky) {
		result.gesture = HandGesture::kVictory;
	} else if (f.index && !f.middle && !f.ring && !f.pinky) {
		result.gesture = HandGesture::kPointingUp;
	} else if (extended_fingers == 4) {
		result.gesture = HandGesture::kOpenPalm;
	} else if (extended_fingers == 0) {
		if (!f.thumb) {
			result.gesture = HandGesture::kClosedFist;
		} else {
			GestureVec3 wrist_pt, thumb_tip_pt;
			if (measured(0, &wrist_pt) && measured(4, &thumb_tip_pt)) {
				result.gesture = (thumb_tip_pt.y < wrist_pt.y) ? HandGesture::kThumbUp : HandGesture::kThumbDown;
			}
		}
	}
	return result;
}

struct GestureStabilizerConfig
{
	int window_frames = 5;
	int confirm_frames = 3;
	int min_run_frames = 2;
	double max_missing_ms = 450.0;
	int min_missing_frames = 1;
};

struct GestureDecision
{
	HandGesture gesture = HandGesture::kNone;
	HandGesture raw = HandGesture::kNone;
	bool changed = false;
	bool coasting = false;
	int votes = 0;
};

class GestureStabilizer
{
public:
	static constexpr int kMaxWindowFrames = 15;

	explicit GestureStabilizer(GestureStabilizerConfig config = {})
	{
		config.window_frames = std::clamp(config.window_frames, 1, kMaxWindowFrames);
		const int min_confirm = config.window_frames / 2 + 1;
		config.confirm_frames = std::clamp(config.confirm_frames, min_confirm, config.window_frames);
		config.min_missing_frames = std::max(config.min_missing_frames, 0);
		config.max_missing_ms = std::max(config.max_missing_ms, 0.0);
		config.min_run_frames = std::clamp(config.min_run_frames, 1, config.confirm_frames);
		config_ = config;
	}

	/// Feed one accepted frame's classification.
	GestureDecision
	update(const GestureResult &result, std::int64_t /*timestamp_ns*/)
	{
		missing_frames_ = 0;
		missing_ms_ = 0.0;
		in_hole_ = false;
		hole_start_ns_ = 0;
		window_[static_cast<std::size_t>(head_)] = result.gesture;
		head_ = (head_ + 1) % config_.window_frames;
		if (count_ < config_.window_frames) {
			++count_;
		}
		if (result.gesture == last_raw_) {
			++run_;
		} else {
			last_raw_ = result.gesture;
			run_ = 1;
		}
		return finish(result.gesture, false);
	}

	/// Feed a frame with no observation (hand lost / hand detection failed).
	GestureDecision
	update_missing(std::int64_t timestamp_ns)
	{
		++missing_frames_;
		last_raw_ = HandGesture::kNone;
		run_ = 0;
		if (!in_hole_) {
			in_hole_ = true;
			hole_start_ns_ = timestamp_ns;
		}
		missing_ms_ = static_cast<double>(timestamp_ns - hole_start_ns_) / 1e6;
		if (missing_ms_ < 0.0) {
			missing_ms_ = 0.0;
		}
		return finish(HandGesture::kNone, true);
	}

	void
	reset()
	{
		window_.fill(HandGesture::kNone);
		head_ = 0;
		count_ = 0;
		confirmed_ = HandGesture::kNone;
		last_raw_ = HandGesture::kNone;
		run_ = 0;
		missing_frames_ = 0;
		missing_ms_ = 0.0;
		in_hole_ = false;
		hole_start_ns_ = 0;
	}

	HandGesture
	confirmed() const
	{
		return confirmed_;
	}

private:
	int
	count_votes(HandGesture gesture) const
	{
		int votes = 0;
		for (int i = 0; i < count_; ++i) {
			if (window_[static_cast<std::size_t>(i)] == gesture) {
				++votes;
			}
		}
		return votes;
	}

	void
	clear_window()
	{
		window_.fill(HandGesture::kNone);
		head_ = 0;
		count_ = 0;
	}

	GestureDecision
	finish(HandGesture raw, bool missing)
	{
		GestureDecision decision;
		decision.raw = raw;

		if (missing) {
			const bool past_ms = missing_ms_ > config_.max_missing_ms;
			const bool past_frames = missing_frames_ >= config_.min_missing_frames;
			if (past_ms && past_frames) {
				clear_window();
				if (confirmed_ != HandGesture::kNone) {
					confirmed_ = HandGesture::kNone;
					decision.changed = true;
				}
				decision.gesture = confirmed_;
				return decision;
			}
			decision.coasting = true;
			decision.gesture = confirmed_;
			decision.votes = count_votes(confirmed_);
			return decision;
		}

		// Majority vote; the incumbent wins ties so a switch needs a strict
		// majority, and the candidate must also own the trailing run.
		HandGesture best = confirmed_;
		int best_votes = count_votes(confirmed_);
		for (int g = 0; g < 8; ++g) {
			const auto candidate = static_cast<HandGesture>(g);
			if (candidate == confirmed_) {
				continue;
			}
			const int votes = count_votes(candidate);
			if (votes > best_votes) {
				best_votes = votes;
				best = candidate;
			}
		}
		const bool run_holds = best == raw && run_ >= config_.min_run_frames;
		if (best != confirmed_ && best_votes >= config_.confirm_frames && run_holds) {
			confirmed_ = best;
			decision.changed = true;
		}
		decision.gesture = confirmed_;
		decision.votes = count_votes(confirmed_);
		return decision;
	}

	GestureStabilizerConfig config_;
	std::array<HandGesture, kMaxWindowFrames> window_{};
	int head_ = 0;
	int count_ = 0;
	HandGesture confirmed_ = HandGesture::kNone;
	HandGesture last_raw_ = HandGesture::kNone;
	int run_ = 0;
	int missing_frames_ = 0;
	double missing_ms_ = 0.0;
	bool in_hole_ = false;
	std::int64_t hole_start_ns_ = 0;
};

} // namespace xrt::tracking::hand::mercury
