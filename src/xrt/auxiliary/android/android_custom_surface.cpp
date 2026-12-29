// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Implementation of native code for Android custom surface.
 * @author Rylie Pavlik <rylie.pavlik@collabora.com>
 * @author Lubosz Sarnecki <lubosz.sarnecki@collabora.com>
 * @ingroup aux_android
 */

#include "android_custom_surface.h"
#include "android_globals.h"
#include "android_load_class.hpp"

#include "xrt/xrt_config_android.h"
#include "util/u_logging.h"

#include "wrap/android.content.h"
#include "wrap/android.hardware.display.h"
#include "wrap/android.provider.h"
#include "wrap/android.view.h"
#include "wrap/android.graphics.h"
#include "org.freedesktop.monado.auxiliary.hpp"

#include <android/native_window_jni.h>
#include <stdexcept>

using wrap::android::content::Context;
using wrap::android::graphics::PixelFormat;
using wrap::android::hardware::display::DisplayManager;
using wrap::android::provider::Settings;
using wrap::android::view::Display;
using wrap::android::view::SurfaceHolder;
using wrap::android::view::WindowManager_LayoutParams;
using wrap::org::freedesktop::monado::auxiliary::MonadoView;
using xrt::auxiliary::android::loadClassFromRuntimeApk;

// xrGetDisplayRefreshRateFB can be called every frame. The wrapper keeps a global
// class reference and method IDs, so only open the runtime APK once per process.
// A failed initialization throws and can be retried on the next call.
static const jni::Class &
monado_view_class(void *context)
{
	static const auto &meta = [context]() -> MonadoView::Meta & {
		try {
			auto clazz = loadClassFromRuntimeApk((jobject)context, MonadoView::getFullyQualifiedTypeName());
			if (clazz.isNull()) {
				throw std::runtime_error("Could not load MonadoView from " XRT_ANDROID_PACKAGE);
			}
			auto &view = MonadoView::Meta::data((jclass)clazz.object().getHandle());
			if (view.clazz().getName() != MonadoView::getFullyQualifiedTypeName()) {
				throw std::runtime_error("Unexpected MonadoView class name");
			}
			return view;
		} catch (jni::NameResolutionException const &e) {
			// jnipp leaves NoSuchMethodError pending after a failed method lookup.
			jni::env()->ExceptionClear();
			throw std::runtime_error(e.what());
		}
	}();
	return meta.clazz();
}

struct android_custom_surface
{
	explicit android_custom_surface();
	~android_custom_surface();

	MonadoView monadoView{};
};


android_custom_surface::android_custom_surface() {}

android_custom_surface::~android_custom_surface()
{
	// Tell Java that native code is done with this.
	try {
		if (!monadoView.isNull()) {
			MonadoView::removeFromWindow(monadoView);
			monadoView.markAsDiscardedByNative();
		}
	} catch (std::exception const &e) {
		// Must catch and ignore any exceptions in the destructor!
		U_LOG_E("Failure while marking MonadoView as discarded: %s", e.what());
	}
}

struct android_custom_surface *
android_custom_surface_async_start(
    struct _JavaVM *vm, void *context, int32_t display_id, const char *surface_title, int32_t preferred_display_mode_id)
{
	if (!vm || !context) {
		return nullptr;
	}
	jni::init(vm);
	try {
		monado_view_class(context);
		std::unique_ptr<android_custom_surface> ret = std::make_unique<android_custom_surface>();

		Context ctx = Context((jobject)context);
		Context displayContext;
		int32_t type = 0;
		// Not focusable
		int32_t flags =
		    WindowManager_LayoutParams::FLAG_FULLSCREEN() | WindowManager_LayoutParams::FLAG_NOT_FOCUSABLE();

		if (android_globals_is_instance_of_activity(android_globals_get_vm(), context)) {
			displayContext = ctx;
			type = WindowManager_LayoutParams::TYPE_APPLICATION();
		} else {
			// Out of process mode, determine which display should be used.
			DisplayManager dm = DisplayManager(ctx.getSystemService(Context::DISPLAY_SERVICE()));
			Display display = dm.getDisplay(display_id);
			displayContext = ctx.createDisplayContext(display);
			type = WindowManager_LayoutParams::TYPE_APPLICATION_OVERLAY();
		}

		int32_t width = 0;
		int32_t height = 0;
		if (preferred_display_mode_id < 0) {
			preferred_display_mode_id = 0;
		} else if (preferred_display_mode_id > 0) {
			// Preferred display mode ID of 0 is used to indicate no preference in the layout params.
			// Display mode id is either 0-based or 1-based depending on the API
			width = MonadoView::getDisplayModeIdWidth(displayContext, display_id,
			                                          preferred_display_mode_id - 1);
			height = MonadoView::getDisplayModeIdHeight(displayContext, display_id,
			                                            preferred_display_mode_id - 1);
			if ((width == 0) || (height == 0)) {
				U_LOG_W("Invalid preferred display mode id %d. Use default", preferred_display_mode_id);
				preferred_display_mode_id = 0;
			} else {
				U_LOG_D("Setting mode id %d, width=%d, height=%d", preferred_display_mode_id, width,
				        height);
			}
		}

		auto lp = [&] {
			if (preferred_display_mode_id > 0) {
				// When specifying a preferred mode id, need to explicitly set the width/height as well
				return WindowManager_LayoutParams::construct(width, height, type, flags,
				                                             PixelFormat::OPAQUE());
			} else {
				return WindowManager_LayoutParams::construct(type, flags);
			}
		}();
		lp.setTitle(surface_title);
		ret->monadoView = MonadoView::attachToWindow(displayContext, ret.get(), lp);
		lp.object().set("preferredDisplayModeId", preferred_display_mode_id);

		return ret.release();
	} catch (std::exception const &e) {
		U_LOG_E(
		    "Could not start attaching our custom surface to activity: "
		    "%s",
		    e.what());
		return nullptr;
	}
}

