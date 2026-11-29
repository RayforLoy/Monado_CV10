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
	const auto last = sample_yaw(1.0f);
	CHECK(cv10_cf20_pose_filter_get(&filter, history, time + 10 * U_TIME_1MS_IN_NS, &pose));
	CHECK(pose.angular_velocity.y == Catch::Approx(1.0f).margin(0.001f));
	CHECK(pose.pose.orientation.y == Catch::Approx(last.pose.orientation.y).margin(0.00001f));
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

TEST_CASE("CF20 interpolation, filtering and prediction can be switched independently", "[cv10]")
{
	const unsigned options = GENERATE(0u, static_cast<unsigned>(CV10_CF20_INTERPOLATE),
	                                  static_cast<unsigned>(CV10_CF20_KALMAN), processing);
	const bool predict = GENERATE(false, true);
	const unsigned mode = options | (predict ? static_cast<unsigned>(CV10_CF20_PREDICT) : 0u);
	const int64_t start = U_TIME_1S_IN_NS;
	const int64_t packet = 10 * U_TIME_1MS_IN_NS;
	const auto first = sample_yaw(0);
	const auto moved = sample_yaw(0.2f);
	const auto second = sample_yaw(0.4f);
	m_relation_history *history = nullptr;
	m_relation_history_create(&history);
	cv10_cf20_pose_filter filter{};
	unsigned written = cv10_cf20_pose_filter_push(&filter, history, &first, start, mode);
	written += cv10_cf20_pose_filter_push(&filter, history, &moved, start + packet, mode);
	written += cv10_cf20_pose_filter_push(&filter, history, &second, start + 2 * packet, mode);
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
	const float measured_y = pose.pose.orientation.y;
	CHECK(cv10_cf20_pose_filter_get(&filter, history, start + 3 * packet, &pose));
	if (predict) {
		CHECK(pose.pose.orientation.y > measured_y + 0.001f);
	} else {
		CHECK(pose.pose.orientation.y == measured_y);
	}
	CHECK(cv10_cf20_pose_filter_get(&filter, history, start + 4 * U_TIME_1MS_IN_NS, &pose));
	if (interp) {
		CHECK(pose.pose.orientation.y > 0);
	} else {
		CHECK(pose.pose.orientation.y == 0);
	}
	// Only changing the prediction switch preserves measured history.
	cv10_cf20_pose_filter_push(&filter, history, &moved, start + 3 * packet, mode ^ CV10_CF20_PREDICT);
	CHECK(m_relation_history_get_size(history) > (interp ? 7 : 3));
	CHECK(filter.options == (mode ^ CV10_CF20_PREDICT));
	// Changing interpolation or filtering must discard previous smoothing state.
	cv10_cf20_pose_filter_push(&filter, history, &moved, start + 4 * packet, mode ^ processing);
	CHECK(m_relation_history_get_size(history) == 1);
	CHECK(filter.measured.pose.orientation.y == moved.pose.orientation.y);
	CHECK(filter.measured.angular_velocity.y == 0);
	m_relation_history_destroy(&history);
}

TEST_CASE("CF20 buffering advances interpolated poses across a repeated BLE report", "[cv10]")
{
	const unsigned options = CV10_CF20_INTERPOLATE | CV10_CF20_BUFFER;
	const int64_t first_ns = U_TIME_1S_IN_NS;
	const int64_t latest_ns = first_ns + 30 * U_TIME_1MS_IN_NS;
	const int64_t first_display_ns = first_ns + 45 * U_TIME_1MS_IN_NS;
	const int64_t second_display_ns = first_display_ns + U_TIME_1S_IN_NS / 90;
	m_relation_history *history = nullptr;
	m_relation_history_create(&history);
	cv10_cf20_pose_filter filter{};
	for (int i = 0; i <= 3; i++) {
		const auto sample = sample_yaw(0.2f * i);
		cv10_cf20_pose_filter_push(&filter, history, &sample, first_ns + i * 10 * U_TIME_1MS_IN_NS, options);
	}

	CHECK(cv10_cf20_pose_query_time(CV10_CF20_INTERPOLATE, first_display_ns, latest_ns) == latest_ns);
	CHECK(cv10_cf20_pose_query_time(CV10_CF20_INTERPOLATE, second_display_ns, latest_ns) == latest_ns);
	const auto first_query = cv10_cf20_pose_query_time(options, first_display_ns, latest_ns);
	const auto second_query = cv10_cf20_pose_query_time(options, second_display_ns, latest_ns);
	CHECK(first_query == first_display_ns - 41032000);
	CHECK(second_query - first_query == second_display_ns - first_display_ns);
	xrt_space_relation first{};
	xrt_space_relation second{};
	REQUIRE(cv10_cf20_pose_filter_get(&filter, history, first_query, &first));
	REQUIRE(cv10_cf20_pose_filter_get(&filter, history, second_query, &second));
	CHECK(second.pose.orientation.y > first.pose.orientation.y);
	CHECK(second.pose.orientation.y < filter.measured.pose.orientation.y);
	CHECK(cv10_cf20_pose_query_time(options, latest_ns + 60 * U_TIME_1MS_IN_NS, latest_ns) == latest_ns);
	CHECK(cv10_cf20_pose_query_time(options | CV10_CF20_PREDICT, first_display_ns, latest_ns) == latest_ns);
	CHECK(cv10_cf20_pose_query_time(CV10_CF20_BUFFER, first_display_ns, latest_ns) == latest_ns);

	const auto next = sample_yaw(0.8f);
	cv10_cf20_pose_filter_push(&filter, history, &next, latest_ns + 10 * U_TIME_1MS_IN_NS, CV10_CF20_INTERPOLATE);
	CHECK(m_relation_history_get_size(history) > 10);
	m_relation_history_destroy(&history);
}
