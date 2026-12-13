// Copyright 2026, NVIDIA CORPORATION.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief Resolve suggested profiles for a device.
 * @ingroup oxr_main
 */

#include "util/u_misc.h"
#include "util/u_pretty_print.h"

#include "oxr_binding_registry.h"
#include "oxr_binding_profile.h"
#include "oxr_rebinding_profile.h"
#include "oxr_resolver_for_profiles.h"
#include "oxr_suggested_profile.h"

#include "../oxr_logger.h"


/*
 *
 * Helpers
 *
 */

static void
log_resolver_info(struct oxr_sink_logger *slog, const struct oxr_profile_resolver_info *info)
{
	if (info->profile == NULL) {
		return;
	}

	oxr_slog(slog, "\n\t\t\tSuggested profile: %s (%s)", info->profile->templ->path,
	         u_str_xrt_device_name(info->profile->templ->name));

	if (info->rebinding_profile != NULL) {
		oxr_slog(slog, "\n\t\t\tRe-binding profile: %s (%s)",
		         info->rebinding_profile->templ->target_profile_path,
		         u_str_xrt_device_name(info->rebinding_target_profile->device_name));
	}
}

static void
fill_binding_profiles(struct oxr_sink_logger *slog,
                      const struct oxr_binding_registry *registry,
                      const struct oxr_suggested_profile *profile,
                      const struct oxr_rebinding_profile *rebinding_profile,
                      struct oxr_profile_resolver_info *info)
{
	assert(profile != NULL);

	info->profile = profile;
	info->rebinding_profile = rebinding_profile;

	if (!oxr_binding_registry_find_profile(registry, info->profile->path, &info->binding_profile)) {
		oxr_slog(slog, "\n\t\tNo binding profile for suggested profile.");
		U_ZERO(info);
		return;
	}

	if (info->rebinding_profile == NULL) {
		return;
	}

	if (!oxr_binding_registry_find_profile(registry, info->rebinding_profile->target_profile_path,
	                                       &info->rebinding_target_profile)) {
		oxr_slog(slog, "\n\t\tNo target binding profile for rebinding.");
		U_ZERO(info);
		return;
	}
}

static bool
try_resolve_with_device_name(struct oxr_sink_logger *slog,
                             const struct oxr_binding_registry *registry,
                             const struct oxr_suggested_profile_array *suggested_profiles,
                             enum xrt_device_name target_device_name,
                             XrPath subaction_path,
                             enum xrt_device_name device_name,
                             struct oxr_profile_resolver_info *info)
{
	struct oxr_suggested_profile *profile = NULL;
	assert(target_device_name != XRT_DEVICE_INVALID);
	assert(target_device_name != device_name);
	assert(device_name != XRT_DEVICE_INVALID);

	// First can we try to find the profile by the requested device name?
	bool found = oxr_suggested_profile_array_find_by_device_name(suggested_profiles, registry, device_name,
	                                                             subaction_path, &profile);
	if (!found) {
		/*
		 * The app didn't suggest a profile for this device name, so there
		 * is no way we can honor the request to bind with that profile.
		 */
		return false;
	}

	// Look for a rebinding profile for the requested device name.
	const struct oxr_rebinding_profile *rebinding_profile = NULL;
	found = oxr_binding_registry_find_rebinding_from_source_for_device( //
	    registry,                                                       //
	    profile->path,                                                  //
	    target_device_name,                                             //
	    subaction_path,                                                 //
	    &rebinding_profile);                                            //
	if (found) {
		fill_binding_profiles( //
		    slog,              //
		    registry,          //
		    profile,           // oxr_suggested_profile
		    rebinding_profile, // oxr_rebinding_profile
		    info);             //
		log_resolver_info(slog, info);
		return true;
	}

	return false;
}

static bool
try_resolve_native_profile(struct oxr_sink_logger *slog,
                           const struct oxr_binding_registry *registry,
                           const struct oxr_suggested_profile_array *suggested_profiles,
                           enum xrt_device_name device_name,
                           XrPath subaction_path,
                           struct oxr_profile_resolver_info *info)
{
	struct oxr_suggested_profile *profile = NULL;
	if (!oxr_suggested_profile_array_find_by_device_name(suggested_profiles, registry, device_name, subaction_path,
	                                                     &profile)) {
		return false;
	}
	fill_binding_profiles(slog, registry, profile, NULL, info);
	log_resolver_info(slog, info);
	return true;
}

static bool
try_resolve_device_rebinding(struct oxr_sink_logger *slog,
                             const struct oxr_binding_registry *registry,
                             const struct oxr_suggested_profile_array *suggested_profiles,
                             enum xrt_device_name device_name,
                             XrPath subaction_path,
                             struct oxr_profile_resolver_info *info)
{
	struct oxr_suggested_profile *profile = NULL;
	const struct oxr_rebinding_profile *rebinding_profile = NULL;
	if (!oxr_suggested_profile_array_find_rebinding_for_device_name(suggested_profiles, registry, device_name,
	                                                                subaction_path, &profile, &rebinding_profile)) {
		return false;
	}
	fill_binding_profiles(slog, registry, profile, rebinding_profile, info);
	log_resolver_info(slog, info);
	return true;
}


