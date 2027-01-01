// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <stdbool.h>

struct xrt_device;

/* True when Cv10HandTrackingService is actively tracking. */
bool
cv10_hand_requested(void);

/* Bare-hand virtual CF20 device driven by Cv10HandTrackingService. */
struct xrt_device *
cv10_hand_device_create(struct xrt_device *head);
