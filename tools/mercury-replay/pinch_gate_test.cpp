// Standalone tests for hg_pinch.hpp (PinchGate incl. optional side-view gate).
// Built as mercury-pinch-test by tools/mercury-replay/CMakeLists.txt.
#include <cmath>
#include <cstdio>

#include "hg_pinch.hpp"

using xrt::tracking::hand::mercury::PinchGate;
using xrt::tracking::hand::mercury::PinchGateConfig;
using xrt::tracking::hand::mercury::PinchSample;

static int failures = 0;

static void
check(bool condition, const char *message)
{
	if (!condition) {
		std::fprintf(stderr, "FAIL: %s\n", message);
		++failures;
	}
}

// Build a sample with palm length 0.1 m, image gap = gap2, 3D gap = gap3.
// index_tip is placed 0.18 m from the wrist (ext = 2.25 with palm_width 0.08).
// normal_mode: 0 = degenerate (zero normal), 1 = front-facing (|nz| = 1),
//              2 = edge-on / side (|nz| = 0).
static PinchSample
make_sample(float gap2, float gap3, int normal_mode, float index_distance = 0.18f, int frame = 0)
{
	PinchSample s;
	s.valid = true;
	s.timestamp_ns = static_cast<int64_t>(frame) * 66666667LL;
	s.wrist[0] = 0.0f;
	s.wrist[1] = 0.0f;
	s.wrist[2] = 0.0f;
	s.middle_proximal[0] = 0.0f;
	s.middle_proximal[1] = 0.0f;
	s.middle_proximal[2] = -0.1f;
	s.palm_width = 0.08f;

	// Index tip at distance index_distance from the wrist along +x/+z.
	const float ix = index_distance * 0.857f; // 0.15 for 0.18
	const float iz = index_distance * 0.514f; // 0.09 for 0.18
	s.index_tip[0] = ix;
	s.index_tip[1] = 0.0f;
	s.index_tip[2] = iz;
	const float dz2 = gap3 * gap3 - gap2 * gap2;
	const float dz = dz2 > 0.0f ? std::sqrt(dz2) : 0.0f;
	s.thumb_tip[0] = ix - gap2;
	s.thumb_tip[1] = 0.0f;
	s.thumb_tip[2] = iz - dz;

	if (normal_mode == 1) {
		// Normal along z -> |nz| = 1 (palm facing camera).
		s.index_proximal[0] = 0.02f;
		s.index_proximal[1] = 0.03f;
		s.index_proximal[2] = -0.1f;
		s.little_proximal[0] = -0.02f;
		s.little_proximal[1] = 0.03f;
		s.little_proximal[2] = -0.1f;
	} else if (normal_mode == 2) {
		// Plane x = 0 -> normal along x -> |nz| = 0 (edge-on / side view).
		s.index_proximal[0] = 0.0f;
		s.index_proximal[1] = 0.03f;
		s.index_proximal[2] = -0.08f;
		s.little_proximal[0] = 0.0f;
		s.little_proximal[1] = 0.03f;
		s.little_proximal[2] = -0.12f;
	} else {
		// All palm points equal -> zero cross product -> must be treated as front.
		s.index_proximal[0] = s.middle_proximal[0];
		s.index_proximal[1] = s.middle_proximal[1];
		s.index_proximal[2] = s.middle_proximal[2];
		s.little_proximal[0] = s.middle_proximal[0];
		s.little_proximal[1] = s.middle_proximal[1];
		s.little_proximal[2] = s.middle_proximal[2];
	}
	return s;
}

struct FeedResult
{
	int presses = 0;
	int releases = 0;
	int first_press_index = -1;
};

static FeedResult
run_pattern(PinchGate &gate, float gap2, float gap3, int normal_mode, int frames, int frame_base = 0)
{
	FeedResult r;
	for (int i = 0; i < frames; i++) {
		const auto o = gate.update(make_sample(gap2, gap3, normal_mode, 0.18f, frame_base + i));
		if (o.pressed) {
			r.presses++;
			if (r.first_press_index < 0) {
				r.first_press_index = i;
			}
		}
		if (o.released) {
			r.releases++;
		}
	}
	return r;
}

static PinchGateConfig
side_config()
{
	PinchGateConfig c;
	c.enter_ratio_3d = 0.565;
	c.side_nz_threshold = 0.42;
	return c;
}

