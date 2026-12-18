// SPDX-License-Identifier: GPL-3.0-or-later
#include <stdbool.h>
#include <stdatomic.h>
#include "cv10_device.h"
#include "cv10_pose_models.h"
#include "android/android_custom_surface.h"
#include "android/android_globals.h"
#include "math/m_api.h"
#include "math/m_imu_3dof.h"
#include "math/m_relation_history.h"
#include "os/os_threading.h"
#include "os/os_time.h"
#include "util/u_device.h"
#include "util/u_distortion_mesh.h"
#include "util/u_logging.h"
#include "util/u_tracking_origin.h"
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <math.h>

static const float cv10_eye_panel_meters = 0.0384f;
static const float cv10_fov_degrees = 95.0f;
static const float cv10_chart_width = 0.86f;
static const float cv10_chart_height = 0.86f / 1.5f;

struct cv10_eye_calibration
{
	int side;
	jint offsets[50];
};

struct cv10_device
{
	struct xrt_device base;
	struct os_thread_helper worker;
	struct m_relation_history *history;
	struct m_imu_3dof fusion;
	struct os_thread_helper kit_worker;
	struct m_relation_history *kit_history;
	bool use_kit;
	_Atomic float eye_height;
	_Atomic int wear_state;
	struct cv10_eye_calibration eye_calibration;
};

static xrt_result_t
cv10_update_inputs(struct xrt_device *xdev)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	const int state = atomic_load_explicit(&d->wear_state, memory_order_relaxed);
	struct xrt_input *wear = &xdev->inputs[1];
	if (wear->active != (state >= 0) || wear->value.boolean != (state == 1)) {
		wear->timestamp = os_monotonic_get_ns();
	}
	wear->active = state >= 0;
	wear->value.boolean = state == 1;
	return XRT_SUCCESS;
}

static bool
jni_error(JNIEnv *env)
{
	if (!(*env)->ExceptionCheck(env)) return false;
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
	return true;
}

