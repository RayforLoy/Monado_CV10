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

	// Register both kit slots even when the connected kit's controllers are
	// asleep; the Java tracker reports their data as it arrives. The kit
	// devices always coexist with the CF20/phone devices below: the role
	// assignment (cv10_install_controller_roles) decides per hand which
	// device serves it, so a connected 6DoF kit must not lock the user out
	// of picking CF20 or the phone in the main menu.
	if (cv10_kit_connected()) {
		struct xrt_device *left = cv10_kit_controller_create(out_xdevs[0], false);
		struct xrt_device *right = cv10_kit_controller_create(out_xdevs[0], true);
		if (left) out_xdevs[count++] = left;
		if (right) out_xdevs[count++] = right;
		if (!left && !right) {
			U_LOG_W("CV10 kit controllers unavailable, continuing with phone + CF20.");
		}
	}

	// 3DoF CF20 + phone, also created alongside a connected kit.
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
