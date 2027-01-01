// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * Bare-hand virtual CF20 device (WP2 + WP3, gaze + pinch).
 *
 * Cv10HandTrackingService publishes the wrist pose in the HMD-local OpenXR
 * frame together with the capture timestamp and pinch state of the 15 Hz
 * stereo frame it came from. This worker composes that local pose with the
 * head pose at the same timestamp into the tracking-origin space and keeps a
 * short history for grip/model poses and pinch edges.
 *
 * Aiming is gaze-driven: the AIM pose takes its orientation from the 1000 Hz
 * head tracker at the query (predicted display) time, aimed at the gaze point
 * on the UI plane while the ray still starts at the wrist. The 15 Hz hand
 * samples only anchor the ray and drive select/trigger through pinch. The
 * device is exposed as XRT_DEVICE_HUAWEI_CONTROLLER with the physical CF20
 * input layout so XR_HUAWEI_controller_interaction, khr/simple_controller and
 * the spatial launcher's CF20 render model bind without application changes.
 */
#include <jni.h>
#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <android/log.h>

#include "android/android_globals.h"
#include "math/m_api.h"
#include "math/m_relation_history.h"
#include "os/os_threading.h"
#include "os/os_time.h"
#include "util/u_device.h"
#include "util/u_logging.h"
#include "util/u_misc.h"
#include "xrt/xrt_device.h"
#include "xrt/xrt_defines.h"

#include "cv10_device.h"
#include "cv10_hand.h"
#include "cv10_pose_models.h"
#include "cv10_touchpad.h"

// 15 Hz tracking has occasional multi-frame misses; 250 ms blinked the
// pointer/model on and off, 450 ms keeps the last pose until the hand is gone.
#define CV10_HAND_STALE_NS 450000000LL
#define CV10_HAND_POLL_NS (4 * U_TIME_1MS_IN_NS)
//! Distance from the head to the UI plane the gaze ray aims at (launcher is 1.45 m).
#define CV10_HAND_GAZE_DISTANCE 1.45f
//! WP4 Tier 2 gesture shortcuts: a stable gesture held still this long fires one action.
#define CV10_HAND_GESTURE_HOLD_NS 450000000LL
#define CV10_HAND_GESTURE_COOLDOWN_NS 600000000LL
#define CV10_HAND_GESTURE_PULSE_NS 180000000LL
#define CV10_HAND_GESTURE_STILL_SPEED 0.12f
//! A held gesture survives classifier dropouts up to this long without restarting the hold.
#define CV10_HAND_GESTURE_GAP_NS 200000000LL
//! After firing, the same gesture must be absent this long before it can fire again.
#define CV10_HAND_GESTURE_RELEASE_NS 300000000LL
//! A sustained different pose also releases the latch, but only after this long so a brief
//! classifier flicker cannot re-arm the same gesture while it is still held.
#define CV10_HAND_GESTURE_SWITCH_NS 1000000000LL
//! WP4 Tier 1 pinch-drag virtual trackpad: wrist speed dead zone and full deflection.
#define CV10_HAND_PAD_DEADZONE 0.04f
#define CV10_HAND_PAD_FULL_SPEED 0.40f

//! Stable gesture ids emitted by hand-pointer (HandGesture in gesture_classifier.h).
enum cv10_hand_gesture
{
	CV10_GESTURE_NONE = 0,
	CV10_GESTURE_FIST = 1,
	CV10_GESTURE_PALM = 2,
	CV10_GESTURE_POINT = 3,
	CV10_GESTURE_THUMB_DOWN = 4,
	CV10_GESTURE_THUMB_UP = 5,
	CV10_GESTURE_VICTORY = 6,
	CV10_GESTURE_ILOVE = 7,
};

//! Shortcut actions configurable per gesture from the kit activity (Cv10HandGestureConfig).
enum cv10_hand_action
{
	CV10_ACTION_NONE = 0,
	CV10_ACTION_BACK = 1,
	CV10_ACTION_HOME = 2,
	CV10_ACTION_MENU = 3,
	CV10_ACTION_VOLUME_UP = 4,
	CV10_ACTION_VOLUME_DOWN = 5,
	CV10_ACTION_SELECT = 6,
	CV10_ACTION_MEDIA_PLAY_PAUSE = 7,
	CV10_ACTION_MAX = CV10_ACTION_MEDIA_PLAY_PAUSE,
};

//! Indexed by gesture id 1..7 (0 unused); must match Cv10HandGestureConfig.DEFAULT_ACTIONS.
static const int hand_default_gesture_actions[8] = {
    CV10_ACTION_NONE,
    CV10_ACTION_SELECT,      // Closed_Fist
    CV10_ACTION_MENU,        // Open_Palm
    CV10_ACTION_BACK,        // Pointing_Up
    CV10_ACTION_VOLUME_DOWN, // Thumb_Down
    CV10_ACTION_VOLUME_UP,   // Thumb_Up
    CV10_ACTION_BACK,        // Victory
    CV10_ACTION_HOME,        // ILoveYou
};

//! How often the worker re-reads the gesture map from Java (live edits from the kit activity).
#define CV10_HAND_CONFIG_POLL_NS 500000000LL