jclass
cv10_load_java_class(JNIEnv *env, jobject context, const char *class_name)
{
	jclass ctx_class = (*env)->GetObjectClass(env, context);
	if (!ctx_class) return NULL;
	jmethodID get_loader = (*env)->GetMethodID(env, ctx_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
	if (!get_loader) return NULL;
	jobject loader = (*env)->CallObjectMethod(env, context, get_loader);
	if (jni_error(env) || !loader) return NULL;
	jclass loader_class = (*env)->GetObjectClass(env, loader);
	if (!loader_class) return NULL;
	jmethodID load = (*env)->GetMethodID(env, loader_class, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
	if (!load) return NULL;
	jstring name = (*env)->NewStringUTF(env, class_name);
	if (!name) return NULL;
	return (jclass)(*env)->CallObjectMethod(env, loader, load, name);
}

bool
cv10_kit_mode(const char *method_name)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return false;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return false;
	bool requested = false;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
		if (!jni_error(env) && cls) {
			jmethodID method = (*env)->GetStaticMethodID(env, cls, method_name, "()Z");
			if (method) requested = (*env)->CallStaticBooleanMethod(env, cls, method);
			if (jni_error(env)) requested = false;
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
	return requested;
}

static void *
cv10_kit_worker(void *ptr)
{
	struct cv10_device *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
	jclass cls = cv10_load_java_class(env, context, CV10_KIT_TRACKING_SERVICE);
	if (jni_error(env) || !cls) goto done;
	jmethodID read = (*env)->GetStaticMethodID(env, cls, "readPose", "([F)J");
	if (!read) goto done;
	jfloatArray buffer = (*env)->NewFloatArray(env, 7);
	if (!buffer) goto done;

	int64_t previous = 0;
	while (os_thread_helper_is_running(&d->kit_worker)) {
		int64_t time_ns = (*env)->CallStaticLongMethod(env, cls, read, buffer);
		if (jni_error(env)) break;
		if (time_ns > previous) {
			float v[7];
			(*env)->GetFloatArrayRegion(env, buffer, 0, 7, v);
			if (jni_error(env)) break;
			struct xrt_space_relation relation = XRT_SPACE_RELATION_ZERO;
			relation.pose.position = (struct xrt_vec3){v[0], v[1], v[2]};
			relation.pose.orientation = (struct xrt_quat){v[3], v[4], v[5], v[6]};
			relation.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT |
			                          XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
			                          XRT_SPACE_RELATION_POSITION_VALID_BIT |
			                          XRT_SPACE_RELATION_POSITION_TRACKED_BIT;
			m_relation_history_push(d->kit_history, &relation, time_ns);
			previous = time_ns;
		} else if (time_ns == 0 && previous != 0) {
			m_relation_history_clear(d->kit_history);
			previous = 0;
		}
		os_nanosleep(10000000);
	}
done:
	m_relation_history_clear(d->kit_history);
	jni_error(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

static void *
cv10_worker(void *ptr)
{
	struct cv10_device *d = ptr;
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
		U_LOG_E("CV10 JNI context unavailable");
		return NULL;
	}
	jclass cls = cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10UsbReader");
	if (jni_error(env) || !cls) goto done;
	jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(Landroid/content/Context;)V");
	if (!ctor) goto done;
	jmethodID read = (*env)->GetMethodID(env, cls, "read", "([F)J");
	if (!read) goto done;
	jmethodID close = (*env)->GetMethodID(env, cls, "close", "()V");
	if (!close) goto done;
	jfloatArray output = (*env)->NewFloatArray(env, 7);
	if (!output) goto done;
	jobject reader = (*env)->NewObject(env, cls, ctor, context);
	if (jni_error(env) || !reader) goto done;
	jclass sim = cv10_load_java_class(env, context, "org.freedesktop.monado.openxr_runtime.Cv10SimulationSettings");
	jmethodID head_sample = jni_error(env) || !sim ? NULL :
	    (*env)->GetStaticMethodID(env, sim, "headSample", "(Landroid/content/Context;JFFFF)F");
	jni_error(env);

	int64_t previous = 0, offset = 0, last_mapped = 0, last_log = 0;
	int64_t last_calibration_sample = 0;
	unsigned long long sample_count = 0;
	float peak_rad_s = 0;
	while (os_thread_helper_is_running(&d->worker)) {
		int64_t sample_ns = (*env)->CallLongMethod(env, reader, read, output);
		if (jni_error(env)) break;
		if (sample_ns == 0) continue;
		if (sample_ns < 0 || (previous && (sample_ns <= previous || sample_ns - previous > 50000000))) {
			m_relation_history_clear(d->history);
			m_imu_3dof_reset(&d->fusion);
			previous = 0;
			last_mapped = 0;
			peak_rad_s = 0;
			last_log = 0;
			if (sample_ns < 0) {
				atomic_store_explicit(&d->wear_state, -1, memory_order_relaxed);
				continue;
			}
		}
		float values[7];
		(*env)->GetFloatArrayRegion(env, output, 0, 7, values);
		if (jni_error(env)) break;
		atomic_store_explicit(&d->wear_state, (int)values[6], memory_order_relaxed);
		const int64_t arrival = os_monotonic_get_ns();
		const int64_t observed_offset = arrival - sample_ns;
		// A USB arrival bounds sample time from above. Follow the low-latency
		// envelope, allowing gradual clock drift without integrating USB jitter.
		if (!previous || observed_offset < offset) offset = observed_offset;
		else {
			int64_t drift = (sample_ns - previous) / 1000;
			offset += observed_offset - offset < drift ? observed_offset - offset : drift;
		}
		int64_t mapped = sample_ns + offset;
		if (mapped <= last_mapped) mapped = last_mapped + 1;
		const struct xrt_vec3 accel = {values[0], values[1], values[2]};
		const struct xrt_vec3 gyro = {values[3], values[4], values[5]};
		// Feed the filter the monotonic mapped timestamp: a device clock reset
		// would otherwise move the internal filter FIFO backwards and trip its
		// ordering assertion after m_imu_3dof_reset.
		m_imu_3dof_update(&d->fusion, (uint64_t)mapped, &accel, &gyro);
		struct xrt_space_relation rel = XRT_SPACE_RELATION_ZERO;
		rel.pose.orientation = d->fusion.rot;
		math_quat_rotate_vec3(&rel.pose.orientation, &gyro, &rel.angular_velocity);
		rel.relation_flags = XRT_SPACE_RELATION_ORIENTATION_VALID_BIT | XRT_SPACE_RELATION_ORIENTATION_TRACKED_BIT |
		                     XRT_SPACE_RELATION_ANGULAR_VELOCITY_VALID_BIT | XRT_SPACE_RELATION_POSITION_VALID_BIT;
		m_relation_history_push(d->history, &rel, mapped);
		if (head_sample && !d->use_kit && arrival - last_calibration_sample >= 20000000) {
			struct xrt_quat q = rel.pose.orientation;
			jfloat height = (*env)->CallStaticFloatMethod(env, sim, head_sample, context, (jlong)mapped,
			                                            (jdouble)q.x, (jdouble)q.y, (jdouble)q.z, (jdouble)q.w);
			if (jni_error(env)) head_sample = NULL;
			else atomic_store_explicit(&d->eye_height, height, memory_order_relaxed);
			last_calibration_sample = arrival;
		}
		if (!previous) U_LOG_I("CV10 3DoF tracking initialized from USB, first mapped sample %lld ns", (long long)mapped);
		sample_count++;
		float speed = sqrtf(gyro.x*gyro.x + gyro.y*gyro.y + gyro.z*gyro.z);
		if (speed > peak_rad_s) peak_rad_s = speed;
		if (arrival - last_log >= 2000000000) {
			U_LOG_I("CV10 USB pose samples=%llu q_xyzw=(%.4f,%.4f,%.4f,%.4f) "
			        "gyro_rad_s=(%.3f,%.3f,%.3f) peak_rad_s=%.3f",
			        sample_count, rel.pose.orientation.x, rel.pose.orientation.y, rel.pose.orientation.z,
			        rel.pose.orientation.w, gyro.x, gyro.y, gyro.z, peak_rad_s);
			last_log = arrival;
			peak_rad_s = 0;
		}
		previous = sample_ns;
		last_mapped = mapped;
	}
	(*env)->CallVoidMethod(env, reader, close);
done:
	atomic_store_explicit(&d->wear_state, -1, memory_order_relaxed);
	jni_error(env);
	(*vm)->DetachCurrentThread(vm);
	return NULL;
}

static xrt_result_t
cv10_pose(struct xrt_device *xdev, enum xrt_input_name name, int64_t at_ns, struct xrt_space_relation *out)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	*out = (struct xrt_space_relation)XRT_SPACE_RELATION_ZERO;
	out->pose.orientation.w = 1;
	if (name != XRT_INPUT_GENERIC_HEAD_POSE) return XRT_ERROR_INPUT_UNSUPPORTED;
	int64_t latest = 0;
	struct xrt_space_relation last;
	int64_t now = os_monotonic_get_ns();
	if (d->kit_history && m_relation_history_get_latest(d->kit_history, &latest, &last) && now - latest <= 250000000) {
		*out = last;
		if (at_ns < latest) {
			struct xrt_space_relation historic;
			if (m_relation_history_get(d->kit_history, at_ns, &historic) != M_RELATION_HISTORY_RESULT_INVALID) {
				*out = historic;
			}
		}
		return XRT_SUCCESS;
	}
	if (!m_relation_history_get_latest(d->history, &latest, &last) || now - latest > 250000000)
		return XRT_SUCCESS;
	// Cap prediction even if a client requests a distant future pose.
	int64_t query = at_ns > latest + 50000000 ? latest + 50000000 : at_ns;
	if (m_relation_history_get(d->history, query, out) != M_RELATION_HISTORY_RESULT_INVALID) {
		if (d->kit_history) {
			out->relation_flags &= ~XRT_SPACE_RELATION_POSITION_VALID_BIT;
		} else {
			float eye_height = atomic_load_explicit(&d->eye_height, memory_order_relaxed);
			// Cv10SimulationSettings.headSample returns negative height for a fixed head origin.
			if (eye_height < 0.0f) {
				out->pose.position = (struct xrt_vec3){0, -eye_height, 0};
			} else {
				cv10_head_model_apply(eye_height, out);
			}
		}
	}
	return XRT_SUCCESS;
}

static void
cv10_destroy(struct xrt_device *xdev)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	if (d->kit_history) {
		os_thread_helper_destroy(&d->kit_worker);
		m_relation_history_destroy(&d->kit_history);
	}
	os_thread_helper_destroy(&d->worker);
	m_relation_history_destroy(&d->history);
	m_imu_3dof_close(&d->fusion);
	u_device_free(xdev);
}

static void
cv10_read_eye_calibration(JNIEnv *env, jintArray array, struct cv10_eye_calibration *field)
{
	if (!array) return;
	jsize count = (*env)->GetArrayLength(env, array);
	int side = count == 18 ? 3 : count == 50 ? 5 : 0;
	if (!side) return;
	(*env)->GetIntArrayRegion(env, array, 0, count, field->offsets);
	if (jni_error(env)) return;
	int step = 260 / (side - 1);
	for (int i = 0; i < count; ++i) {
		int value = field->offsets[i];
		if (value < -80 || value > 80 || (i / 2 % side > 0 && abs(value - field->offsets[i - 2]) > step) ||
		    (i / 2 >= side && abs(value - field->offsets[i - 2 * side]) > step)) return;
	}
	field->side = side;
}

static void
cv10_load_eye_calibration(struct cv10_eye_calibration *field)
{
	JavaVM *vm = (JavaVM *)android_globals_get_vm();
	jobject context = android_globals_get_context();
	JNIEnv *env = NULL;
	if (!vm || !context) return;
	bool attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
	if (attached && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return;
	if (env && (*env)->PushLocalFrame(env, 16) == JNI_OK) {
		jclass cls = cv10_load_java_class(env, context,
		    "org.freedesktop.monado.openxr_runtime.Cv10EyeCalibrationActivity");
		if (!jni_error(env) && cls) {
			jmethodID read = (*env)->GetStaticMethodID(env, cls, "readActiveOffsets", "(Landroid/content/Context;)[I");
			jintArray offsets = read ? (*env)->CallStaticObjectMethod(env, cls, read, context) : NULL;
			if (!jni_error(env)) cv10_read_eye_calibration(env, offsets, field);
		}
		(*env)->PopLocalFrame(env, NULL);
	}
	if (env) jni_error(env);
	if (attached) (*vm)->DetachCurrentThread(vm);
}

static float
cv10_mix(float a, float b, float t)
{
	return a + (b - a) * t;
}

static struct xrt_vec2
cv10_correct_eye_uv(const struct cv10_eye_calibration *field, uint32_t view, struct xrt_vec2 uv)
{
	if (!field->side) return uv;
	// Work in left-eye chart coordinates. Reflect the right eye horizontally.
	float chart_u = 0.5f + (uv.x - 0.5f) / cv10_chart_width * (view == 0 ? 1.0f : -1.0f);
	float chart_v = 0.5f + (uv.y - 0.5f) / cv10_chart_height;
	float u = chart_u, v = chart_v;
	const int last = field->side - 1;
	for (int i = 0; i < 56; ++i) {
		float x = fminf(1.0f, fmaxf(0.0f, u)) * last;
		float y = fminf(1.0f, fmaxf(0.0f, v)) * last;
		int col = x < last ? (int)x : last - 1;
		int row = y < last ? (int)y : last - 1;
		float tx = x - col, ty = y - row;
		tx = tx * tx * (3.0f - 2.0f * tx);
		ty = ty * ty * (3.0f - 2.0f * ty);
		const jint *top = field->offsets + 2 * (row * field->side + col);
		const jint *bottom = top + 2 * field->side;
		float dx = cv10_mix(cv10_mix(top[0], top[2], tx), cv10_mix(bottom[0], bottom[2], tx), ty) * 0.001f;
		float dy = cv10_mix(cv10_mix(top[1], top[3], tx), cv10_mix(bottom[1], bottom[3], tx), ty) * 0.001f;
		float next_u = chart_u - dx, next_v = chart_v - dy;
		bool converged = fmaxf(fabsf(next_u - u), fabsf(next_v - v)) < 1e-7f;
		u = next_u;
		v = next_v;
		if (converged) break;
	}
	uv.x += (u - chart_u) * cv10_chart_width * (view == 0 ? 1.0f : -1.0f);
	uv.y += (v - chart_v) * cv10_chart_height;
	return uv;
}

static void
cv10_sample_distortion(const struct cv10_eye_calibration *field, uint32_t view, float u, float v,
                       float angle_right, struct xrt_uv_triplet *out)
{
	// Halliday/CV10 optics from the stock P40 runtime. One panel pixel is 24 um.
	static const float radius_meters[3] = {0.01807f, 0.01800f, 0.01787f};
	static const float coefficients[] = {0.9989f, 0.3699f, -0.4853f, 2.306f, -3.277f, 1.604f};
	const float scale_at_unit_radius = 1.5165f;
	const float pixel_meters = cv10_eye_panel_meters / 1600.0f;

	// The compositor supplies eye-oriented UVs. OEM tangent directions use Y up.
	const float x = (u - 0.5f) * cv10_eye_panel_meters + (view == 0 ? pixel_meters : 0.0f);
	const float y = (0.5f - v) * cv10_eye_panel_meters + (view == 1 ? pixel_meters : 0.0f);
	const float distance_squared = x * x + y * y;
	const float uv_per_tangent = 0.5f / tanf(angle_right);
	struct xrt_vec2 *channels[] = {&out->r, &out->g, &out->b};

	for (int channel = 0; channel < 3; ++channel) {
		const float radius = radius_meters[channel];
		const float r_squared = distance_squared / (radius * radius);
		float scale = coefficients[5];
		for (int power = 4; power >= 0; --power) {
			scale = coefficients[power] + r_squared * scale;
		}
		const float factor = uv_per_tangent * scale / (radius * scale_at_unit_radius);
		const struct xrt_vec2 uv = {0.5f + x * factor, 0.5f - y * factor};
		*channels[channel] = cv10_correct_eye_uv(field, view, uv);
	}
}

static xrt_result_t
cv10_compute_distortion(struct xrt_device *xdev, uint32_t view, float u, float v, struct xrt_uv_triplet *out)
{
	struct cv10_device *d = (struct cv10_device *)xdev;
	cv10_sample_distortion(&d->eye_calibration, view, u, v, xdev->hmd->distortion.fov[view].angle_right, out);
	return XRT_SUCCESS;
}

JNIEXPORT void JNICALL
Java_org_freedesktop_monado_ipc_MonadoImpl_fillCv10CalibrationPreview(JNIEnv *env, jclass cls, jintArray offsets,
                                                                    jobject vertices)
{
	(void)cls;
	enum { STEPS = 32, VERTEX_FLOATS = 8, FLOATS = 2 * (STEPS + 1) * (STEPS + 1) * VERTEX_FLOATS };
	float *output = (*env)->GetDirectBufferAddress(env, vertices);
	if (!output || (*env)->GetDirectBufferCapacity(env, vertices) < FLOATS * (jlong)sizeof(float)) return;
	struct cv10_eye_calibration field = {0};
	cv10_read_eye_calibration(env, offsets, &field);
	for (uint32_t eye = 0; eye < 2; ++eye) {
		for (int y = 0; y <= STEPS; ++y) {
			for (int x = 0; x <= STEPS; ++x) {
				float u = (float)x / STEPS, v = (float)y / STEPS;
				struct xrt_uv_triplet sample;
				cv10_sample_distortion(&field, eye, u, v, DEG_TO_RAD(cv10_fov_degrees / 2.0f), &sample);
				// The two physical panels are mounted with opposite quarter turns.
				*output++ = eye == 0 ? v - 1.0f : 1.0f - v;
				*output++ = eye == 0 ? 2.0f * u - 1.0f : 1.0f - 2.0f * u;
				*output++ = sample.r.x;
				*output++ = sample.r.y;
				*output++ = sample.g.x;
				*output++ = sample.g.y;
				*output++ = sample.b.x;
				*output++ = sample.b.y;
			}
		}
	}
}

static xrt_result_t
cv10_get_view_poses(struct xrt_device *xdev,
                    const struct xrt_vec3 *default_eye_relation,
                    int64_t at_ns,
                    enum xrt_view_type view_type,
                    uint32_t view_count,
                    struct xrt_space_relation *out_head_relation,
                    struct xrt_fov *out_fovs,
                    struct xrt_pose *out_poses)
{
	struct xrt_vec3 eye_relation = *default_eye_relation;
	const int ipd_mm = android_globals_get_cv10_ipd_mm();
	if (ipd_mm > 0) {
		eye_relation.x = (float)ipd_mm / 1000.0f;
	}

	return u_device_get_view_poses(xdev, &eye_relation, at_ns, view_type, view_count, out_head_relation, out_fovs,
	                               out_poses);
}

struct xrt_device *
cv10_device_create(void)
{
	struct cv10_device *d = U_DEVICE_ALLOCATE(struct cv10_device, U_DEVICE_ALLOC_HMD | U_DEVICE_ALLOC_TRACKING_NONE, 2, 0);
	if (!d) return NULL;
	struct xrt_device *xdev = &d->base;
	xdev->name = XRT_DEVICE_GENERIC_HMD;
	xdev->device_type = XRT_DEVICE_TYPE_HMD;
	snprintf(xdev->str, sizeof(xdev->str), "Huawei VR Glass CV10 (USB IMU)");
	snprintf(xdev->serial, sizeof(xdev->serial), "Huawei-CV10-USB");
	u_device_populate_function_pointers(xdev, cv10_pose, cv10_destroy);
	xdev->get_view_poses = cv10_get_view_poses;
	xdev->get_visibility_mask = u_device_get_visibility_mask;
	xdev->inputs[0].name = XRT_INPUT_GENERIC_HEAD_POSE;
	xdev->inputs[1].name = XRT_INPUT_GENERIC_HEAD_DETECT;
	xdev->inputs[1].active = false;
	xdev->supported.presence = true;
	xdev->update_inputs = cv10_update_inputs;
	atomic_init(&d->wear_state, -1);
	xdev->supported.orientation_tracking = true;
	xdev->supported.position_tracking = false;
	// The simulated pose already has floor-relative height, so there is no nominal origin lift.
	u_tracking_origin_init(xdev->tracking_origin, XRT_TRACKING_TYPE_OTHER, "Huawei CV10 IMU");
	atomic_init(&d->eye_height, CV10_DEFAULT_EYE_HEIGHT_M);
	cv10_load_eye_calibration(&d->eye_calibration);
	U_LOG_I("CV10 eye-point calibration: %d control points per axis", d->eye_calibration.side);
	d->use_kit = cv10_kit_mode("trackingRequested");
	xdev->hmd->view_count = 2;
	// The stock CV10 runtime reports a symmetric 95-degree field of view for each eye.
	const struct u_device_simple_info optics = {
	    .display = {3200, 1600, 2.0f * cv10_eye_panel_meters, cv10_eye_panel_meters},
	    .lens_horizontal_separation_meters = cv10_eye_panel_meters,
	    .lens_vertical_position_meters = cv10_eye_panel_meters / 2.0f,
	    .fov = {DEG_TO_RAD(cv10_fov_degrees), DEG_TO_RAD(cv10_fov_degrees)},
	};
	if (!u_device_setup_split_side_by_side(xdev, &optics)) { u_device_free(xdev); return NULL; }
	xdev->hmd->views[0].rot = u_device_rotation_left;
	xdev->hmd->views[1].rot = u_device_rotation_right;
	xdev->hmd->screens[0].nominal_frame_interval_ns = 11111111;
	// The panel mode is negotiated by the phone (90 Hz on Fold7, 70 Hz on Beam Pro), so follow
	// the actual CV10 display instead of a fixed 90 Hz.
	const float refresh_rate =
	    android_custom_surface_get_cv10_refresh_rate(android_globals_get_vm(), android_globals_get_context());
	if (isfinite(refresh_rate) && refresh_rate > 0.0f) {
		xdev->hmd->screens[0].nominal_frame_interval_ns = time_s_to_ns(1.0f / refresh_rate);
	}
	xdev->compute_distortion = cv10_compute_distortion;
	xdev->hmd->distortion.models = XRT_DISTORTION_MODEL_COMPUTE;
	xdev->hmd->distortion.preferred = XRT_DISTORTION_MODEL_COMPUTE;
	u_distortion_mesh_fill_in_compute(xdev);
	if (os_thread_helper_init(&d->worker) != 0) { u_device_free(xdev); return NULL; }
	m_imu_3dof_init(&d->fusion, M_IMU_3DOF_USE_GRAVITY_DUR_20MS);
	m_relation_history_create(&d->history);
	if (!d->history || os_thread_helper_start(&d->worker, cv10_worker, d) != 0) {
		cv10_destroy(xdev);
		return NULL;
	}
	if (d->use_kit && os_thread_helper_init(&d->kit_worker) == 0) {
		m_relation_history_create(&d->kit_history);
		if (d->kit_history && os_thread_helper_start(&d->kit_worker, cv10_kit_worker, d) == 0) {
			xdev->supported.position_tracking = true;
			u_tracking_origin_init(xdev->tracking_origin, XRT_TRACKING_TYPE_EXTERNAL_SLAM, "Huawei CV10 locator");
		} else {
			os_thread_helper_destroy(&d->kit_worker);
			m_relation_history_destroy(&d->kit_history);
		}
	}
	return xdev;
}
