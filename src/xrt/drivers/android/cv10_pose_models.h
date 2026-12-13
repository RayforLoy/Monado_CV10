// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "xrt/xrt_defines.h"

struct cv10_arm_model
{
	struct xrt_quat torso;
	struct xrt_quat previous_orientation;
	int64_t sample_ns;
};

#define CV10_DEFAULT_EYE_HEIGHT_M 1.50f

/** Translate the grip origin to the CF20 ray origin in local controller coordinates. */
void
cv10_cf20_apply_aim_offset(struct xrt_space_relation *hand);

/** Place the aim origin at the emitter and pitch the ray about its local +X axis. */
void
cv10_controller_aim_apply(struct xrt_space_relation *aim,
                          const struct xrt_quat *grip_orientation,
                          bool phone,
                          bool phone_aims_from_top_edge,
                          float pitch_degrees);

/** Huawei's neck pivot, with floor-relative eye height at the neutral orientation. */
void
cv10_head_model_apply(float eye_height, struct xrt_space_relation *head);

/**
 * Place the CF20 wrist using Huawei's orientation-only arm geometry.
 * Head and controller poses must be in the same tracking origin.
 */
void
cv10_arm_model_apply(struct cv10_arm_model *model,
                     int64_t sample_ns,
                     const struct xrt_space_relation *head,
                     bool right,
                     struct xrt_space_relation *hand);

/** Place the phone wrist using its physical pointing axis. When the phone
 * aims from its top edge, the returned grip orientation is rotated into the
 * aim/Touch grip frame (-Z along the phone's top edge) so grip-based models
 * sit upright instead of pitched 90 degrees forward. */
void
cv10_phone_arm_apply(struct cv10_arm_model *model,
                     int64_t sample_ns,
                     const struct xrt_space_relation *head,
                     bool right,
                     bool aims_from_top_edge,
                     struct xrt_space_relation *grip);
