// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "math/m_api.h"
#include "math/m_predict.h"
#include "math/m_relation_history.h"
#include "math/m_vec3.h"
#include "util/u_time.h"

#define CV10_CF20_POSE_RATE_HZ 300
#define CV10_CF20_POSE_STEP_NS (U_TIME_1S_IN_NS / CV10_CF20_POSE_RATE_HZ)
#define CV10_CF20_POSE_RESET_GAP_NS (50 * U_TIME_1MS_IN_NS)
#define CV10_CF20_VELOCITY_WINDOW_NS (20 * U_TIME_1MS_IN_NS)
#define CV10_CF20_VELOCITY_SAMPLES 8
// Fold7 Hello XR: median report age at display time (29.921 ms) plus one 90 Hz frame.
#define CV10_CF20_BUFFERED_POSE_AGE_NS INT64_C(41032000)

// These bits are passed by Cv10ControllerReader through the JNI pose report.
enum cv10_cf20_pose_options
{
	CV10_CF20_INTERPOLATE = 1 << 0,
	CV10_CF20_KALMAN = 1 << 1,
	CV10_CF20_PREDICT = 1 << 2,
	CV10_CF20_BUFFER = 1 << 3,
};

static inline bool
cv10_cf20_pose_buffer_active(unsigned options)
{
	const unsigned required = CV10_CF20_INTERPOLATE | CV10_CF20_BUFFER;
	return (options & (required | CV10_CF20_PREDICT)) == required;
}

static inline int64_t
cv10_cf20_pose_query_time(unsigned options, int64_t display_ns, int64_t latest_ns)
{
	const int64_t target_ns =
	    cv10_cf20_pose_buffer_active(options) ? display_ns - CV10_CF20_BUFFERED_POSE_AGE_NS : display_ns;
	return target_ns > latest_ns ? latest_ns : target_ns;
}

struct cv10_cf20_velocity_sample
{
	struct xrt_quat orientation;
	int64_t timestamp_ns;
};

struct cv10_cf20_pose_filter
{
	struct xrt_space_relation measured;
	struct xrt_space_relation newest_grid_pose;
	int64_t measured_ns;
	int64_t newest_grid_ns;
	unsigned options;
	struct cv10_cf20_velocity_sample velocity_samples[CV10_CF20_VELOCITY_SAMPLES];
	unsigned velocity_next;
	// Orientation error and world-space angular velocity share this covariance across the three axes.
	float angle_variance;
	float angle_velocity_covariance;
	float velocity_variance;
};

static inline struct xrt_space_relation
cv10_cf20_interpolate_pose(const struct xrt_space_relation *from, const struct xrt_space_relation *to, float fraction)
{
	// The driver resets its history when the fixed position changes.
	struct xrt_space_relation out = *to;
	math_quat_slerp(&from->pose.orientation, &to->pose.orientation, fraction, &out.pose.orientation);
	out.angular_velocity = m_vec3_lerp(from->angular_velocity, to->angular_velocity, fraction);
	return out;
}

static inline void
cv10_cf20_raw_velocity(struct cv10_cf20_pose_filter *filter, struct xrt_space_relation *sample, int64_t timestamp_ns)
{
	// Use actual BLE samples across about two reports so a tightly spaced burst does
	// not turn one pose step into a large angular velocity.
	const struct xrt_vec3 stopped = {0, 0, 0};
	sample->angular_velocity = stopped;
	for (unsigned age = 1; age <= CV10_CF20_VELOCITY_SAMPLES; age++) {
		unsigned i = (filter->velocity_next + CV10_CF20_VELOCITY_SAMPLES - age) % CV10_CF20_VELOCITY_SAMPLES;
		const struct cv10_cf20_velocity_sample *previous = &filter->velocity_samples[i];
		const int64_t elapsed_ns = timestamp_ns - previous->timestamp_ns;
		if (previous->timestamp_ns == 0 || elapsed_ns > CV10_CF20_POSE_RESET_GAP_NS) break;
		if (elapsed_ns >= CV10_CF20_VELOCITY_WINDOW_NS) {
			struct xrt_quat q = sample->pose.orientation;
			if (math_quat_dot(&previous->orientation, &q) < 0.0f) {
				const struct xrt_quat opposite = {-q.x, -q.y, -q.z, -q.w};
				q = opposite;
			}
			math_quat_finite_difference(&previous->orientation, &q, (float)elapsed_ns * 1e-9f,
			                            &sample->angular_velocity);
			break;
		}
	}
	const struct cv10_cf20_velocity_sample current = {sample->pose.orientation, timestamp_ns};
	filter->velocity_samples[filter->velocity_next] = current;
	filter->velocity_next = (filter->velocity_next + 1) % CV10_CF20_VELOCITY_SAMPLES;
}