//! Input slots matching the physical CF20 layout in cv10_controller.c.
enum cv10_hand_input
{
	HAND_SELECT,
	HAND_MENU,
	HAND_GRIP,
	HAND_AIM,
	HAND_MODEL,
	HAND_PAD_CLICK,
	HAND_PAD_TOUCH,
	HAND_PAD_XY,
	HAND_HOME,
	HAND_BACK,
	HAND_VOLUME_UP,
	HAND_VOLUME_DOWN,
	HAND_TRIGGER,
	HAND_TRIGGER_VALUE,
	HAND_TOUCH_BASE,
	HAND_INPUT_COUNT = HAND_TOUCH_BASE + 16,
};

//! Touch profile inputs exposed by the physical CF20 (same list as cv10_controller.c).
static const enum xrt_input_name hand_touch_inputs[] = {
    XRT_INPUT_TOUCH_TRIGGER_TOUCH, XRT_INPUT_TOUCH_TRIGGER_VALUE,
    XRT_INPUT_TOUCH_MENU_CLICK, XRT_INPUT_TOUCH_SYSTEM_CLICK,
    XRT_INPUT_TOUCH_THUMBSTICK_CLICK, XRT_INPUT_TOUCH_THUMBSTICK_TOUCH, XRT_INPUT_TOUCH_THUMBSTICK,
    XRT_INPUT_TOUCH_A_CLICK, XRT_INPUT_TOUCH_A_TOUCH, XRT_INPUT_TOUCH_B_CLICK, XRT_INPUT_TOUCH_B_TOUCH,
    XRT_INPUT_TOUCH_X_CLICK, XRT_INPUT_TOUCH_X_TOUCH, XRT_INPUT_TOUCH_Y_CLICK, XRT_INPUT_TOUCH_Y_TOUCH,
    XRT_INPUT_TOUCH_SQUEEZE_VALUE,
};

_Static_assert(ARRAY_SIZE(hand_touch_inputs) == HAND_INPUT_COUNT - HAND_TOUCH_BASE,
               "Bare-hand CF20 touch inputs and samples must match");

//! Touch-profile thumbstick slots inside hand_touch_inputs[].
#define HAND_TOUCH_STICK_CLICK (HAND_TOUCH_BASE + 4)
#define HAND_TOUCH_STICK_TOUCH (HAND_TOUCH_BASE + 5)
#define HAND_TOUCH_STICK (HAND_TOUCH_BASE + 6)

struct cv10_hand
{
	struct xrt_device base;
	struct xrt_device *head;
	struct os_thread_helper worker;
	struct m_relation_history *history;
	int64_t pose_ns;
	int64_t pinched_ns;
	bool pinched;
	// Smoothed motion for m_relation_history prediction at display time.
	struct xrt_vec3 lin_velocity;
	struct xrt_vec3 ang_velocity;
	struct xrt_vec3 previous_position;
	struct xrt_quat previous_orientation;
	int64_t velocity_ns;
	bool velocity_valid;
	// WP4 gesture shortcuts: gesture_action_map[gesture] = action code (0 disables).
	int gesture;
	int gesture_candidate;
	int64_t gesture_candidate_ns;
	int64_t gesture_candidate_last_ns;
	int gesture_latched;
	int64_t gesture_latched_seen_ns;
	int gesture_action;
	int gesture_action_map[8];
	int64_t gesture_action_ns;
	int64_t gesture_action_mono_ns;
	int64_t gesture_last_fire_ns;
	// WP4 pinch-drag virtual trackpad, driven by HMD-local wrist displacement.
	bool pad_active;
	struct xrt_vec3 pad_previous;
	int64_t pad_ns;
	struct xrt_vec2 pad_xy;
	float pad_tx;
	float pad_ty;
};

static int
hand_gesture_action(const struct cv10_hand *d, int gesture)
{
	if (gesture < CV10_GESTURE_FIST || gesture > CV10_GESTURE_ILOVE) return CV10_ACTION_NONE;
	return d->gesture_action_map[gesture];
}

//! Parses the comma-separated action codes for gesture ids 1..7 sent by Cv10HandActions.
static bool
hand_parse_gesture_config(const char *text, int out[8])
{
	if (text == NULL || text[0] == '\0') return false;
	int parsed[8] = {0};
	const char *cursor = text;
	for (int i = 0; i < 7; i++) {
		char *end = NULL;
		long value = strtol(cursor, &end, 10);
		if (end == cursor) return false;
		if (value < CV10_ACTION_NONE || value > CV10_ACTION_MAX) value = CV10_ACTION_NONE;
		parsed[i + 1] = (int)value;
		if (i < 6) {
			if (*end != ',') return false;
			cursor = end + 1;
		} else if (*end != '\0') {
			return false;
		}
	}
	memcpy(out, parsed, sizeof(parsed));
	return true;
}

static void
hand_reset_gesture_state(struct cv10_hand *d)
{
	d->gesture = CV10_GESTURE_NONE;
	d->gesture_candidate = CV10_GESTURE_NONE;
	d->gesture_candidate_ns = 0;
	d->gesture_candidate_last_ns = 0;
	d->gesture_latched = CV10_GESTURE_NONE;
	d->gesture_latched_seen_ns = 0;
	d->gesture_action = CV10_ACTION_NONE;
	d->pad_active = false;
	d->pad_xy = (struct xrt_vec2){0.0f, 0.0f};
	d->pad_tx = 0.0f;
	d->pad_ty = 0.0f;
	d->pad_ns = 0;
}

