// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * JNI facade for the native Mercury hand pipeline (Gate 2 Step 2).
 * Matches org.hvrg.handpointer.MercuryBridge in Monado_CV10's Android target.
 */

#include <jni.h>

#include <android/log.h>

#include <cstdint>
#include <string>

#include "mercury_hand_pipeline.hpp"

namespace {

constexpr const char *kTag = "MercuryHandJNI";

std::string
jstring_to_string(JNIEnv *env, jstring value)
{
	if (value == nullptr) {
		return {};
	}
	const char *chars = env->GetStringUTFChars(value, nullptr);
	if (chars == nullptr) {
		return {};
	}
	std::string result(chars);
	env->ReleaseStringUTFChars(value, chars);
	return result;
}

} // namespace

extern "C" JNIEXPORT jfloat JNICALL
Java_org_hvrg_handpointer_MercuryBridge_nativeValidateCalibration( //
    JNIEnv *env, jclass, jstring calibration_path)
{
	const std::string path = jstring_to_string(env, calibration_path);
	const float baseline = hvrg::mercury_validate_calibration(path);
	if (baseline > 0.0f) {
		__android_log_print(ANDROID_LOG_INFO, kTag, "calibration ok: baseline=%.5f m", baseline);
	} else {
		__android_log_print(ANDROID_LOG_WARN, kTag, "calibration validate failed (%d) for %s",
		                    static_cast<int>(baseline), path.c_str());
	}
	return baseline;
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_hvrg_handpointer_MercuryBridge_nativeCreate( //
    JNIEnv *env, jclass, jstring models_dir, jstring calibration_path, jboolean side_pinch)
{
	const std::string models = jstring_to_string(env, models_dir);
	const std::string calibration = jstring_to_string(env, calibration_path);
	const bool side = side_pinch == JNI_TRUE;
	auto *pipeline = new hvrg::MercuryHandPipeline();
	std::string error;
	if (!pipeline->init(models, calibration, side, &error)) {
		__android_log_print(ANDROID_LOG_ERROR, kTag, "create failed: %s", error.c_str());
		delete pipeline;
		return 0;
	}
	__android_log_print(ANDROID_LOG_INFO, kTag, "pipeline created (models=%s, side_pinch=%d)", models.c_str(),
	                    side ? 1 : 0);
	return reinterpret_cast<jlong>(pipeline);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_hvrg_handpointer_MercuryBridge_nativeProcess( //
    JNIEnv *env, jclass, jlong handle, jbyteArray frame_array, jfloatArray out_array, jlong timestamp_ns)
{
	if (handle == 0 || frame_array == nullptr || out_array == nullptr) {
		return -1;
	}
	auto *pipeline = reinterpret_cast<hvrg::MercuryHandPipeline *>(handle);
	if (env->GetArrayLength(out_array) < hvrg::MercuryHandPipeline::kOutSize ||
	    env->GetArrayLength(frame_array) != static_cast<jsize>(hvrg::MercuryHandPipeline::kFrameBytes)) {
		return -1;
	}

	jbyte *frame = env->GetByteArrayElements(frame_array, nullptr);
	if (frame == nullptr) {
		return -1;
	}
	float out[hvrg::MercuryHandPipeline::kOutSize];
	const int rc = pipeline->process(reinterpret_cast<const std::uint8_t *>(frame),
	                                 static_cast<std::size_t>(hvrg::MercuryHandPipeline::kFrameBytes),
	                                 static_cast<std::int64_t>(timestamp_ns), out);
	env->ReleaseByteArrayElements(frame_array, frame, JNI_ABORT);
	env->SetFloatArrayRegion(out_array, 0, hvrg::MercuryHandPipeline::kOutSize, out);
	return rc;
}

extern "C" JNIEXPORT void JNICALL
Java_org_hvrg_handpointer_MercuryBridge_nativeDestroy( //
    JNIEnv *, jclass, jlong handle)
{
	if (handle == 0) {
		return;
	}
	delete reinterpret_cast<hvrg::MercuryHandPipeline *>(handle);
}
