// SPDX-License-Identifier: GPL-3.0-or-later
#include "catch_amalgamated.hpp"
#include "math/m_api.h"
extern "C" {
#include "android/cv10_pose_models.h"
}

TEST_CASE("CV10 orientation-only wrists move on either shoulder", "[cv10]")
{
	xrt_space_relation head{};
	head.pose.orientation.w = 1;
	head.pose.position.y = 1.5f;
	head.relation_flags = static_cast<xrt_space_relation_flags>(
	    XRT_SPACE_RELATION_POSITION_VALID_BIT | XRT_SPACE_RELATION_ORIENTATION_VALID_BIT);
	const xrt_vec3 x = {1, 0, 0};
	for (bool right : {false, true}) {
		cv10_arm_model arm{};
		xrt_space_relation hand{};
		hand.pose.orientation.w = 1;
		cv10_arm_model_apply(&arm, 1000000000, &head, right, &hand);
		auto neutral = hand.pose.position;
		CHECK((right ? neutral.x : -neutral.x) > 0.20f);
		math_quat_from_angle_vector(0.65f, &x, &hand.pose.orientation);
		cv10_arm_model_apply(&arm, 1100000000, &head, right, &hand);
		CHECK(hand.pose.position.y > neutral.y + 0.1f);
		CHECK((hand.relation_flags & XRT_SPACE_RELATION_POSITION_VALID_BIT) != 0);
		CHECK((hand.relation_flags & XRT_SPACE_RELATION_POSITION_TRACKED_BIT) == 0);
	}
}

TEST_CASE("CV10 phone and CF20 wrists use the same physical pitch", "[cv10]")
{
	xrt_space_relation head{};
	head.pose.position.y = 1.5f;
	const xrt_vec3 x = {1, 0, 0};
	math_quat_from_angle_vector(-0.2617994f, &x, &head.pose.orientation);
	head.relation_flags = static_cast<xrt_space_relation_flags>(
	    XRT_SPACE_RELATION_POSITION_VALID_BIT | XRT_SPACE_RELATION_ORIENTATION_VALID_BIT);
	for (bool top_edge : {false, true}) {
		for (float pitch : {-0.2617994f, 0.0f, 0.2617994f}) {
			xrt_space_relation phone{}, cf20{};
			xrt_quat body;
			math_quat_from_angle_vector(pitch - (top_edge ? 1.5707963f : 0.0f), &x, &body);
			phone.pose.orientation = body;
			math_quat_from_angle_vector(pitch, &x, &cf20.pose.orientation);
			cv10_arm_model phone_arm{}, cf20_arm{};
			cv10_phone_arm_apply(&phone_arm, 1000000000, &head, false, top_edge, &phone);
			cv10_arm_model_apply(&cf20_arm, 1000000000, &head, true, &cf20);
			CHECK(phone.pose.position.x == Catch::Approx(-cf20.pose.position.x).margin(0.00001f));
			CHECK(phone.pose.position.y == Catch::Approx(cf20.pose.position.y).margin(0.00001f));
			CHECK(phone.pose.position.z == Catch::Approx(cf20.pose.position.z).margin(0.00001f));
			CHECK(phone.pose.orientation.x == body.x);
			CHECK(phone.pose.orientation.y == body.y);
			CHECK(phone.pose.orientation.z == body.z);
			CHECK(phone.pose.orientation.w == body.w);
		}
	}
}

TEST_CASE("CV10 aim pitch rotates the ray about a fixed emitter", "[cv10]")
{
	const xrt_vec3 forward = {0, 0, -1};
	xrt_space_relation aim{};
	aim.relation_flags = XRT_SPACE_RELATION_POSITION_VALID_BIT;
	xrt_vec3 direction;

	SECTION("CF20 uses its original emitter position with downward pitch")
	{
		const xrt_quat grip = {0, 0, 0, 1};
		aim.pose.orientation = grip;
		cv10_controller_aim_apply(&aim, &grip, false, -30.0f);

		CHECK(aim.pose.position.x == 0.0f);
		CHECK(aim.pose.position.y == Catch::Approx(0.020f));
		CHECK(aim.pose.position.z == Catch::Approx(-0.069f));
		math_quat_rotate_vec3(&aim.pose.orientation, &forward, &direction);
		CHECK(direction.y == Catch::Approx(-0.5f));
		CHECK(direction.z == Catch::Approx(-0.8660254f));
	}

	SECTION("Phone emitter follows the screen on a rolled phone")
	{
		const float half_sqrt_two = 0.70710678f;
		const xrt_quat grip = {0, 0, half_sqrt_two, half_sqrt_two};
		const xrt_quat forward_to_top = {half_sqrt_two, 0, 0, half_sqrt_two};
		math_quat_rotate(&grip, &forward_to_top, &aim.pose.orientation);
		const xrt_space_relation unshifted = aim;
		cv10_controller_aim_apply(&aim, &grip, true, 0.0f);
		CHECK(aim.pose.position.x == Catch::Approx(-0.064f));
		CHECK(aim.pose.position.y == Catch::Approx(0.0f).margin(0.00001f));
		CHECK(aim.pose.position.z == Catch::Approx(0.0045f));
		math_quat_rotate_vec3(&aim.pose.orientation, &forward, &direction);
		CHECK(direction.x == Catch::Approx(-1.0f));

		const xrt_vec3 origin = aim.pose.position;
		aim = unshifted;
		cv10_controller_aim_apply(&aim, &grip, true, 16.2f);
		CHECK(aim.pose.position.x == origin.x);
		CHECK(aim.pose.position.y == origin.y);
		CHECK(aim.pose.position.z == origin.z);
		math_quat_rotate_vec3(&aim.pose.orientation, &forward, &direction);
		CHECK(direction.x == Catch::Approx(-0.9602937f));
		CHECK(direction.z == Catch::Approx(0.2789911f));
	}
}