static inline void
cv10_cf20_kalman_update(struct cv10_cf20_pose_filter *filter, struct xrt_space_relation *sample, float dt)
{
	// Constant angular velocity with white angular acceleration. Covariances are in units
	// of the orientation measurement variance (R = 1). Only actual BLE reports update the filter.
	const float acceleration_noise = 200000.0f;
	const float angle_prior = filter->angle_variance +
	                          dt * (2.0f * filter->angle_velocity_covariance +
	                                dt * (filter->velocity_variance + acceleration_noise * dt / 3.0f));
	const float cross_prior = filter->angle_velocity_covariance +
	                          dt * (filter->velocity_variance + acceleration_noise * dt / 2.0f);
	const float velocity_prior = filter->velocity_variance + acceleration_noise * dt;
	const float angle_gain = angle_prior / (1.0f + angle_prior);
	const float velocity_gain = cross_prior / (1.0f + angle_prior);
	filter->angle_variance = angle_gain;
	filter->angle_velocity_covariance = velocity_gain;
	filter->velocity_variance = velocity_prior - cross_prior * velocity_gain;

	struct xrt_space_relation predicted;
	m_predict_relation(&filter->measured, dt, &predicted);
	struct xrt_quat observed = sample->pose.orientation;
	if (math_quat_dot(&predicted.pose.orientation, &observed) < 0.0f) {
		const struct xrt_quat opposite = {-observed.x, -observed.y, -observed.z, -observed.w};
		observed = opposite;
	}
	struct xrt_vec3 innovation;
	math_quat_finite_difference(&predicted.pose.orientation, &observed, 1.0f, &innovation);
	const struct xrt_vec3 angle_correction = m_vec3_mul_scalar(innovation, angle_gain);
	struct xrt_quat correction;
	math_quat_exp_so3(&angle_correction, &correction);
	math_quat_rotate(&correction, &predicted.pose.orientation, &sample->pose.orientation);
	math_quat_normalize(&sample->pose.orientation);
	sample->angular_velocity = m_vec3_add(predicted.angular_velocity, m_vec3_mul_scalar(innovation, velocity_gain));
}

static inline unsigned
cv10_cf20_pose_filter_push(struct cv10_cf20_pose_filter *filter,
                          struct m_relation_history *history,
                          const struct xrt_space_relation *measurement,
                          int64_t timestamp_ns,
                          unsigned options)
{
	const int64_t elapsed_ns = timestamp_ns - filter->measured_ns;
	if (elapsed_ns <= 0) return 0;

	struct xrt_space_relation corrected = *measurement;
	corrected.relation_flags = (enum xrt_space_relation_flags)(corrected.relation_flags |
	                                                           XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT);
	const bool interpolate = (options & CV10_CF20_INTERPOLATE) != 0;
	const unsigned history_options = CV10_CF20_INTERPOLATE | CV10_CF20_KALMAN;
	if (filter->measured_ns == 0 || elapsed_ns > CV10_CF20_POSE_RESET_GAP_NS ||
	    ((filter->options ^ options) & history_options) != 0) {
		const struct xrt_vec3 stopped = {0, 0, 0};
		corrected.angular_velocity = stopped;
		const struct cv10_cf20_pose_filter initial = {
		    .measured = corrected,
		    .newest_grid_pose = corrected,
		    .measured_ns = timestamp_ns,
		    .newest_grid_ns = timestamp_ns,
		    .options = options,
		    .velocity_samples = {{corrected.pose.orientation, timestamp_ns}},
		    .velocity_next = 1,
		    .angle_variance = 1.0f,
		    .velocity_variance = 2500.0f,
		};
		*filter = initial;
		m_relation_history_clear(history);
		m_relation_history_push(history, &corrected, timestamp_ns);
		return interpolate ? 1 : 0;
	}

	if ((options & CV10_CF20_KALMAN) != 0) {
		cv10_cf20_kalman_update(filter, &corrected, (float)elapsed_ns * 1e-9f);
	} else {
		cv10_cf20_raw_velocity(filter, &corrected, timestamp_ns);
	}

	unsigned added = 0;
	if (interpolate) {
		for (int64_t ns = filter->newest_grid_ns + CV10_CF20_POSE_STEP_NS; ns <= timestamp_ns;
		     ns += CV10_CF20_POSE_STEP_NS) {
			const float fraction = (float)(ns - filter->measured_ns) / (float)elapsed_ns;
			filter->newest_grid_pose = cv10_cf20_interpolate_pose(&filter->measured, &corrected, fraction);
			filter->newest_grid_ns = ns;
			m_relation_history_push(history, &filter->newest_grid_pose, ns);
			++added;
		}
	} else {
		m_relation_history_push(history, &corrected, timestamp_ns);
	}
	filter->measured = corrected;
	filter->measured_ns = timestamp_ns;
	filter->options = options;
	return added;
}

static inline bool
cv10_cf20_pose_filter_get(const struct cv10_cf20_pose_filter *filter,
                         const struct m_relation_history *history,
                         int64_t timestamp_ns,
                         struct xrt_space_relation *out)
{
	if (filter->measured_ns == 0) {
		return false;
	}
	if (timestamp_ns >= filter->measured_ns) {
		// Huawei's physical controller path returns the latest report when polled.
		// Only the opt-in Monado predictor advances beyond the latest report.
		*out = filter->measured;
		if (timestamp_ns > filter->measured_ns && (filter->options & CV10_CF20_PREDICT) != 0) {
			m_predict_relation(&filter->measured, (double)(timestamp_ns - filter->measured_ns) * 1e-9, out);
		}
		return true;
	}
	if ((filter->options & CV10_CF20_INTERPOLATE) == 0) {
		int64_t nearest_ns;
		return m_relation_history_get_nearest(history, timestamp_ns, INT64_MAX, &nearest_ns, out);
	}
	if (timestamp_ns > filter->newest_grid_ns) {
		const float fraction = (float)(timestamp_ns - filter->newest_grid_ns) /
		                       (float)(filter->measured_ns - filter->newest_grid_ns);
		*out = cv10_cf20_interpolate_pose(&filter->newest_grid_pose, &filter->measured, fraction);
		return true;
	}
	return m_relation_history_get(history, timestamp_ns, out) != M_RELATION_HISTORY_RESULT_INVALID;
}
