// SPDX-License-Identifier: GPL-3.0-or-later
#include "cv10_device.h"
#include "cv10_controller.h"
#include "android/android_globals.h"
#include "util/u_device.h"
#include <stdio.h>
#include <string.h>

struct cv10_gamepad {
    struct xrt_device base;
    JavaVM *vm;
    jclass state;
    jmethodID read;
};

static const enum xrt_input_name names[] = {
    XRT_INPUT_XBOX_DPAD_UP_CLICK, XRT_INPUT_XBOX_DPAD_DOWN_CLICK,
    XRT_INPUT_XBOX_DPAD_LEFT_CLICK, XRT_INPUT_XBOX_DPAD_RIGHT_CLICK,
    XRT_INPUT_XBOX_MENU_CLICK, XRT_INPUT_XBOX_VIEW_CLICK, XRT_INPUT_XBOX_THUMBSTICK_LEFT_CLICK,
    XRT_INPUT_XBOX_THUMBSTICK_RIGHT_CLICK, XRT_INPUT_XBOX_SHOULDER_LEFT_CLICK, XRT_INPUT_XBOX_SHOULDER_RIGHT_CLICK,
    XRT_INPUT_XBOX_A_CLICK, XRT_INPUT_XBOX_B_CLICK, XRT_INPUT_XBOX_X_CLICK, XRT_INPUT_XBOX_Y_CLICK,
    XRT_INPUT_XBOX_THUMBSTICK_LEFT, XRT_INPUT_XBOX_THUMBSTICK_RIGHT,
    XRT_INPUT_XBOX_LEFT_TRIGGER_VALUE, XRT_INPUT_XBOX_RIGHT_TRIGGER_VALUE,
};

static JNIEnv *
get_env(JavaVM *vm, bool *attached)
{
    JNIEnv *env = NULL;
    *attached = false;
    if (!vm) return NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*vm)->AttachCurrentThread(vm,&env,NULL) != JNI_OK) return NULL;
    *attached = true;
    return env;
}

static xrt_result_t
update(struct xrt_device *dev)
{
    struct cv10_gamepad *pad = (struct cv10_gamepad *)dev;
    bool attached;
    JNIEnv *env = get_env(pad->vm,&attached);
    jint data[7] = {0};
    jlong changed = 0;
    if (env) {
        jintArray buffer = (*env)->NewIntArray(env,7);
        if (buffer) {
            changed = (*env)->CallStaticLongMethod(env,pad->state,pad->read,buffer);
            if (!(*env)->ExceptionCheck(env) && changed) (*env)->GetIntArrayRegion(env,buffer,0,7,data);
            (*env)->DeleteLocalRef(env,buffer);
        }
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); changed = 0; }
        if (attached) (*pad->vm)->DetachCurrentThread(pad->vm);
    }
    for (size_t i=0;i<ARRAY_SIZE(names);i++) {
        struct xrt_input *in=&dev->inputs[i];
        union xrt_input_value value={0};
        if (i<14) value.boolean=(data[0] & (1 << (i<10 ? i : i+2))) != 0;
        else if (i<16) {
            int a = i==14 ? 1 : 3;
            value.vec2=(struct xrt_vec2){data[a]/32767.f,data[a+1]/32767.f};
        } else value.vec1.x=data[i-11]/255.f;
        if (in->active != (changed!=0) || memcmp(&value,&in->value,sizeof(value))) in->timestamp=changed;
        in->value=value;
        in->active=changed!=0;
    }
    return XRT_SUCCESS;
}

static xrt_result_t
pose(struct xrt_device *dev, enum xrt_input_name name, int64_t at, struct xrt_space_relation *relation)
{
    return XRT_ERROR_INPUT_UNSUPPORTED;
}

static void
destroy(struct xrt_device *dev)
{
    struct cv10_gamepad *pad=(struct cv10_gamepad *)dev;
    bool attached;
    JNIEnv *env=get_env(pad->vm,&attached);
    if (env && pad->state) (*env)->DeleteGlobalRef(env,pad->state);
    if (attached) (*pad->vm)->DetachCurrentThread(pad->vm);
    u_device_free(dev);
}

struct xrt_device *
cv10_gamepad_create(struct xrt_device *head)
{
    struct cv10_gamepad *pad=U_DEVICE_ALLOCATE(struct cv10_gamepad,0,ARRAY_SIZE(names),0);
    if (!pad) return NULL;
    pad->vm=(JavaVM *)android_globals_get_vm();
    bool attached;
    JNIEnv *env=get_env(pad->vm,&attached);
    if (env) {
        jclass local=cv10_load_java_class(env,android_globals_get_context(),"org.freedesktop.monado.auxiliary.Cv10GamepadState");
        if (local) {
            pad->read=(*env)->GetStaticMethodID(env,local,"read","([I)J");
            pad->state=(*env)->NewGlobalRef(env,local);
            (*env)->DeleteLocalRef(env,local);
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (attached) (*pad->vm)->DetachCurrentThread(pad->vm);
    }
    if (!pad->read || !pad->state) { destroy(&pad->base); return NULL; }
    struct xrt_device *dev=&pad->base;
    dev->name=XRT_DEVICE_XBOX_CONTROLLER;
    dev->device_type=XRT_DEVICE_TYPE_GAMEPAD;
    dev->tracking_origin=head->tracking_origin;
    snprintf(dev->str,sizeof(dev->str),"CV10 Xbox gamepad");
    snprintf(dev->serial,sizeof(dev->serial),"CV10-PHONE-GAMEPAD");
    u_device_populate_function_pointers(dev,pose,destroy);
    dev->update_inputs=update;
    for (size_t i=0;i<ARRAY_SIZE(names);i++) { dev->inputs[i].name=names[i]; dev->inputs[i].active=false; }
    return dev;
}