static bool
hand_jni_error(JNIEnv *env)
{
	if (!(*env)->ExceptionCheck(env)) return false;
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
	return true;
}

bool
cv10_hand_requested(void)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return false;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return false;
	bool requested = false;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context, CV10_HAND_TRACKING_SERVICE);
		if (!hand_jni_error(env) && cls) {
			jmethodID method = (*env)->GetStaticMethodID(env, cls, "trackingRequested", "()Z");
			if (method) requested = (*env)->CallStaticBooleanMethod(env, cls, method);
			if (hand_jni_error(env)) requested = false;
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) hand_jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return requested;
}

static void *
hand_worker(void *ptr)
{
	struct cv10_hand *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
	jclass cls = cv10_load_java_class(env, context, CV10_HAND_TRACKING_SERVICE);
	if (hand_jni_error(env) || !cls) goto done;
	jmethodID read = (*env)->GetStaticMethodID(env, cls, "readAim", "([F[J)J");
	if (!read) goto done;
	jclass actions_cls =
	    cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10HandActions");
	jmethodID adjust_volume = NULL;
	jmethodID go_home = NULL;
	jmethodID media_play_pause = NULL;
	jmethodID gesture_config = NULL;
	if (!hand_jni_error(env) && actions_cls) {
		adjust_volume = (*env)->GetStaticMethodID(env, actions_cls, "adjustVolume", "(I)V");
		go_home = (*env)->GetStaticMethodID(env, actions_cls, "goHome", "()Z");
		media_play_pause = (*env)->GetStaticMethodID(env, actions_cls, "mediaPlayPause", "()V");
		gesture_config = (*env)->GetStaticMethodID(env, actions_cls, "gestureConfig", "()Ljava/lang/String;");
		if (hand_jni_error(env)) {
			adjust_volume = NULL;
			go_home = NULL;
			media_play_pause = NULL;
			gesture_config = NULL;
		}
	}
	jfloatArray buffer = (*env)->NewFloatArray(env, 16);
	jlongArray pose_time = (*env)->NewLongArray(env, 1);
	if (!buffer || !pose_time) goto done;

	int64_t previous = 0, last_log = 0, last_pad_log = 0, last_config_check = 0;
	char last_config[64] = "";
	unsigned long long samples = 0;
	while (os_thread_helper_is_running(&d->worker)) {
		// Re-read the gesture-to-action map so edits made in the kit activity
		// take effect without restarting the runtime.
		const int64_t mono_now = os_monotonic_get_ns();
		if (gesture_config && mono_now - last_config_check >= CV10_HAND_CONFIG_POLL_NS) {
			last_config_check = mono_now;
			jstring config = (jstring)(*env)->CallStaticObjectMethod(env, actions_cls, gesture_config);
			if (hand_jni_error(env)) {
				gesture_config = NULL;
			} else if (config != NULL) {
				const char *text = (*env)->GetStringUTFChars(env, config, NULL);
				if (text != NULL && strncmp(last_config, text, sizeof(last_config) - 1) != 0) {
					int parsed[8];
					if (hand_parse_gesture_config(text, parsed)) {
						os_thread_helper_lock(&d->worker);
						memcpy(d->gesture_action_map, parsed, sizeof(parsed));
						os_thread_helper_unlock(&d->worker);
						snprintf(last_config, sizeof(last_config), "%s", text);
						__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
						                    "gesture config: fist=%d palm=%d point=%d thumb_down=%d "
						                    "thumb_up=%d victory=%d ilove=%d",
						                    parsed[CV10_GESTURE_FIST], parsed[CV10_GESTURE_PALM],
						                    parsed[CV10_GESTURE_POINT], parsed[CV10_GESTURE_THUMB_DOWN],
						                    parsed[CV10_GESTURE_THUMB_UP], parsed[CV10_GESTURE_VICTORY],
						                    parsed[CV10_GESTURE_ILOVE]);
					}
				}
				if (text != NULL) (*env)->ReleaseStringUTFChars(env, config, text);
				(*env)->DeleteLocalRef(env, config);
			}
		}
		jlong timestamp = (*env)->CallStaticLongMethod(env, cls, read, buffer, pose_time);
		if (hand_jni_error(env)) break;
		if (timestamp > 0) {
			float v[16] = {0};
			jlong pose_ns = 0;
			(*env)->GetFloatArrayRegion(env, buffer, 0, 16, v);
			(*env)->GetLongArrayRegion(env, pose_time, 0, 1, &pose_ns);
			if (hand_jni_error(env)) break;
			if (pose_ns <= 0) pose_ns = timestamp;

			// Local aim pose is in the HMD frame; compose with the head pose at the
			// capture timestamp so the result lives in the device tracking origin.
			struct xrt_space_relation head = XRT_SPACE_RELATION_ZERO;
			head.pose.orientation.w = 1.0f;
			if (d->head) {
				xrt_device_get_tracked_pose(d->head, XRT_INPUT_GENERIC_HEAD_POSE, pose_ns, &head);
			}
			struct xrt_quat head_q = head.pose.orientation;
			math_quat_normalize(&head_q);
			const struct xrt_vec3 local_pos = {v[0], v[1], v[2]};
			struct xrt_vec3 rotated;
			math_quat_rotate_vec3(&head_q, &local_pos, &rotated);
			struct xrt_quat local_q = {v[3], v[4], v[5], v[6]};
			math_quat_normalize(&local_q);
			struct xrt_quat world_q;
			math_quat_rotate(&head_q, &local_q, &world_q);

			struct xrt_space_relation relation = XRT_SPACE_RELATION_ZERO;
			relation.pose.position = (struct xrt_vec3){
			    head.pose.position.x + rotated.x,
			    head.pose.position.y + rotated.y,
			    head.pose.position.z + rotated.z,
			};
			relation.pose.orientation = world_q;
			relation.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
			                          XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
			                          XRT_SPACE_RELATION_POSITION_VALID_BIT |
			                          XRT_SPACE_RELATION_POSITION_TRACKED_BIT;

			const bool pinched = v[7] > 0.5f;
			os_thread_helper_lock(&d->worker);
			if (pose_ns > previous) {
				// Estimate and smooth linear/angular velocity so m_relation_history
				// can extrapolate from the 15 Hz samples to the predicted display
				// time instead of holding the latest pose; smoothing keeps landmark
				// noise from turning into prediction jitter.
				const double dt = (double)(pose_ns - d->velocity_ns) * 1e-9;
				if (d->velocity_valid && dt > 0.005 && dt < 0.20) {
					const float alpha = 0.4f;
					const float inv_dt = (float)(1.0 / dt);
					d->lin_velocity.x +=
					    alpha * ((relation.pose.position.x - d->previous_position.x) * inv_dt - d->lin_velocity.x);
					d->lin_velocity.y +=
					    alpha * ((relation.pose.position.y - d->previous_position.y) * inv_dt - d->lin_velocity.y);
					d->lin_velocity.z +=
					    alpha * ((relation.pose.position.z - d->previous_position.z) * inv_dt - d->lin_velocity.z);
					struct xrt_vec3 raw_ang;
					math_quat_finite_difference(&d->previous_orientation, &relation.pose.orientation,
					                            (float)dt, &raw_ang);
					d->ang_velocity.x += alpha * (raw_ang.x - d->ang_velocity.x);
					d->ang_velocity.y += alpha * (raw_ang.y - d->ang_velocity.y);
					d->ang_velocity.z += alpha * (raw_ang.z - d->ang_velocity.z);
				} else {
					d->lin_velocity = (struct xrt_vec3){0};
					d->ang_velocity = (struct xrt_vec3){0};
				}
				d->previous_position = relation.pose.position;
				d->previous_orientation = relation.pose.orientation;
				d->velocity_ns = pose_ns;
				d->velocity_valid = true;
				relation.linear_velocity = d->lin_velocity;
				relation.angular_velocity = d->ang_velocity;
				relation.relation_flags |= XRT_SPACE_RELATION_LINEAR_VELOCITY_VALID_BIT |
				                          XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT;
				m_relation_history_push_with_motion_estimation(d->history, &relation, pose_ns);
				d->pose_ns = pose_ns;
				if (pinched != d->pinched) d->pinched_ns = pose_ns;
				d->pinched = pinched;

				// WP4 Tier 2: a stable gesture held still without pinching for
				// 0.45 s fires the action configured for it (hand_gesture_action;
				// 0 = gesture disabled). The raw classifier must agree at the
				// firing sample so a stale stabilizer latch cannot trigger an
				// action. Brief classifier dropouts (<= 200 ms) keep the hold
				// alive; after firing, the same gesture must be absent for 300 ms
				// before it can fire again, and a 0.6 s cooldown separates gestures.
				const int gesture = (int)(v[9] + 0.5f);
				const int raw_gesture = (int)(v[10] + 0.5f);
				const int action = hand_gesture_action(d, gesture);
				d->gesture = gesture;
				if (d->gesture_latched != CV10_GESTURE_NONE) {
					if (gesture == d->gesture_latched) {
						d->gesture_latched_seen_ns = pose_ns;
					} else if (gesture == CV10_GESTURE_NONE) {
						if (pose_ns - d->gesture_latched_seen_ns >= CV10_HAND_GESTURE_RELEASE_NS) {
							d->gesture_latched = CV10_GESTURE_NONE;
						}
					} else if (pose_ns - d->gesture_latched_seen_ns >= CV10_HAND_GESTURE_SWITCH_NS) {
						d->gesture_latched = CV10_GESTURE_NONE;
					}
				}
				const bool gesture_actionable = action != CV10_ACTION_NONE && !pinched &&
				                                gesture != d->gesture_latched;
				if (gesture_actionable) {
					if (gesture != d->gesture_candidate) {
						d->gesture_candidate = gesture;
						d->gesture_candidate_ns = pose_ns;
					}
					d->gesture_candidate_last_ns = pose_ns;
					const float speed = sqrtf(d->lin_velocity.x * d->lin_velocity.x +
					                          d->lin_velocity.y * d->lin_velocity.y +
					                          d->lin_velocity.z * d->lin_velocity.z);
					if (speed > CV10_HAND_GESTURE_STILL_SPEED) {
						// Still moving: restart the hold window.
						d->gesture_candidate_ns = pose_ns;
					} else if (pose_ns - d->gesture_candidate_ns >= CV10_HAND_GESTURE_HOLD_NS &&
					           raw_gesture == gesture &&
					           (d->gesture_last_fire_ns == 0 ||
					            pose_ns - d->gesture_last_fire_ns >= CV10_HAND_GESTURE_COOLDOWN_NS)) {
						const double held_ms = (double)(pose_ns - d->gesture_candidate_ns) * 1e-6;
						d->gesture_action = action;
						d->gesture_action_ns = pose_ns;
						d->gesture_action_mono_ns = os_monotonic_get_ns();
						d->gesture_last_fire_ns = pose_ns;
						d->gesture_latched = gesture;
						d->gesture_latched_seen_ns = pose_ns;
						d->gesture_candidate = CV10_GESTURE_NONE;
						d->gesture_candidate_ns = 0;
						d->gesture_candidate_last_ns = 0;
						__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
						                    "gesture=%d action=%d held=%.0fms speed=%.2f", gesture,
						                    action, held_ms, (double)speed);
						// Nothing in the OpenXR stack reacts to the Huawei volume,
						// home or media inputs, so drive the phone directly for those
						// actions; Back/Menu/Select go through the CF20 inputs below.
						switch (action) {
						case CV10_ACTION_HOME:
							if (go_home) {
								jboolean home_ok =
								    (*env)->CallStaticBooleanMethod(env, actions_cls, go_home);
								if (hand_jni_error(env)) home_ok = JNI_FALSE;
								__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
								                    "gesture home requested ok=%d", home_ok ? 1 : 0);
							}
							break;
						case CV10_ACTION_VOLUME_UP:
							if (adjust_volume) {
								(*env)->CallStaticVoidMethod(env, actions_cls, adjust_volume, 1);
								hand_jni_error(env);
							}
							break;
						case CV10_ACTION_VOLUME_DOWN:
							if (adjust_volume) {
								(*env)->CallStaticVoidMethod(env, actions_cls, adjust_volume, -1);
								hand_jni_error(env);
							}
							break;
						case CV10_ACTION_MEDIA_PLAY_PAUSE:
							if (media_play_pause) {
								(*env)->CallStaticVoidMethod(env, actions_cls, media_play_pause);
								if (!hand_jni_error(env)) {
									__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
									                    "gesture media play/pause requested");
								}
							}
							break;
						default:
							break;
						}
					}
				} else if (gesture == CV10_GESTURE_NONE && d->gesture_candidate != CV10_GESTURE_NONE &&
				           pose_ns - d->gesture_candidate_last_ns <= CV10_HAND_GESTURE_GAP_NS) {
					// Tolerate a brief kNone dropout while the same gesture is held.
				} else {
					d->gesture_candidate = CV10_GESTURE_NONE;
					d->gesture_candidate_ns = 0;
					d->gesture_candidate_last_ns = 0;
				}

				// WP4 Tier 1: pinch-drag drives a virtual trackpad/thumbstick
				// from wrist velocity in the HMD frame, with a dead zone and
				// full deflection at 0.4 m/s. Stopping the hand recentres it.
				if (pinched) {
					if (d->pad_active && d->pad_ns > 0) {
						const double pad_dt = (double)(pose_ns - d->pad_ns) * 1e-9;
						if (pad_dt > 0.005 && pad_dt < 0.20) {
							float vx = (float)((local_pos.x - d->pad_previous.x) / pad_dt);
							float vy = (float)((local_pos.y - d->pad_previous.y) / pad_dt);
							vx = fabsf(vx) <= CV10_HAND_PAD_DEADZONE
							         ? 0.0f
							         : vx - copysignf(CV10_HAND_PAD_DEADZONE, vx);
							vy = fabsf(vy) <= CV10_HAND_PAD_DEADZONE
							         ? 0.0f
							         : vy - copysignf(CV10_HAND_PAD_DEADZONE, vy);
							float tx = vx / CV10_HAND_PAD_FULL_SPEED;
							float ty = vy / CV10_HAND_PAD_FULL_SPEED;
							tx = tx < -1.0f ? -1.0f : tx > 1.0f ? 1.0f : tx;
							ty = ty < -1.0f ? -1.0f : ty > 1.0f ? 1.0f : ty;
							d->pad_tx = tx;
							d->pad_ty = ty;
							d->pad_xy.x += 0.5f * (tx - d->pad_xy.x);
							d->pad_xy.y += 0.5f * (ty - d->pad_xy.y);
						}
					} else {
						d->pad_xy = (struct xrt_vec2){0.0f, 0.0f};
					}
					d->pad_active = true;
					d->pad_previous = local_pos;
					d->pad_ns = pose_ns;
				} else {
					d->pad_active = false;
					d->pad_xy = (struct xrt_vec2){0.0f, 0.0f};
					d->pad_tx = 0.0f;
					d->pad_ty = 0.0f;
					d->pad_ns = 0;
				}
				previous = pose_ns;
				samples++;
			}
			// Snapshot the pad state inside the lock; the periodic log below runs
			// after unlocking and must not print zeros from a duplicate-sample
			// iteration.
			const struct xrt_vec2 pad_log = d->pad_xy;
			const float pad_log_tx = d->pad_tx;
			const float pad_log_ty = d->pad_ty;
			os_thread_helper_unlock(&d->worker);

			const int64_t now = os_monotonic_get_ns();
			if (pinched && now - last_pad_log >= 500 * U_TIME_1MS_IN_NS) {
				__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
				                    "pinch drag pad=(%.2f, %.2f) target=(%.2f, %.2f) "
				                    "wrist_local=(%.3f, %.3f, %.3f)",
				                    (double)pad_log.x, (double)pad_log.y, (double)pad_log_tx,
				                    (double)pad_log_ty, (double)v[0], (double)v[1], (double)v[2]);
				last_pad_log = now;
			}
			if (now - last_log >= 2 * U_TIME_1S_IN_NS) {
				const struct xrt_vec3 device_forward = {0, 0, -1};
				struct xrt_vec3 forward;
				math_quat_rotate_vec3(&world_q, &device_forward, &forward);
				__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
				                    "hand samples=%llu wrist=(%.3f, %.3f, %.3f) "
				                    "hand_forward=(%.3f, %.3f, %.3f) pinch=%d gap=%.1fmm "
				                    "gesture=%d raw=%d pad=(%.2f, %.2f)",
				                    samples, relation.pose.position.x, relation.pose.position.y,
				                    relation.pose.position.z, forward.x, forward.y, forward.z,
				                    pinched ? 1 : 0, v[8], (int)(v[9] + 0.5f), (int)(v[10] + 0.5f),
				                    (double)pad_log.x, (double)pad_log.y);
				last_log = now;
			}
		} else if (previous != 0) {
			os_thread_helper_lock(&d->worker);
			m_relation_history_clear(d->history);
			d->pose_ns = 0;
			d->pinched = false;
			d->velocity_valid = false;
			hand_reset_gesture_state(d);
			previous = 0;
			os_thread_helper_unlock(&d->worker);
		}
		os_nanosleep(CV10_HAND_POLL_NS);
	}
