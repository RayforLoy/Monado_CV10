// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdbool.h>

struct xrt_device;
struct xrt_tracking_origin;

struct xrt_device *
cv10_controller_create(struct xrt_device *head, bool phone);

/* Pinned per-hand creation used when the user selected explicit left/right devices. */
struct xrt_device *
cv10_phone_controller_create(struct xrt_device *head, bool right);

struct xrt_device *
cv10_cf20_controller_create(struct xrt_device *head, bool right);

struct xrt_device *
cv10_phone_buttons_create(struct xrt_device *head);

struct xrt_system_devices;
void
cv10_install_controller_roles(struct xrt_system_devices *xsysd);

struct xrt_device *
cv10_kit_controller_create(struct xrt_tracking_origin *origin, bool right);

struct xrt_device *
cv10_gamepad_create(struct xrt_device *head);
