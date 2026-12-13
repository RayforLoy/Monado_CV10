// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <jni.h>
#include <stdbool.h>

#define CV10_KIT_TRACKING_SERVICE "org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService"

struct xrt_device;
struct xrt_device *
cv10_device_create(void);

bool
cv10_kit_mode(const char *method_name);

/* Per-hand device selection from Cv10ControllerRoles (values must match DEVICE_* there). */
#define CV10_HAND_DEVICE_NONE 0
#define CV10_HAND_DEVICE_PHONE 1
#define CV10_HAND_DEVICE_CF20 2
#define CV10_HAND_DEVICE_KIT 3

bool
cv10_hand_devices_pinned(void);

int
cv10_hand_device(bool right);

jclass
cv10_load_java_class(JNIEnv *env, jobject context, const char *class_name);
