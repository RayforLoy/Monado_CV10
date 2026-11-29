// SPDX-License-Identifier: GPL-3.0-or-later
#include "catch_amalgamated.hpp"
#include "android/cv10_cf20_pose_filter.h"

static xrt_space_relation
sample_yaw(float angle)
{
	xrt_space_relation sample{};
	const xrt_vec3 up{0, 1, 0};
	math_quat_from_angle_vector(angle, &up, &sample.pose.orientation);
	sample.relation_flags = static_cast<xrt_space_relation_flags>(XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
	                                                             XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT);
	return sample;
}

static constexpr unsigned processing = CV10_CF20_INTERPOLATE | CV10_CF20_KALMAN;

TEST_CASE("CF20 interpolates irregular packets onto a 300 Hz timeline", "[cv10]")
{
	m_relation_history *history = nullptr;
	m_relation_history_create(&history);
	cv10_cf20_pose_filter filter{};
	const int64_t start = U_TIME_1S_IN_NS;
	const auto first = sample_yaw(0);
	unsigned count = cv10_cf20_pose_filter_push(&filter, history, &first, start, processing);

	// 100 measurements/s arrive in pairs at 7.5 and 12.5 ms intervals.
	int64_t time = start;
	for (int i = 0; i < 100; ++i) {
		time += i % 2 ? 12500000 : 7500000;
		auto sample = sample_yaw((float)(time - start) * 1e-9f);
		count += cv10_cf20_pose_filter_push(&filter, history, &sample, time, processing);
	}
	CHECK(count == 301);
	CHECK(m_relation_history_get_size(history) == count);
	CHECK(filter.newest_grid_ns == start + 300 * CV10_CF20_POSE_STEP_NS);
	CHECK(filter.measured_ns == time);

	xrt_space_relation pose{};
	CHECK(m_relation_history_get_exact(history, start + CV10_CF20_POSE_STEP_NS, &pose));
	CHECK(pose.pose.orientation.y > 0);
	CHECK(cv10_cf20_pose_filter_get(&filter, history, time + 10 * U_TIME_1MS_IN_NS, &pose));
	CHECK(pose.angular_velocity.y == Catch::Approx(1.0f).margin(0.001f));
	const auto expected = sample_yaw(1.01f);
	CHECK(math_quat_dot(&expected.pose.orientation, &pose.pose.orientation) > 0.99999f);
	m_relation_history_destroy(&history);
}

TEST_CASE("CF20 pose filter handles quaternion signs and restarts across a gap", "[cv10]")
{
	m_relation_history *history = nullptr;
	m_relation_history_create(&history);
	cv10_cf20_pose_filter filter{};
	const int64_t start = U_TIME_1S_IN_NS;
	const auto first = sample_yaw(0);
	CHECK(cv10_cf20_pose_filter_push(&filter, history, &first, start, processing) == 1);
	auto same = first;
	same.pose.orientation.w = -1;
	CHECK(cv10_cf20_pose_filter_push(&filter, history, &same, start + 10 * U_TIME_1MS_IN_NS, processing) == 3);
	CHECK(cv10_cf20_pose_filter_push(&filter, history, &same, start + 10 * U_TIME_1MS_IN_NS, processing) == 0);
	CHECK(filter.measured.pose.orientation.w == Catch::Approx(1.0f));
	CHECK(filter.measured.angular_velocity.y == Catch::Approx(0.0f));

	const auto after_gap = sample_yaw(0.8f);
	CHECK(cv10_cf20_pose_filter_push(&filter, history, &after_gap, start + 80 * U_TIME_1MS_IN_NS, processing) == 1);
	CHECK(m_relation_history_get_size(history) == 1);
	CHECK(filter.measured.pose.orientation.y == after_gap.pose.orientation.y);
	CHECK(filter.measured.angular_velocity.y == Catch::Approx(0.0f));
	m_relation_history_destroy(&history);
}

TEST_CASE("CF20 interpolation and filtering can be switched independently", "[cv10]")
{
	const unsigned options = GENERATE(0u, static_cast<unsigned>(CV10_CF20_INTERPOLATE),
	                                  static_cast<unsigned>(CV10_CF20_KALMAN), processing);
	const int64_t start = U_TIME_1S_IN_NS;
	const int64_t packet = 10 * U_TIME_1MS_IN_NS;
	const auto first = sample_yaw(0);
	const auto moved = sample_yaw(0.2f);
	const auto second = sample_yaw(0.4f);
	m_relation_history *history = nullptr;
	m_relation_history_create(&history);
	cv10_cf20_pose_filter filter{};
	unsigned written = cv10_cf20_pose_filter_push(&filter, history, &first, start, options);
	written += cv10_cf20_pose_filter_push(&filter, history, &moved, start + packet, options);
	written += cv10_cf20_pose_filter_push(&filter, history, &second, start + 2 * packet, options);
	const bool interp = (options & CV10_CF20_INTERPOLATE) != 0;
	const bool kalman = (options & CV10_CF20_KALMAN) != 0;
	CHECK(written == (interp ? 7 : 0));
	CHECK(m_relation_history_get_size(history) == (interp ? 7 : 3));
	xrt_space_relation pose{};
	CHECK(cv10_cf20_pose_filter_get(&filter, history, start + 2 * packet, &pose));
	if (kalman) {
		CHECK(pose.pose.orientation.y < second.pose.orientation.y - 0.001f);
	} else {
		CHECK(pose.pose.orientation.y == second.pose.orientation.y);
		CHECK(pose.angular_velocity.y == Catch::Approx(20.0f).margin(0.15f));
	}
	CHECK(cv10_cf20_pose_filter_get(&filter, history, start + 4 * U_TIME_1MS_IN_NS, &pose));
	if (interp) {
		CHECK(pose.pose.orientation.y > 0);
	} else {
		CHECK(pose.pose.orientation.y == 0);
	}
	// A mode change must not reuse an old filtered pose, grid point, or velocity.
	cv10_cf20_pose_filter_push(&filter, history, &moved, start + 3 * packet, options ^ processing);
	CHECK(m_relation_history_get_size(history) == 1);
	CHECK(filter.measured.pose.orientation.y == moved.pose.orientation.y);
	CHECK(filter.measured.angular_velocity.y == 0);
	m_relation_history_destroy(&history);
}
