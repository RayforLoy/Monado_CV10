// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <jni.h>
#include <stdbool.h>

#define CV10_KIT_TRACKING_SERVICE "org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService"
#define CV10_CONTROLLER_CONFIG "org.freedesktop.monado.openxr_runtime.Cv10ControllerConfig"

// Controller device layouts returned by cv10_controller_layout() (see cv10_device.c).
#define CV10_LAYOUT_KIT_PAIR 0
#define CV10_LAYOUT_KIT_ONE_PHONE 1
#define CV10_LAYOUT_PHONE_CF20 2

struct xrt_device;
struct xrt_device *
cv10_device_create(void);

bool
cv10_fixed_view(const struct xrt_device *head);

bool
cv10_kit_mode(const char *method_name);

bool
cv10_kit_connected(void);

bool
cv10_kit_six_dof_capable(void);

int
cv10_controller_layout(bool kit_capable);

jclass
cv10_load_java_class(JNIEnv *env, jobject context, const char *class_name);
