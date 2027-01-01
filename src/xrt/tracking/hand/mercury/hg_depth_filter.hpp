// Copyright 2026, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Depth (z) axis One Euro filter for Mercury output joints.
 * @ingroup tracking
 */

#pragma once

#include <cmath>
#include <cstdint>

namespace xrt::tracking::hand::mercury {

/*!
 * Scalar One Euro filter for one joint's depth (optical axis, z) coordinate.
 *
 * Gate 1 tuning on the 12-clip L3 suite (hand-pointer docs/l3-gate1-tune.md)
 * found aim jitter is dominated by depth noise: on clip 02 at 52 cm the 3D aim
 * RMS was 0.431 deg while the x/y-only aim was 0.105 deg. Smoothing only z with
 * a slow cutoff (0.15 Hz against 1.0 Hz for x/y) brings group A static aim RMS
 * to 0.140-0.229 deg while costing only 1.18x motion deviation.
 *
 * Same recurrence as hand_pointer::OneEuroFilter3's depth axis: the derivative
 * is filtered exponentially at `derivative_cutoff_hz`; the output cutoff is
 * `min_cutoff_hz + beta * |derivative|`.
 */
class DepthOneEuroFilter
{
public:
	DepthOneEuroFilter(double beta = 0.05, double derivative_cutoff_hz = 1.0)
	    : beta_(beta), derivative_cutoff_hz_(derivative_cutoff_hz)
	{}

	void
	reset()
	{
		initialized_ = false;
		previous_timestamp_ns_ = 0;
		previous_value_ = 0.0;
		previous_derivative_ = 0.0;
	}

	/*!
	 * Filter one depth sample.
	 *
	 * @param sample          Depth in metres (Monado: negative z is forward).
	 * @param timestamp_ns    Capture timestamp in nanoseconds.
	 * @param min_cutoff_hz   Base cutoff in Hz (0.15 by default; tuneable).
	 */
	double
	filter(double sample, int64_t timestamp_ns, double min_cutoff_hz)
	{
		if (!initialized_) {
			initialized_ = true;
			previous_timestamp_ns_ = timestamp_ns;
			previous_value_ = sample;
			previous_derivative_ = 0.0;
			return sample;
		}
		if (timestamp_ns <= previous_timestamp_ns_) {
			return previous_value_;
		}

		const double dt = static_cast<double>(timestamp_ns - previous_timestamp_ns_) / 1e9;
		const double raw_derivative = (sample - previous_value_) / dt;
		const double derivative_alpha = smoothing_factor(dt, derivative_cutoff_hz_);
		previous_derivative_ =
		    derivative_alpha * raw_derivative + (1.0 - derivative_alpha) * previous_derivative_;

		const double cutoff = min_cutoff_hz + beta_ * std::abs(previous_derivative_);
		const double alpha = smoothing_factor(dt, cutoff);
		previous_value_ = alpha * sample + (1.0 - alpha) * previous_value_;
		previous_timestamp_ns_ = timestamp_ns;
		return previous_value_;
	}

private:
	static double
	smoothing_factor(double dt_seconds, double cutoff_hz)
	{
		constexpr double kTwoPi = 6.28318530717958647692;
		const double tau = 1.0 / (kTwoPi * cutoff_hz);
		return 1.0 / (1.0 + tau / dt_seconds);
	}

	double beta_;
	double derivative_cutoff_hz_;
	bool initialized_ = false;
	int64_t previous_timestamp_ns_ = 0;
	double previous_value_ = 0.0;
	double previous_derivative_ = 0.0;
};

} // namespace xrt::tracking::hand::mercury
