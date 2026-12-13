// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Simple Application subclass.
 * @author Rylie Pavlik <rylie.pavlik@collabora.com>
 */
package org.freedesktop.monado.openxr_runtime;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import dagger.hilt.android.HiltAndroidApp;

/** Subclass required for Hilt usage. */
@HiltAndroidApp
public class MonadoOpenXrApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Load the APK's newer libc++_shared and OpenCV before anything else
        // in the process can dlopen the Huawei hand SDK's older STL copy
        // (files/cv10-6dof-hand-sdk/libc++_shared.so). Whichever copy loads
        // first wins the global STL symbol interposition; the SDK copy lacks
        // symbols OpenCV needs (basic_stringstream vtable), which made
        // OpenCV loading fail nondeterministically depending on load order.
        try {
            System.loadLibrary("c++_shared");
            org.opencv.android.OpenCVLoader.initLocal();
        } catch (UnsatisfiedLinkError | RuntimeException ignored) {
        }
        // Seamless connect: if the 6DoF locator camera is attached (and USB
        // permission was granted before), start tracking without any UI.
        // autoStart itself checks device presence + permission, so nothing
        // happens on devices without the kit.
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> Cv10KitTrackingService.autoStart(this), 2000);
    }
}