done:
	os_thread_helper_lock(&d->worker);
	m_relation_history_clear(d->history);
	d->pose_ns = 0;
	d->pinched = false;
	d->velocity_valid = false;
	hand_reset_gesture_state(d);
	os_thread_helper_unlock(&d->worker);
	hand_jni_error(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

/*
 * Gaze + pinch aim: keep the wrist position from the 15 Hz hand history as the
 * ray anchor, but point the ray from the hand at the look point where the
 * 1000 Hz head gaze crosses the UI plane. Looking at a target and pinching
 * therefore selects it, and the direction is continuous at display rate.
 */
static void
hand_apply_gaze_aim(struct cv10_hand *d, const struct xrt_space_relation *wrist, int64_t at_ns, struct xrt_space_relation *out)
{
	if (d->head == NULL) {
		return;
	}
	struct xrt_space_relation head = XRT_SPACE_RELATION_ZERO;
	head.pose.orientation.w = 1.0f;
	xrt_device_get_tracked_pose(d->head, XRT_INPUT_GENERIC_HEAD_POSE, at_ns, &head);
	if ((head.relation_flags & XRT_SPACE_RELATION_ORIENTATION_VALID_BIT) == 0) {
		return;
	}
	struct xrt_quat head_q = head.pose.orientation;
	math_quat_normalize(&head_q);
	const struct xrt_vec3 head_forward_local = {0.0f, 0.0f, -1.0f};
	struct xrt_vec3 head_forward;
	math_quat_rotate_vec3(&head_q, &head_forward_local, &head_forward);

	const struct xrt_vec3 look = {
	    head.pose.position.x + head_forward.x * CV10_HAND_GAZE_DISTANCE,
	    head.pose.position.y + head_forward.y * CV10_HAND_GAZE_DISTANCE,
	    head.pose.position.z + head_forward.z * CV10_HAND_GAZE_DISTANCE,
	};
	struct xrt_vec3 forward = {
	    look.x - wrist->pose.position.x,
	    look.y - wrist->pose.position.y,
	    look.z - wrist->pose.position.z,
	};
	const float length = sqrtf(forward.x * forward.x + forward.y * forward.y + forward.z * forward.z);
	if (!(length > 1e-3f) || !isfinite(length)) {
		forward = head_forward;
	} else {
		forward.x /= length;
		forward.y /= length;
		forward.z /= length;
	}

	// Device -Z points along the ray; +X = up x z keeps roll upright.
	const struct xrt_vec3 z_axis = {-forward.x, -forward.y, -forward.z};
	struct xrt_vec3 x_axis = {z_axis.z, 0.0f, -z_axis.x};
	const float x_length = sqrtf(x_axis.x * x_axis.x + x_axis.z * x_axis.z);
	if (x_length > 1e-4f) {
		x_axis.x /= x_length;
		x_axis.z /= x_length;
	} else {
		x_axis = (struct xrt_vec3){1.0f, 0.0f, 0.0f};
	}
	struct xrt_quat aim_q;
	math_quat_from_plus_x_z(&x_axis, &z_axis, &aim_q);
	math_quat_normalize(&aim_q);
	out->pose.orientation = aim_q;
}

static xrt_result_t
hand_pose(struct xrt_device *xdev, enum xrt_input_name name, int64_t at_ns, struct xrt_space_relation *out)
{
	struct cv10_hand *d = (struct cv10_hand *)xdev;
	*out = (struct xrt_space_relation)XRT_SPACE_RELATION_ZERO;
	out->pose.orientation.w = 1.0f;
	if (name != XRT_INPUT_SIMPLE_AIM_POSE && name != XRT_INPUT_SIMPLE_GRIP_POSE &&
	    name != XRT_INPUT_CV10_CF20_MODEL_POSE) {
		return XRT_ERROR_INPUT_UNSUPPORTED;
	}
	os_thread_helper_lock(&d->worker);
	const int64_t now = os_monotonic_get_ns();
	if (d->pose_ns > 0 && now - d->pose_ns <= CV10_HAND_STALE_NS) {
		struct xrt_space_relation relation;
		if (m_relation_history_get(d->history, at_ns, &relation) != M_RELATION_HISTORY_RESULT_INVALID) {
			*out = relation;
			if (name == XRT_INPUT_SIMPLE_AIM_POSE) {
				hand_apply_gaze_aim(d, &relation, at_ns, out);
			}
		}
	}
	os_thread_helper_unlock(&d->worker);
	return XRT_SUCCESS;
}

static xrt_result_t
hand_update_inputs(struct xrt_device *xdev)
{
	struct cv10_hand *d = (struct cv10_hand *)xdev;
	os_thread_helper_lock(&d->worker);
	const int64_t now = os_monotonic_get_ns();
	const bool fresh = d->pose_ns > 0 && now - d->pose_ns <= CV10_HAND_STALE_NS;
	const bool pinched = fresh && d->pinched;
	const int64_t pinch_ns = d->pinched_ns > 0 ? d->pinched_ns : d->pose_ns;
	for (unsigned i = 0; i < xdev->input_count; i++) {
		xdev->inputs[i].active = fresh;
		xdev->inputs[i].timestamp = d->pose_ns;
	}
	// Gaze + pinch does not use a CF20 controller mesh: keep the model pose
	// inactive so the runtime render-model extension does not advertise one.
	xdev->inputs[HAND_MODEL].active = false;
	// WP4 Tier 2 gesture shortcuts: one 180 ms pulse per held gesture, mapped
	// to the configured action code (0 = disabled).
	const bool pulse = fresh && d->gesture_action != CV10_ACTION_NONE &&
	                   now - d->gesture_action_mono_ns < CV10_HAND_GESTURE_PULSE_NS;
	if (d->gesture_action != CV10_ACTION_NONE && !pulse) {
		d->gesture_action = CV10_ACTION_NONE;
	}
	// Pinch drives simple select and the Huawei trigger; a Select gesture pulses
	// the same inputs for 180 ms without touching the pinch/trackpad state.
	const bool select_pulse = pulse && d->gesture_action == CV10_ACTION_SELECT;
	const bool select_active = pinched || select_pulse;
	const int64_t select_ns = select_pulse ? d->gesture_action_ns : pinch_ns;
	xdev->inputs[HAND_SELECT].timestamp = select_ns;
	xdev->inputs[HAND_SELECT].value.boolean = select_active;
	xdev->inputs[HAND_TRIGGER].timestamp = select_ns;
	xdev->inputs[HAND_TRIGGER].value.boolean = select_active;
	xdev->inputs[HAND_TRIGGER_VALUE].timestamp = select_ns;
	xdev->inputs[HAND_TRIGGER_VALUE].value.vec1.x = select_active ? 1.0f : 0.0f;

	if (fresh) {
		cv10_set_button(&xdev->inputs[HAND_BACK], false, d->pose_ns);
		cv10_set_button(&xdev->inputs[HAND_HOME], false, d->pose_ns);
		cv10_set_button(&xdev->inputs[HAND_MENU], false, d->pose_ns);
		cv10_set_button(&xdev->inputs[HAND_VOLUME_UP], false, d->pose_ns);
		cv10_set_button(&xdev->inputs[HAND_VOLUME_DOWN], false, d->pose_ns);
		if (pulse) {
			const int64_t ts = d->gesture_action_ns;
			switch (d->gesture_action) {
			case CV10_ACTION_BACK:
				// Huawei profile Back; simple_controller only has menu, which
				// most apps (and the launcher) also use for Back.
				cv10_set_button(&xdev->inputs[HAND_BACK], true, ts);
				cv10_set_button(&xdev->inputs[HAND_MENU], true, ts);
				break;
			case CV10_ACTION_HOME:
				cv10_set_button(&xdev->inputs[HAND_HOME], true, ts);
				break;
			case CV10_ACTION_MENU:
				cv10_set_button(&xdev->inputs[HAND_MENU], true, ts);
				break;
			case CV10_ACTION_VOLUME_UP:
				cv10_set_button(&xdev->inputs[HAND_VOLUME_UP], true, ts);
				break;
			case CV10_ACTION_VOLUME_DOWN:
				cv10_set_button(&xdev->inputs[HAND_VOLUME_DOWN], true, ts);
				break;
			case CV10_ACTION_SELECT:
				// Handled above through select_active.
				break;
			case CV10_ACTION_MEDIA_PLAY_PAUSE:
				// Phone-side media key only; no CF20 input.
				break;
			default:
				break;
			}
		}
	}

	// WP4 Tier 1 pinch-drag: Huawei trackpad and touch-profile thumbstick.
	const bool pad_touched = pinched;
	const struct xrt_vec2 pad_xy = pad_touched ? d->pad_xy : (struct xrt_vec2){0.0f, 0.0f};
	if (fresh) {
		cv10_update_touchpad(&xdev->inputs[HAND_PAD_CLICK], &xdev->inputs[HAND_PAD_TOUCH],
		                     &xdev->inputs[HAND_PAD_XY], false, pad_touched, pad_xy, d->pose_ns);
		cv10_update_touchpad(&xdev->inputs[HAND_TOUCH_STICK_CLICK], &xdev->inputs[HAND_TOUCH_STICK_TOUCH],
		                     &xdev->inputs[HAND_TOUCH_STICK], false, pad_touched, pad_xy, d->pose_ns);
	} else {
		xdev->inputs[HAND_PAD_CLICK].value.boolean = false;
		xdev->inputs[HAND_PAD_TOUCH].value.boolean = false;
		xdev->inputs[HAND_PAD_XY].value.vec2 = (struct xrt_vec2){0.0f, 0.0f};
		xdev->inputs[HAND_TOUCH_STICK_CLICK].value.boolean = false;
		xdev->inputs[HAND_TOUCH_STICK_TOUCH].value.boolean = false;
		xdev->inputs[HAND_TOUCH_STICK].value.vec2 = (struct xrt_vec2){0.0f, 0.0f};
	}
	os_thread_helper_unlock(&d->worker);
	return XRT_SUCCESS;
}

static void
hand_destroy(struct xrt_device *xdev)
{
	struct cv10_hand *d = (struct cv10_hand *)xdev;
	os_thread_helper_destroy(&d->worker);
	m_relation_history_destroy(&d->history);
	u_device_free(xdev);
}

struct xrt_device *
cv10_hand_device_create(struct xrt_device *head)
{
	struct cv10_hand *d = U_DEVICE_ALLOCATE(struct cv10_hand, 0, HAND_INPUT_COUNT, 0);
	if (d == NULL) return NULL;
	d->head = head;
	memcpy(d->gesture_action_map, hand_default_gesture_actions, sizeof(d->gesture_action_map));
	struct xrt_device *xdev = &d->base;
	xdev->name = XRT_DEVICE_HUAWEI_CONTROLLER;
	xdev->device_type = XRT_DEVICE_TYPE_RIGHT_HAND_CONTROLLER;
	snprintf(xdev->str, sizeof(xdev->str), "Huawei CV10 bare-hand CF20 controller");
	snprintf(xdev->serial, sizeof(xdev->serial), "Huawei-CV10-Bare-Hand");
	xdev->tracking_origin = head->tracking_origin;
	xdev->supported.orientation_tracking = true;
	xdev->supported.position_tracking = true;
	u_device_populate_function_pointers(xdev, hand_pose, hand_destroy);
	xdev->update_inputs = hand_update_inputs;
	struct xrt_input *inputs = xdev->inputs;
	inputs[HAND_SELECT].name = XRT_INPUT_SIMPLE_SELECT_CLICK;
	inputs[HAND_MENU].name = XRT_INPUT_SIMPLE_MENU_CLICK;
	inputs[HAND_GRIP].name = XRT_INPUT_SIMPLE_GRIP_POSE;
	inputs[HAND_AIM].name = XRT_INPUT_SIMPLE_AIM_POSE;
	inputs[HAND_MODEL].name = XRT_INPUT_CV10_CF20_MODEL_POSE;
	inputs[HAND_PAD_CLICK].name = XRT_INPUT_HUAWEI_TRACKPAD_CLICK;
	inputs[HAND_PAD_TOUCH].name = XRT_INPUT_HUAWEI_TRACKPAD_TOUCH;
	inputs[HAND_PAD_XY].name = XRT_INPUT_HUAWEI_TRACKPAD;
	inputs[HAND_HOME].name = XRT_INPUT_HUAWEI_HOME_CLICK;
	inputs[HAND_BACK].name = XRT_INPUT_HUAWEI_BACK_CLICK;
	inputs[HAND_VOLUME_UP].name = XRT_INPUT_HUAWEI_VOLUME_UP_CLICK;
	inputs[HAND_VOLUME_DOWN].name = XRT_INPUT_HUAWEI_VOLUME_DOWN_CLICK;
	inputs[HAND_TRIGGER].name = XRT_INPUT_HUAWEI_TRIGGER_CLICK;
	inputs[HAND_TRIGGER_VALUE].name = XRT_INPUT_HUAWEI_TRIGGER_VALUE;
	for (unsigned i = 0; i < ARRAY_SIZE(hand_touch_inputs); i++) {
		inputs[HAND_TOUCH_BASE + i].name = hand_touch_inputs[i];
	}
	for (size_t i = 0; i < xdev->input_count; i++) {
		xdev->inputs[i].active = false;
	}
	if (os_thread_helper_init(&d->worker) != 0) {
		u_device_free(xdev);
		return NULL;
	}
	m_relation_history_create(&d->history);
	if (!d->history || os_thread_helper_start(&d->worker, hand_worker, d) != 0) {
		os_thread_helper_destroy(&d->worker);
		if (d->history) m_relation_history_destroy(&d->history);
		u_device_free(xdev);
		return NULL;
	}
	__android_log_print(ANDROID_LOG_INFO, "CV10HandNative",
	                    "bare-hand CF20 device created (inputs=%u)", (unsigned)xdev->input_count);
	return xdev;
}
