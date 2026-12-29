// SPDX-License-Identifier: GPL-3.0-or-later
//
// V4L2 frame source for the 6DoF kit's stereo locator.
//
// On some phones the Android Camera HAL does not expose the kit's UVC stereo
// camera (12D1:3A09) to Camera2, although the kernel's uvcvideo driver binds to
// it. This source reads the capture node directly through V4L2 instead. The
// stream is YUYV 640x481 as negotiated by the driver, i.e. 1280 bytes per row:
// two 640-pixel grey cameras side by side, plus a 1280-byte trailer row that
// carries the device timestamp, frame number and exposure.
//
// Because this path bypasses CameraService it is also not subject to the
// Android 11 restriction that denies camera access to foreground services that
// were started from the background.
#if defined(__ANDROID__) && defined(__aarch64__)
#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <linux/videodev2.h>

#include <android/log.h>

#define TAG "Cv10KitV4l2"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr int kWidth = 640;   // as negotiated: YUYV pairs, i.e. 1280 bytes per row
constexpr int kHeight = 481;  // 480 image rows plus the trailer row
constexpr unsigned kBuffers = 4;
constexpr int kPollMs = 500;

JavaVM *vm = nullptr;
jobject callback = nullptr;
jmethodID on_frame = nullptr;
jobject frame_buffer = nullptr;
pthread_t reader;
pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
bool running = false;
int fd = -1;
void *maps[kBuffers];
size_t map_sizes[kBuffers];
unsigned mapped = 0;

jclass
find_class(JNIEnv *env, const char *name)
{
	jclass local = env->FindClass(name);
	if (!local) {
		env->ExceptionClear();
		return nullptr;
	}
	jclass global = (jclass)env->NewGlobalRef(local);
	env->DeleteLocalRef(local);
	return global;
}

void
throw_io(JNIEnv *env, const char *message)
{
	char detail[512];
	snprintf(detail, sizeof(detail), "%s (%s)", message, strerror(errno));
	LOGE("%s", detail);
	jclass type = find_class(env, "java/io/IOException");
	if (!type) return;
	jmethodID constructor = env->GetMethodID(type, "<init>", "(Ljava/lang/String;)V");
	jstring text = env->NewStringUTF(detail);
	jobject error = (constructor && text) ? env->NewObject(type, constructor, text) : nullptr;
	bool failed = env->ExceptionCheck();
	if (text) env->DeleteLocalRef(text);
	env->DeleteGlobalRef(type);
	if (!failed && error) env->Throw((jthrowable)error);
}

void
report_failure(JNIEnv *env, const char *message)
{
	if (!callback || !on_frame) return;
	jclass type = find_class(env, "org/freedesktop/monado/openxr_runtime/Cv10KitV4l2$Frames");
	if (!type) return;
	jmethodID failure = env->GetMethodID(type, "onFailure", "(Ljava/lang/String;)V");
	env->DeleteGlobalRef(type);
	if (!failure) {
		env->ExceptionClear();
		return;
	}
	jstring text = env->NewStringUTF(message);
	if (text) env->CallVoidMethod(callback, failure, text);
	env->ExceptionClear();
	if (text) env->DeleteLocalRef(text);
}

void
unmap()
{
	for (unsigned i = 0; i < mapped; ++i) {
		if (maps[i] && maps[i] != MAP_FAILED) munmap(maps[i], map_sizes[i]);
		maps[i] = nullptr;
		map_sizes[i] = 0;
	}
	mapped = 0;
}

void *
reader_main(void *)
{
	JNIEnv *env = nullptr;
	if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
	enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	struct pollfd waiter = {fd, POLLIN, 0};
	const char *problem = nullptr;
	while (!problem) {
		pthread_mutex_lock(&lock);
		bool alive = running;
		pthread_mutex_unlock(&lock);
		if (!alive) break;
		waiter.revents = 0;
		int ready = poll(&waiter, 1, kPollMs);
		if (ready == 0) continue;
		if (ready < 0) {
			if (errno == EINTR) continue;
			problem = "The locator camera stream stopped (poll failed). Reconnect the kit.";
			break;
		}
		struct v4l2_buffer buffer;
		memset(&buffer, 0, sizeof(buffer));
		buffer.type = type;
		buffer.memory = V4L2_MEMORY_MMAP;
		if (ioctl(fd, VIDIOC_DQBUF, &buffer) < 0) {
			if (errno == EINTR) continue;
			pthread_mutex_lock(&lock);
			alive = running;
			pthread_mutex_unlock(&lock);
			if (alive) problem = "The locator camera stream stopped (dequeue failed). Reconnect the kit.";
			break;
		}
		size_t bytes = buffer.bytesused;
		void *samples = maps[buffer.index];
		bool keep = bytes > 0 && samples && on_frame && callback && frame_buffer;
		if (keep) {
			// Only the caller consumes the buffer, and it copies what it needs
			// before returning, so a single reused direct buffer is sufficient.
			jlong capacity = env->GetDirectBufferCapacity(frame_buffer);
			if (bytes > (size_t)capacity) bytes = (size_t)capacity;
			void *target = env->GetDirectBufferAddress(frame_buffer);
			memcpy(target, samples, bytes);
			jobject view = env->NewDirectByteBuffer(target, (jlong)bytes);
			if (view) {
				env->CallVoidMethod(callback, on_frame, view);
				env->DeleteLocalRef(view);
			}
			env->ExceptionClear();
		}
		if (ioctl(fd, VIDIOC_QBUF, &buffer) < 0) {
			problem = "The locator camera stream stopped (buffer requeue failed). Reconnect the kit.";
			break;
		}
	}
	ioctl(fd, VIDIOC_STREAMOFF, &type);
	if (problem) report_failure(env, problem);
	vm->DetachCurrentThread();
	return nullptr;
}