/*
 *
 * Exported functions
 *
 */

void
oxr_resolver_populate_profile(struct oxr_logger *log,
                              struct oxr_sink_logger *slog,
                              const struct oxr_binding_registry *registry,
                              const struct oxr_suggested_profile_array *suggested_profiles,
                              const struct xrt_io_cache_device *dev,
                              XrPath subaction_path,
                              enum xrt_device_name override_device_name,
                              struct oxr_profile_resolver_info *info)
{
	assert(log != NULL);
	assert(slog != NULL);
	assert(registry != NULL);
	assert(suggested_profiles != NULL);
	assert(dev != NULL);
	assert(info != NULL);

	U_ZERO(info);

	const bool cv10_phone = dev->name == XRT_DEVICE_CV10_PHONE;
	// The 6DoF kit hands are created as XRT_DEVICE_SIMPLE_CONTROLLER (see
	// cv10_kit_controller_create): they expose the native Simple grip/aim poses and the
	// Simple controller button set, but no Huawei-specific profile. Without including them
	// here the resolver skips both native-profile attempts below, every suggested binding
	// ends in "No rebinding or fallback", xrSyncActions leaves the grip/aim actions
	// inactive, ALVR never locates the spaces and SteamVR draws grey controllers.
	const bool cv10_kit = dev->name == XRT_DEVICE_CV10_KIT ||
	                      (dev->name == XRT_DEVICE_SIMPLE_CONTROLLER &&
	                       strstr(dev->str, "Huawei CV10 6DoF") != NULL);
	const bool cv10 = cv10_phone || cv10_kit || dev->name == XRT_DEVICE_HUAWEI_CONTROLLER ||
	                  dev->name == XRT_DEVICE_SIMPLE_CONTROLLER;

	// We are overriding the device name with a different one.
	if (override_device_name != XRT_DEVICE_INVALID && override_device_name != dev->name) {
		oxr_slog(slog, "\n\t\t\toverride: %s", u_str_xrt_device_name(override_device_name));
		const bool native_override = cv10 &&
		    (override_device_name == XRT_DEVICE_TOUCH_CONTROLLER ||
		     override_device_name == XRT_DEVICE_SIMPLE_CONTROLLER ||
		     (cv10_kit && override_device_name == XRT_DEVICE_GENERIC_CONTROLLER) ||
		     (cv10_phone && (override_device_name == XRT_DEVICE_HUAWEI_CONTROLLER ||
		                     override_device_name == XRT_DEVICE_DAYDREAM)));
		if ((native_override &&
		     try_resolve_native_profile(slog, registry, suggested_profiles, override_device_name, subaction_path, info)) ||
		    try_resolve_with_device_name(slog, registry, suggested_profiles, dev->name, subaction_path,
		                                 override_device_name, info)) {
			return;
		}
		oxr_slog(slog, "\n\t\t\t\tOverride failed");
	}

	// The kit hands keep the SIMPLE_CONTROLLER device name, so the native-name
	// attempt below would resolve Simple before Touch is ever tried. For the
	// kit, prefer Touch (Oculus) when the application supplied those bindings;
	// clients then see handed Touch sources instead of generic WebXR ones.
	if (cv10_kit && try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_TOUCH_CONTROLLER,
	                                            subaction_path, info)) {
		return;
	}

	if (try_resolve_native_profile(slog, registry, suggested_profiles, dev->name, subaction_path, info)) {
		return;
	}

	// The phone directly implements the Huawei and Daydream input profiles.
	if (cv10_phone && (try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_HUAWEI_CONTROLLER,
	                                              subaction_path, info) ||
	                   try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_DAYDREAM,
	                                              subaction_path, info))) {
		return;
	}

	// The kit can expose analog inputs through Touch when the application has supplied bindings.
	if (cv10_kit && try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_TOUCH_CONTROLLER,
	                                            subaction_path, info)) {
		return;
	}

	// Use a full generic binding when offered before falling back to Simple.
	if (cv10_kit && try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_GENERIC_CONTROLLER,
	                                            subaction_path, info)) {
		return;
	}

	// Prefer the CV10 controllers' native Simple poses and actions to compatibility rebindings.
	if (cv10 &&
	    try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_SIMPLE_CONTROLLER, subaction_path,
	                               info)) {
		return;
	}

	if (cv10 && try_resolve_native_profile(slog, registry, suggested_profiles, XRT_DEVICE_TOUCH_CONTROLLER,
	                                        subaction_path, info)) {
		return;
	}

	if (try_resolve_device_rebinding(slog, registry, suggested_profiles, dev->name, subaction_path, info)) {
		return;
	}

	oxr_slog(slog, "\n\t\tNo rebinding or fallback for suggested profile.");
}
