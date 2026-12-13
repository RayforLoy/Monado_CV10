// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Interface to Android sensors prober code.
 * @author Lubosz Sarnecki <lubosz.sarnecki@collabora.com>
 * @ingroup drv_android
 */

#include <stdio.h>
#include <stdlib.h>
#include <wchar.h>

#include "xrt/xrt_prober.h"

#include "util/u_misc.h"
#include "util/u_debug.h"
#include "util/u_logging.h"

#include "android_prober.h"
#include "cv10_controller.h"
#include "cv10_device.h"



/*
 *
 * Defines & structs.
 *
 */

/*!
 * Android prober struct.
 *
 * @ingroup drv_android
 * @implements xrt_auto_prober
 */
struct android_prober
{
	struct xrt_auto_prober base;
};


/*
 *
 * Static functions.
 *
 */

//! @private @memberof android_prober
static inline struct android_prober *
android_prober(struct xrt_auto_prober *p)
{
	return (struct android_prober *)p;
}

//! @public @memberof android_prober
static void
android_prober_destroy(struct xrt_auto_prober *p)
{
	struct android_prober *pandroid = android_prober(p);
	free(pandroid);
}

//! @public @memberof android_prober
static int
android_prober_autoprobe(struct xrt_auto_prober *xap,
                         cJSON *attached_data,
                         bool no_hmds,
                         struct xrt_prober *xp,
                         struct xrt_device **out_xdevs)
{
	if (no_hmds) return 0;
	out_xdevs[0] = cv10_device_create();
	if (out_xdevs[0] == NULL) return 0;
	int count = 1;
    struct xrt_device *pad = cv10_gamepad_create(out_xdevs[0]);
    if (pad) out_xdevs[count++] = pad;

	// The head already probed kit capability; pass that result to the Java config,
	// which combines it with the user's saved mode and applies the auto-fallback.
	// Keeping the decision in Java lets the no-device self-test exercise the exact
	// same function the prober uses.
	bool kit_capable = out_xdevs[0]->supported.position_tracking;
	int layout = cv10_controller_layout(kit_capable);
	struct xrt_tracking_origin *origin = out_xdevs[0]->tracking_origin;
	U_LOG_I("CV10 controller layout: %d (kitCapable=%d)", layout, kit_capable ? 1 : 0);

	if (layout == CV10_LAYOUT_KIT_PAIR || layout == CV10_LAYOUT_KIT_ONE_PHONE) {
		struct xrt_device *right = cv10_kit_controller_create(origin, true);
		if (layout == CV10_LAYOUT_KIT_PAIR) {
			struct xrt_device *left = cv10_kit_controller_create(origin, false);
			if (left) out_xdevs[count++] = left;
			if (left || right) {
				if (right) out_xdevs[count++] = right;
				return count;
			}
		} else if (right) {
			// Right kit hand + left phone. Phone keeps its full button set via
			// the companion buttons device, as in the 3DoF path.
			out_xdevs[count++] = right;
			struct xrt_device *phone = cv10_controller_create(out_xdevs[0], true);
			if (phone) {
				out_xdevs[count++] = phone;
				struct xrt_device *buttons = cv10_phone_buttons_create(out_xdevs[0]);
				if (buttons) out_xdevs[count++] = buttons;
			}
			return count;
		}
		// A kit layout was requested but no kit hand could be created: fall
		// through to the phone + CF20 combination so the user still has hands.
		U_LOG_W("CV10 kit controllers unavailable, falling back to phone + CF20.");
	}

	// CV10_LAYOUT_PHONE_CF20 (and every failed kit fallback): 3DoF phone + CF20.
	struct xrt_device *cf20 = cv10_controller_create(out_xdevs[0], false);
	struct xrt_device *phone = cv10_controller_create(out_xdevs[0], true);
	if (cf20) out_xdevs[count++] = cf20;
	if (phone) {
		out_xdevs[count++] = phone;
		struct xrt_device *buttons = cv10_phone_buttons_create(out_xdevs[0]);
		if (buttons) out_xdevs[count++] = buttons;
	}
	return count;
}


/*
 *
 * Exported functions.
 *
 */

struct xrt_auto_prober *
android_create_auto_prober(void)
{
	struct android_prober *p = U_TYPED_CALLOC(struct android_prober);
	p->base.name = "Android";
	p->base.destroy = android_prober_destroy;
	p->base.lelo_dallas_autoprobe = android_prober_autoprobe;

	return &p->base;
}
