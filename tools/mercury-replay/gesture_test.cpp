// Standalone test for Monado_CV10's hg_gesture.hpp (Mercury gesture classifier
// + stabilizer port). Build:
//   c++ -std=c++17 -I <Monado_CV10>/src/xrt/tracking/hand/mercury hg_gesture_test.cpp
#include <cstdio>
#include <cstring>
#include <string>

#include "hg_gesture.hpp"

using xrt::tracking::hand::mercury::GestureResult;
using xrt::tracking::hand::mercury::GestureStabilizer;
using xrt::tracking::hand::mercury::GestureVec3;
using xrt::tracking::hand::mercury::HandGesture;

static int failures = 0;

static void
check(bool condition, const char *message)
{
	if (!condition) {
		std::fprintf(stderr, "FAIL: %s\n", message);
		++failures;
	}
}

static std::array<GestureVec3, 21>
make_hand(bool index, bool middle, bool ring, bool pinky, bool thumb, float thumb_tip_y = -0.05f)
{
	std::array<GestureVec3, 21> p{};
	p[0] = {0.0f, 0.0f, 0.0f}; // wrist
	// Finger chains (MCP 5/9/13/17, PIP 6/10/14/18, DIP 7/11/15/19, TIP 8/12/16/20).
	const float xs[4] = {0.02f, 0.03f, 0.04f, 0.05f};
	const bool ext[4] = {index, middle, ring, pinky};
	for (int f = 0; f < 4; ++f) {
		const int mcp = 5 + f * 4;
		p[mcp] = {xs[f], 0.0f, 0.10f};
		p[mcp + 1] = {xs[f], 0.0f, 0.13f};
		p[mcp + 2] = {xs[f], 0.0f, ext[f] ? 0.16f : 0.12f};
		p[mcp + 3] = {xs[f], 0.0f, ext[f] ? 0.19f : 0.09f};
	}
	// Thumb CMC(1) / MCP(2) / IP(3) / TIP(4).
	p[1] = {0.02f, 0.0f, 0.03f};
	p[2] = {0.03f, 0.0f, 0.06f};
	p[3] = {0.055f, 0.0f, 0.095f};
	if (thumb) {
		p[4] = {0.11f, thumb_tip_y, 0.15f};
		// Keep the thumb straight (small IP bend) regardless of the up/down flip.
		p[3] = {0.07f, thumb_tip_y * 0.5f, 0.105f};
	} else {
		p[4] = {0.04f, 0.0f, 0.085f};
	}
	return p;
}

static GestureResult
classify(const std::array<GestureVec3, 21> &p)
{
	std::array<bool, 21> valid{};
	valid.fill(true);
	return xrt::tracking::hand::mercury::classify_gesture(p, valid);
}

int
main()
{
	check(classify(make_hand(true, true, true, true, true)).gesture == HandGesture::kOpenPalm, "all extended -> Open_Palm");
	check(classify(make_hand(false, false, false, false, false)).gesture == HandGesture::kClosedFist,
	      "all curled -> Closed_Fist");
	check(classify(make_hand(true, false, false, false, false)).gesture == HandGesture::kPointingUp,
	      "index only -> Pointing_Up");
	check(classify(make_hand(true, true, false, false, false)).gesture == HandGesture::kVictory,
	      "index+middle -> Victory");
	check(classify(make_hand(true, false, false, true, true)).gesture == HandGesture::kILoveYou,
	      "thumb+index+pinky -> ILoveYou");
	check(classify(make_hand(false, false, false, false, true, -0.05f)).gesture == HandGesture::kThumbUp,
	      "thumb extended, tip up -> Thumb_Up");
	check(classify(make_hand(false, false, false, false, true, 0.05f)).gesture == HandGesture::kThumbDown,
	      "thumb extended, tip down -> Thumb_Down");

	// Unmeasured landmarks must not fabricate a gesture.
	{
		auto p = make_hand(true, true, true, true, true);
		std::array<bool, 21> valid{};
		valid.fill(false);
		check(xrt::tracking::hand::mercury::classify_gesture(p, valid).gesture == HandGesture::kNone,
		      "no measured landmarks -> None");
	}

	// Stabilizer mirror of hand-pointer tests: majority + trailing run + coasting.
	{
		GestureStabilizer st;
		const GestureResult open = classify(make_hand(true, true, true, true, true));
		const GestureResult fist = classify(make_hand(false, false, false, false, false));
		const std::int64_t frame_ns = 66'666'667; // 15 Hz bright frames
		std::int64_t ts = 0;
		st.update(open, ts += frame_ns);
		st.update(open, ts += frame_ns);
		auto d = st.update(open, ts += frame_ns);
		check(d.gesture == HandGesture::kOpenPalm && d.changed, "3 x Open_Palm confirms Open_Palm");
		// A single fist frame does not switch.
		d = st.update(fist, ts += frame_ns);
		check(d.gesture == HandGesture::kOpenPalm, "single fist frame keeps Open_Palm");
		// Missing frames within 450 ms coast.
		d = st.update_missing(ts += 100'000'000);
		check(d.gesture == HandGesture::kOpenPalm && d.coasting, "missing frame coasts for 450 ms");
		// Past 450 ms the gesture is dropped.
		d = st.update_missing(ts += 500'000'000);
		check(d.gesture == HandGesture::kNone, "missing > 450 ms drops gesture");
	}

	if (failures == 0) {
		std::printf("hg_gesture_test: all checks passed\n");
		return 0;
	}
	std::printf("hg_gesture_test: %d failure(s)\n", failures);
	return 1;
}