void
release_references(JNIEnv *env)
{
	if (callback) {
		env->DeleteGlobalRef(callback);
		callback = nullptr;
	}
	if (frame_buffer) {
		env->DeleteGlobalRef(frame_buffer);
		frame_buffer = nullptr;
	}
	on_frame = nullptr;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitV4l2_nativeFind(JNIEnv *env, jclass)
{
	// sysfs USB attributes are not readable by untrusted_app, so identify the node
	// through VIDIOC_QUERYCAP's card name instead of /sys/class/video4linux.
	for (unsigned index = 0; index < 64; ++index) {
		char node[64];
		snprintf(node, sizeof(node), "/dev/video%u", index);
		int probe = open(node, O_RDWR | O_NONBLOCK | O_CLOEXEC);
		if (probe < 0) {
			if (index < 8 || index >= 32) LOGI("nativeFind: %s open failed errno=%d (%s)", node, errno, strerror(errno));
			continue;
		}
		struct v4l2_capability capability;
		memset(&capability, 0, sizeof(capability));
		int qc = ioctl(probe, VIDIOC_QUERYCAP, &capability);
		bool match = qc == 0 && strstr((const char *)capability.card, "6DoF Gaming Kit") != nullptr;
		LOGI("nativeFind: %s opened, QUERYCAP=%d card='%s' match=%d", node, qc,
		     qc == 0 ? (const char *)capability.card : "?", match ? 1 : 0);
		close(probe);
		if (match) return env->NewStringUTF(node);
	}
	LOGE("nativeFind: no matching UVC capture node found");
	return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitV4l2_nativeStart(JNIEnv *env, jclass, jstring path, jobject sink)
{
	jboolean copy = false;
	const char *node = env->GetStringUTFChars(path, &copy);
	if (!node) return -1;
	fd = open(node, O_RDWR | O_NONBLOCK | O_CLOEXEC);
	env->ReleaseStringUTFChars(path, node);
	if (fd < 0) {
		throw_io(env, "Opening the locator's V4L2 capture node was denied. Grant camera permission and reconnect the kit.");
		return -1;
	}

	// The kit's UVC camera defaults to gain 64, which in normal room light is too
	// dark for the hand tracker's blob detector (the OEM HAL raises it). Increase
	// gain before streaming; exposure is fixed by the firmware and cannot be set.
	struct v4l2_control gain;
	memset(&gain, 0, sizeof(gain));
	gain.id = V4L2_CID_GAIN; // 0x00980913, range 16..255 on this sensor
	gain.value = 200;
	if (ioctl(fd, VIDIOC_S_CTRL, &gain) == 0) {
		LOGI("locator camera gain set to %d", gain.value);
	} else {
		LOGI("could not set locator camera gain (%s), using default", strerror(errno));
	}

	// Auto exposure alternates between a dark frame where the LED rings stand out and a bright
	// room frame where they are washed out, so the blob detector loses the rings every other
	// sample. Pin a short exposure so every frame sees the LEDs, as the OEM runtime does.
	struct v4l2_control manual;
	memset(&manual, 0, sizeof(manual));
	manual.id = V4L2_CID_EXPOSURE_AUTO;
	manual.value = V4L2_EXPOSURE_MANUAL;
	if (ioctl(fd, VIDIOC_S_CTRL, &manual) == 0) {
		LOGI("locator camera auto exposure disabled");
	} else {
		LOGI("could not disable locator auto exposure (%s)", strerror(errno));
	}

	struct v4l2_control exposure;
	memset(&exposure, 0, sizeof(exposure));
	exposure.id = V4L2_CID_EXPOSURE_ABSOLUTE;
	exposure.value = 50; // UVC unit is 100 us, i.e. 5 ms.
	char exposure_prop[PROP_VALUE_MAX] = {0};
	if (__system_property_get("debug.cv10.exposure", exposure_prop) > 0) {
		int requested = atoi(exposure_prop);
		if (requested > 0) exposure.value = requested;
	}
	if (ioctl(fd, VIDIOC_S_CTRL, &exposure) == 0) {
		LOGI("locator camera exposure set to %d", exposure.value);
	} else {
		LOGI("could not set locator exposure (%s), keeping the firmware value", strerror(errno));
	}

	struct v4l2_format format;
	memset(&format, 0, sizeof(format));
	format.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	format.fmt.pix.width = kWidth;
	format.fmt.pix.height = kHeight;
	format.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
	format.fmt.pix.field = V4L2_FIELD_ANY;
	if (ioctl(fd, VIDIOC_S_FMT, &format) < 0 || format.fmt.pix.width != kWidth || format.fmt.pix.height != kHeight ||
	    format.fmt.pix.bytesperline != 2 * kWidth) {
		throw_io(env, "The locator's V4L2 capture node rejected the 1280x481 grey format.");
		close(fd);
		fd = -1;
		return -1;
	}

	struct v4l2_requestbuffers request;
	memset(&request, 0, sizeof(request));
	request.count = kBuffers;
	request.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	request.memory = V4L2_MEMORY_MMAP;
	if (ioctl(fd, VIDIOC_REQBUFS, &request) < 0 || request.count == 0) {
		throw_io(env, "The locator's V4L2 capture node refused memory mapping.");
		close(fd);
		fd = -1;
		return -1;
	}
	size_t frame_bytes = (size_t)format.fmt.pix.bytesperline * kHeight;
	for (mapped = 0; mapped < request.count && mapped < kBuffers; ++mapped) {
		struct v4l2_buffer buffer;
		memset(&buffer, 0, sizeof(buffer));
		buffer.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
		buffer.memory = V4L2_MEMORY_MMAP;
		buffer.index = mapped;
		if (ioctl(fd, VIDIOC_QUERYBUF, &buffer) < 0) break;
		map_sizes[mapped] = buffer.length;
		maps[mapped] = mmap(nullptr, buffer.length, PROT_READ, MAP_SHARED, fd, buffer.m.offset);
		if (maps[mapped] == MAP_FAILED) {
			maps[mapped] = nullptr;
			break;
		}
	}
	if (mapped == 0) {
		throw_io(env, "Could not map the locator's V4L2 capture buffers.");
		unmap();
		close(fd);
		fd = -1;
		return -1;
	}
	for (unsigned i = 0; i < mapped; ++i) {
		struct v4l2_buffer buffer;
		memset(&buffer, 0, sizeof(buffer));
		buffer.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
		buffer.memory = V4L2_MEMORY_MMAP;
		buffer.index = i;
		ioctl(fd, VIDIOC_QBUF, &buffer);
	}

	env->GetJavaVM(&vm);
	jclass sink_class = env->GetObjectClass(sink);
	on_frame = env->GetMethodID(sink_class, "onFrame", "(Ljava/nio/ByteBuffer;)V");
	env->DeleteLocalRef(sink_class);
	if (!on_frame) {
		env->ExceptionClear();
		throw_io(env, "The V4L2 frame callback is missing onFrame(ByteBuffer).");
		unmap();
		close(fd);
		fd = -1;
		return -1;
	}
	callback = env->NewGlobalRef(sink);
	void *pixels = malloc(frame_bytes);
	jobject direct = pixels ? env->NewDirectByteBuffer(pixels, (jlong)frame_bytes) : nullptr;
	frame_buffer = direct ? env->NewGlobalRef(direct) : nullptr;
	if (direct) env->DeleteLocalRef(direct);
	if (!frame_buffer) {
		env->ExceptionClear();
		free(pixels);
		throw_io(env, "Could not allocate the V4L2 frame buffer.");
		release_references(env);
		unmap();
		close(fd);
		fd = -1;
		return -1;
	}

	enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	if (ioctl(fd, VIDIOC_STREAMON, &type) < 0) {
		throw_io(env, "The locator's V4L2 stream did not start. Reconnect the kit.");
		release_references(env);
		unmap();
		close(fd);
		fd = -1;
		return -1;
	}
	pthread_mutex_lock(&lock);
	running = true;
	pthread_mutex_unlock(&lock);
	if (pthread_create(&reader, nullptr, reader_main, nullptr) != 0) {
		ioctl(fd, VIDIOC_STREAMOFF, &type);
		release_references(env);
		unmap();
		close(fd);
		fd = -1;
		throw_io(env, "Could not start the V4L2 reader thread.");
		return -1;
	}
	LOGI("streaming %s: %zu bytes per frame, %u buffers", node, frame_bytes, mapped);
	return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitV4l2_nativeStop(JNIEnv *env, jclass)
{
	if (fd < 0 || !vm) return;
	pthread_mutex_lock(&lock);
	running = false;
	pthread_mutex_unlock(&lock);
	// STREAMOFF wakes a pending poll/DQBUF so the reader can observe the flag.
	enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	ioctl(fd, VIDIOC_STREAMOFF, &type);
	pthread_join(reader, nullptr);
	void *target = frame_buffer ? env->GetDirectBufferAddress(frame_buffer) : nullptr;
	release_references(env);
	free(target);
	unmap();
	close(fd);
	fd = -1;
	LOGI("stream stopped");
}
#endif
