// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <future>
#include <mutex>
#include <sys/ioctl.h>
#include <unistd.h>

#ifndef USBDEVFS_RESET
#define USBDEVFS_RESET _IO('U', 20)
#endif

extern "C" {
#include <libuvc/libuvc.h>
#include <libusb/libusb.h>
// UVCCamera's Android-compatible libuvc exposes uvc_init2 and uvc_get_device_with_fd.
uvc_error_t uvc_init2(uvc_context_t **ctx, struct libusb_context *usb_ctx, const char *usbfs);
uvc_error_t uvc_get_device_with_fd(uvc_context_t *ctx, uvc_device_t **device, int vid, int pid,
        const char *serial, int fd, int busnum, int devaddr);
}

namespace {
constexpr int FRAME_BYTES = 1280 * 481;
constexpr int WIDTH = 640;
constexpr int HEIGHT = 481;
constexpr int VID = 0x12d1;
constexpr int PID = 0x3a09;
constexpr int FPS = 45;

uvc_context_t *ctx = nullptr;
uvc_device_t *device = nullptr;
uvc_device_handle_t *handle = nullptr;
int wrappedFd = -1;
std::atomic<bool> running{false};
uint8_t latest[FRAME_BYTES];
bool hasLatest = false;
std::mutex mutex;

void receive(uvc_frame_t *frame, void *) {
    if (frame == nullptr || frame->data == nullptr || frame->data_bytes != FRAME_BYTES) return;
    std::lock_guard<std::mutex> lock(mutex);
    std::memcpy(latest, frame->data, FRAME_BYTES);
    hasLatest = true;
}

void release() {
    running = false;
    if (handle != nullptr) {
        // Stop on a helper thread: a wedged device never completes its
        // transfers, so uvc_stop_streaming can block forever joining the
        // streaming thread and deadlock the camera restart path. Only if
        // the stop actually hangs do we USBDEVFS_RESET (aborts transfers;
        // the whole device re-enumerates, HID included, and Java reopens
        // both sides). A healthy stop never touches the device.
        auto stopped = std::async(std::launch::async, []() { return uvc_stop_streaming(handle); });
        if (stopped.wait_for(std::chrono::seconds(2)) == std::future_status::timeout) {
            if (wrappedFd >= 0) {
                (void)::ioctl(wrappedFd, USBDEVFS_RESET, 0);
            }
            stopped.wait();
        }
    }
    if (handle != nullptr) uvc_close(handle);
    handle = nullptr;
    if (device != nullptr) uvc_unref_device(device);
    device = nullptr;
    if (ctx != nullptr) uvc_exit(ctx);
    ctx = nullptr;
    // The Java UsbDeviceConnection owns the fd; never close it here.
    wrappedFd = -1;
    std::lock_guard<std::mutex> lock(mutex);
    hasLatest = false;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitUvc_start(JNIEnv *, jclass, jint fd, jint busnum, jint devaddr) {
    release();
    if (fd < 0) return JNI_FALSE;
    wrappedFd = fd;
    uvc_error_t result = uvc_init2(&ctx, nullptr, "/dev/bus/usb");
    if (result != UVC_SUCCESS) { __android_log_print(ANDROID_LOG_ERROR, "Cv10KitUvc", "uvc_init2 failed %d", result); release(); return JNI_FALSE; }
    result = uvc_get_device_with_fd(ctx, &device, VID, PID, nullptr, wrappedFd, busnum, devaddr);
    if (result != UVC_SUCCESS || device == nullptr) { __android_log_print(ANDROID_LOG_ERROR, "Cv10KitUvc", "uvc_get_device_with_fd fd=%d bus=%d addr=%d failed %d", fd, busnum, devaddr, result); release(); return JNI_FALSE; }
    result = uvc_open(device, &handle);
    if (result != UVC_SUCCESS || handle == nullptr) { __android_log_print(ANDROID_LOG_ERROR, "Cv10KitUvc", "uvc_open failed %d", result); release(); return JNI_FALSE; }
    uvc_stream_ctrl_t control;
    std::memset(&control, 0, sizeof(control));
    result = uvc_get_stream_ctrl_format_size(handle, &control, UVC_FRAME_FORMAT_YUYV, WIDTH, HEIGHT, FPS);
    if (result != UVC_SUCCESS) { __android_log_print(ANDROID_LOG_ERROR, "Cv10KitUvc", "uvc_get_stream_ctrl_format_size failed %d", result); release(); return JNI_FALSE; }
    result = uvc_start_streaming(handle, &control, receive, nullptr, 0);
    if (result != UVC_SUCCESS) { __android_log_print(ANDROID_LOG_ERROR, "Cv10KitUvc", "uvc_start_streaming failed %d", result); release(); return JNI_FALSE; }
    running = true;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitUvc_poll(JNIEnv *env, jclass, jbyteArray output) {
    if (!running || output == nullptr || env->GetArrayLength(output) < FRAME_BYTES) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(mutex);
    if (!hasLatest) return JNI_FALSE;
    jbyte *destination = env->GetByteArrayElements(output, nullptr);
    if (destination == nullptr) return JNI_FALSE;
    std::memcpy(destination, latest, FRAME_BYTES);
    env->ReleaseByteArrayElements(output, destination, 0);
    hasLatest = false;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_freedesktop_monado_openxr_1runtime_Cv10KitUvc_stop(JNIEnv *, jclass) { release(); }
