// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import org.freedesktop.monado.android_common.Cv10UsbAccess
import org.freedesktop.monado.auxiliary.MonadoView
import java.io.File
import java.io.IOException
import kotlin.math.abs
import org.freedesktop.monado.openxr_runtime.R.string as S

internal object Cv10Compatibility {
    enum class Status(val label: Int) {
        PASS(S.cv10_compat_pass),
        PENDING(S.cv10_compat_pending),
        ACTION(S.cv10_compat_action),
        UNSUPPORTED(S.cv10_compat_unsupported)
    }

    data class Check(val title: Int, val status: Status, val detail: String)
    data class Report(val summary: Int, val checks: List<Check>, val canAuthorizeUsb: Boolean)

    /** Reserve the automatic page once per installation. An older APK has no marker on update. */
    @Suppress("DEPRECATION")
    fun claimFirstLaunch(context: Context): Boolean {
        val marker = File(context.noBackupFilesDir, "cv10-compatibility-first-launch")
        if (marker.exists()) return false
        val info = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        if (info.firstInstallTime <= 0 || info.lastUpdateTime <= 0) return false
        return try {
            // lastUpdateTime is shared by profiles, while firstInstallTime can be per profile.
            marker.createNewFile() && info.lastUpdateTime <= info.firstInstallTime
        } catch (_: IOException) {
            false
        }
    }

    fun inspect(
        context: Context,
        dpSourceAdvertised: Boolean,
        brokerChecked: Boolean,
        brokerInstalled: Boolean,
        activeRuntime: String?
    ): Report {
        val pm = context.packageManager
        val usb = context.getSystemService(UsbManager::class.java)
        val glass = Cv10UsbAccess.find(usb)
        val usbGranted = glass != null && usb?.hasPermission(glass) == true
        val usbHost = glass != null || pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST) ||
            usb?.deviceList?.isNotEmpty() == true

        // A matching mode alone can belong to a different display. Require the CV10 EDID
        // identity or the corresponding USB enumeration before using the runtime's fallback.
        val panel = MonadoView.findCv10(context)?.takeIf {
            it.isValid && (MonadoView.hasCv10DisplayIdentity(it) || glass != null)
        }
        val checks = mutableListOf(displayPort(context, panel, glass != null, dpSourceAdvertised))
        checks += when {
            !usbHost -> check(context, S.cv10_compat_usb, Status.UNSUPPORTED, S.cv10_compat_usb_no_host)
            glass == null -> check(context, S.cv10_compat_usb, Status.PENDING, S.cv10_compat_usb_no_glass)
            !usbGranted -> check(context, S.cv10_compat_usb, Status.ACTION, S.cv10_compat_usb_permission)
            else -> check(context, S.cv10_compat_usb, Status.PASS, S.cv10_compat_usb_ready)
        }
        checks += timing(context, panel)
        checks += platform(context)
        checks += graphics(context)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val overlay = Settings.canDrawOverlays(context)
            checks += check(
                context, S.cv10_compat_window, if (overlay) Status.PASS else Status.ACTION,
                if (overlay) S.cv10_compat_window_ready else S.cv10_compat_window_needed
            )
        }
        checks += when {
            !brokerChecked -> check(context, S.cv10_compat_runtime, Status.PENDING, S.cv10_compat_runtime_checking)
            activeRuntime == context.packageName ->
                check(context, S.cv10_compat_runtime, Status.PASS, S.cv10_compat_runtime_selected)
            !brokerInstalled ->
                check(context, S.cv10_compat_runtime, Status.ACTION, S.cv10_compat_runtime_install)
            activeRuntime == null ->
                check(context, S.cv10_compat_runtime, Status.ACTION, S.cv10_compat_runtime_select)
            else -> check(
                context, S.cv10_compat_runtime, Status.ACTION, S.cv10_compat_runtime_other, activeRuntime
            )
        }
        val summary = when {
            checks.any { it.status == Status.UNSUPPORTED } -> S.cv10_compat_summary_unsupported
            checks.any { it.status == Status.ACTION } -> S.cv10_compat_summary_action
            checks.any { it.status == Status.PENDING } -> S.cv10_compat_summary_pending
            else -> S.cv10_compat_summary_ready
        }
        return Report(summary, checks, glass != null && !usbGranted)
    }

    private fun displayPort(context: Context, panel: Display?, glassPresent: Boolean, localSource: Boolean): Check {
        if (panel != null) {
            val detail = if (MonadoView.hasCv10DisplayIdentity(panel)) S.cv10_compat_dp_connected
                else S.cv10_compat_dp_matched
            return check(context, S.cv10_compat_dp, Status.PASS, detail)
        }
        if (glassPresent) {
            val detail = if (localSource) S.cv10_compat_dp_usb_only_source else S.cv10_compat_dp_usb_only
            return check(context, S.cv10_compat_dp, Status.ACTION, detail)
        }
        val detail = if (localSource) S.cv10_compat_dp_source else S.cv10_compat_dp_unknown
        return check(context, S.cv10_compat_dp, Status.PENDING, detail)
    }

    private fun timing(context: Context, panel: Display?): Check {
        val title = S.cv10_compat_mode
        if (panel == null) return check(context, title, Status.PENDING, S.cv10_compat_mode_wait)
        val current = panel.mode
        val label = formatMode(context, current)
        if (isCv10Timing(current)) return Check(title, Status.PASS, label)
        val available = panel.supportedModes.filter(::isCv10Timing).maxByOrNull { it.refreshRate }
        return if (available != null) {
            check(context, title, Status.ACTION, S.cv10_compat_mode_available, label, formatMode(context, available))
        } else {
            check(context, title, Status.ACTION, S.cv10_compat_mode_unavailable, label)
        }
    }

    private fun isCv10Timing(mode: Display.Mode): Boolean = mode.physicalWidth == 3200 &&
        mode.physicalHeight == 1600 && (abs(mode.refreshRate - 90f) < 0.5f || abs(mode.refreshRate - 70f) < 0.5f)

    private fun formatMode(context: Context, mode: Display.Mode): String = context.getString(
        S.cv10_compat_mode_format, mode.physicalWidth, mode.physicalHeight, mode.refreshRate
    )

    private fun platform(context: Context): Check {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" }
        val api = Build.VERSION.SDK_INT
        val supported = abi != null && api >= context.applicationInfo.minSdkVersion
        return check(
            context, S.cv10_compat_platform, if (supported) Status.PASS else Status.UNSUPPORTED,
            if (supported) S.cv10_compat_platform_ready else S.cv10_compat_platform_needed,
            api, abi ?: Build.SUPPORTED_ABIS.joinToString()
        )
    }

    private fun graphics(context: Context): Check {
        val feature = context.packageManager.systemAvailableFeatures.firstOrNull {
            it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
        }
        val version = feature?.version ?: 0
        if (version <= 0) {
            return check(context, S.cv10_compat_graphics, Status.PENDING, S.cv10_compat_graphics_unknown)
        }
        val major = (version shr 22) and 0x7f
        val minor = (version shr 12) and 0x3ff
        return check(
            context, S.cv10_compat_graphics, if (major >= 1) Status.PASS else Status.UNSUPPORTED,
            S.cv10_compat_graphics_version, major, minor
        )
    }

    private fun check(context: Context, title: Int, status: Status, detail: Int, vararg args: Any): Check =
        Check(title, status, context.getString(detail, *args))
}