void
android_custom_surface_destroy(struct android_custom_surface **ptr_custom_surface)
{
	if (ptr_custom_surface == NULL) {
		return;
	}
	struct android_custom_surface *custom_surface = *ptr_custom_surface;
	if (custom_surface == NULL) {
		return;
	}
	delete custom_surface;
	*ptr_custom_surface = NULL;
}

ANativeWindow *
android_custom_surface_wait_get_surface(struct android_custom_surface *custom_surface, uint64_t timeout_ms)
{
	SurfaceHolder surfaceHolder{};
	try {
		surfaceHolder = custom_surface->monadoView.waitGetSurfaceHolder(timeout_ms);

	} catch (std::exception const &e) {
		// do nothing right now.
		U_LOG_E(
		    "Could not wait for our custom surface: "
		    "%s",
		    e.what());
		return nullptr;
	}

	if (surfaceHolder.isNull()) {
		return nullptr;
	}
	auto surf = surfaceHolder.getSurface();
	if (surf.isNull()) {
		return nullptr;
	}
	return ANativeWindow_fromSurface(jni::env(), surf.object().makeLocalReference());
}

bool
android_custom_surface_get_display_metrics(struct _JavaVM *vm,
                                           void *context,
                                           struct xrt_android_display_metrics *out_metrics)
{
	if (!vm || !context || !out_metrics) {
		return false;
	}
	jni::init(vm);

	try {
		monado_view_class(context);

		jni::Object displayMetrics = MonadoView::getDisplayMetrics(Context((jobject)context));
		//! @todo implement non-deprecated codepath for api 30+
		float displayRefreshRate = MonadoView::getDisplayRefreshRate(Context((jobject)context));
		if (displayRefreshRate == 0.0) {
			U_LOG_W("Could not get refresh rate, returning 60hz");
			displayRefreshRate = 60.0f;
		}
		std::vector<float> supported_refresh_rates =
		    MonadoView::getSupportedRefreshRates(Context((jobject)context));

		struct xrt_android_display_metrics metrics = {
		    .width_pixels = displayMetrics.get<int>("widthPixels"),
		    .height_pixels = displayMetrics.get<int>("heightPixels"),
		    .density_dpi = displayMetrics.get<int>("densityDpi"),
		    .density = displayMetrics.get<float>("density"),
		    .scaled_density = displayMetrics.get<float>("scaledDensity"),
		    .xdpi = displayMetrics.get<float>("xdpi"),
		    .ydpi = displayMetrics.get<float>("ydpi"),
		    .refresh_rate = displayRefreshRate,
		    .refresh_rates = {},
		    .refresh_rate_count = (uint32_t)supported_refresh_rates.size(),
		};
		for (int i = 0; i < (int)metrics.refresh_rate_count; ++i) {
			metrics.refresh_rates[i] = supported_refresh_rates[i];
		}

		*out_metrics = metrics;

		return true;
	} catch (std::exception const &e) {
		U_LOG_E("Could not get display metrics: %s", e.what());
		return false;
	}
}

bool
android_custom_surface_can_create_window(struct _JavaVM *vm, void *context)
{
	if (!vm || !context) {
		return false;
	}
	jni::init(vm);
	try {
		Context ctx{(jobject)context};
		if (Settings::canDrawOverlays(ctx)) {
			return true;
		}
		const auto &view_class = monado_view_class(context);
		static const auto can_present =
		    view_class.getStaticMethod("canPresentOnCv10", "(Landroid/content/Context;)Z");
		return view_class.call<bool>(can_present, ctx.object());
	} catch (jni::NameResolutionException const &e) {
		jni::env()->ExceptionClear();
		U_LOG_E("Could not resolve presentation method: %s", e.what());
	} catch (std::exception const &e) {
		U_LOG_E("Could not check for the CV10 presentation display: %s", e.what());
	}
	return false;
}

float
android_custom_surface_get_display_refresh_rate(struct _JavaVM *vm, void *context)
{
	if (!vm || !context) {
		return 0.0f;
	}
	jni::init(vm);
	try {
		monado_view_class(context);
		return MonadoView::getDisplayRefreshRate(Context((jobject)context));
	} catch (std::exception const &e) {
		U_LOG_E("Could not get display refresh rate: %s", e.what());
		return 0;
	}
}

float
android_custom_surface_get_cv10_refresh_rate(struct _JavaVM *vm, void *context)
{
	if (!vm || !context) {
		return 0.0f;
	}
	jni::init(vm);
	try {
		const auto &view_class = monado_view_class(context);
		static const auto get_rate =
		    view_class.getStaticMethod("getCv10RefreshRate", "(Landroid/content/Context;)F");
		return view_class.call<float>(get_rate, Context((jobject)context).object());
	} catch (jni::NameResolutionException const &e) {
		jni::env()->ExceptionClear();
		U_LOG_W("Could not resolve refresh rate method: %s", e.what());
	} catch (std::exception const &e) {
		U_LOG_W("Could not get the CV10 display refresh rate: %s", e.what());
	}
	return 0.0f;
}