int
main()
{
	// Open hand: r2=0.85, r3=0.95 (gap 85/95 mm, palm 100 mm).
	// Loose pinch used by the side tests: r2=0.55, r3=0.65 (front gate rejects).
	const float open2 = 0.085f, open3 = 0.095f;
	const float loose2 = 0.055f, loose3 = 0.065f;

	// 1. Front pinch still works with the default config.
	{
		PinchGate gate;
		auto open = run_pattern(gate, open2, open3, 1, 5);
		auto close = run_pattern(gate, 0.040f, 0.050f, 1, 4, 5);
		check(open.presses == 0, "front: open frames must not press");
		check(close.presses == 1, "front: r2=0.40/r3=0.50 must press once");
		check(gate.pinched(), "front: gate must stay pinched");
	}

	// 2. Front gate rejects the loose side ratios even if the palm is side-on (default off).
	{
		PinchGate gate;
		run_pattern(gate, open2, open3, 2, 5);
		auto close = run_pattern(gate, loose2, loose3, 2, 6, 5);
		check(close.presses == 0, "default config: side ratios must not press (gate disabled)");
	}

	// 3. With side mode enabled, edge-on palm uses side ratios and presses.
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 2, 5);
		auto close = run_pattern(gate, loose2, loose3, 2, 4, 5);
		check(close.presses == 1, "side enabled: edge-on loose ratios must press once");
		check(gate.pinched(), "side enabled: gate must be pinched");
	}

	// 4. With side mode enabled, front-facing palm still uses the strict front ratios.
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 1, 5);
		auto close = run_pattern(gate, loose2, loose3, 1, 6, 5);
		check(close.presses == 0, "side enabled: front-facing loose ratios must not press");
	}

	// 5. Degenerate palm points must be treated as front (no NaN, no side gate).
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 0, 5);
		auto close = run_pattern(gate, loose2, loose3, 0, 6, 5);
		check(close.presses == 0, "side enabled: degenerate palm normal must not enable side mode");
	}

	// 6. Index-extension gate still applies in side mode.
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 2, 5);
		FeedResult close;
		for (int i = 0; i < 6; i++) {
			// index 0.02 m from wrist -> extension 0.02/0.08 = 0.25 <= 1.9
			const auto o = gate.update(make_sample(loose2, loose3, 2, 0.02f, 5 + i));
			close.presses += o.pressed ? 1 : 0;
		}
		check(close.presses == 0, "side enabled: folded-index gate must still reject");
	}

	// 7. Side-mode hysteresis: release needs r2 > 0.64 for two frames; r2=0.62 holds.
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 2, 5);
		auto close = run_pattern(gate, loose2, loose3, 2, 4, 5);
		check(close.presses == 1, "side hysteresis: setup press");
		// r2=0.62, r3=0.72 is below side release (0.64/0.90): must stay pinched.
		auto hold = run_pattern(gate, 0.062f, 0.072f, 2, 4, 9);
		check(hold.releases == 0 && gate.pinched(), "side hysteresis: r2=0.62 must hold the pinch");
		// r2=0.70, r3=0.85 crosses image release for two frames -> release once.
		auto rel = run_pattern(gate, 0.070f, 0.085f, 2, 4, 13);
		check(rel.releases == 1, "side hysteresis: r2=0.70 must release once");
		check(!gate.pinched(), "side hysteresis: gate must be open after release");
	}

	// 8. Invalid sample (missing hand) then recovery: no press while invalid.
	{
		PinchGate gate(side_config());
		run_pattern(gate, open2, open3, 2, 5);
		for (int i = 0; i < 4; i++) {
			PinchSample missing;
			missing.valid = false;
			missing.timestamp_ns = static_cast<int64_t>(5 + i) * 66666667LL;
			const auto o = gate.update(missing);
			check(!o.pressed, "missing frame must not press");
		}
		auto close = run_pattern(gate, loose2, loose3, 2, 4, 20);
		check(close.presses == 1, "side enabled: recovery after gap should still press");
	}

	if (failures == 0) {
		std::printf("mercury-pinch-test: all checks passed\n");
		return 0;
	}
	std::fprintf(stderr, "mercury-pinch-test: %d failure(s)\n", failures);
	return 1;
}
