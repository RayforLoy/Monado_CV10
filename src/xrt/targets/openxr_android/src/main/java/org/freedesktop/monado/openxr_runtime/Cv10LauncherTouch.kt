// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import kotlin.math.abs

/** Recognizes launcher navigation gestures on the portrait phone surface. */
internal class Cv10LauncherTouch(
    private val view: View,
    private val onConfirm: () -> Unit,
    private val onBack: () -> Unit,
    private val onHome: () -> Unit,
    private val onRecenter: () -> Unit,
    private val onPage: (Int) -> Unit,
) : View.OnTouchListener {
    private val density = view.resources.displayMetrics.density

    private enum class Zone { POINTER, LEFT, RIGHT, RECENTER, SYSTEM }

    internal data class GestureRegions(
        val leftInset: Float,
        val rightInset: Float,
        val topInset: Float,
        val bottomInset: Float,
        val width: Float,
        val height: Float,
    )

    private var finger = MotionEvent.INVALID_POINTER_ID
    private var zone = Zone.POINTER
    private var downX = 0f
    private var downY = 0f
    private var pointerMoved = false
    private var homeStart = 0L
    private var homeLongPressed = false
    private var backPressed = false
    private val finishHomePress = Runnable {
        if (homeStart != 0L) {
            homeLongPressed = true
            recenter()
        }
    }

    private fun recenter() {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onRecenter()
    }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelTouch()
                downX = event.x
                downY = event.y
                zone = zoneFor(downX, downY)
                if (zone == Zone.SYSTEM) return true
                finger = event.getPointerId(0)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(finger)
                if (index < 0) return true
                updateTouch(event.getX(index), event.getY(index), event.eventTime)
            }
            MotionEvent.ACTION_UP -> {
                if (event.getPointerId(0) != finger) return true
                updateTouch(event.x, event.y, event.eventTime)
                when (zone) {
                    Zone.RECENTER -> if (homeStart != 0L && !homeLongPressed) {
                        if (event.eventTime - homeStart >= Cv10ControllerLauncherInput.HOME_HOLD_MILLIS) {
                            recenter()
                        } else {
                            onHome()
                        }
                    }
                    Zone.LEFT, Zone.RIGHT -> if (backPressed) onBack()
                    Zone.POINTER -> {
                        val duration = event.eventTime - event.downTime
                        if (!pointerMoved && duration < ViewConfiguration.getLongPressTimeout()) {
                            // Standard Android also delivers legitimate taps with no MOVE.
                            if (!v.performClick()) onConfirm()
                        } else {
                            val regions = gestureRegions()
                            val dx = (event.x - downX) / (0.90f * regions.width)
                            val dy = (event.y - downY) / (0.90f * regions.height)
                            if (dx * dx + dy * dy >= 0.04f && abs(dx) > abs(dy)) {
                                onPage(if (dx < 0) 1 else -1)
                            }
                        }
                    }
                    Zone.SYSTEM -> Unit
                }
                cancelTouch()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        return true
    }

    fun gestureRegions(): GestureRegions {
        val windowInsets = view.rootWindowInsets
        @Suppress("DEPRECATION")
        val systemInsets = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                windowInsets?.getInsets(WindowInsets.Type.systemGestures())
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> windowInsets?.systemGestureInsets
            else -> null
        }
        @Suppress("DEPRECATION")
        val mandatoryBottom = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                windowInsets?.getInsets(WindowInsets.Type.mandatorySystemGestures())?.bottom ?: 0
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                windowInsets?.mandatorySystemGestureInsets?.bottom ?: 0
            else -> 0
        }
        val bottomGap = (maxOf(systemInsets?.bottom ?: 0, mandatoryBottom) + 8 * density)
            .coerceAtLeast(24 * density)
        val left = (systemInsets?.left ?: 0).toFloat()
        val right = (systemInsets?.right ?: 0).toFloat()
        val top = (systemInsets?.top ?: 0).toFloat()
        return GestureRegions(
            leftInset = left,
            rightInset = right,
            topInset = top,
            bottomInset = bottomGap,
            width = (view.width - left - right).coerceAtLeast(1f),
            height = (view.height - top - bottomGap).coerceAtLeast(1f),
        )
    }

    private fun zoneFor(x: Float, y: Float): Zone {
        val regions = gestureRegions()
        val fromRight = view.width - x
        val fromBottom = view.height - y
        return when {
            fromBottom < regions.bottomInset || y < regions.topInset || x < regions.leftInset ||
                fromRight < regions.rightInset -> Zone.SYSTEM
            fromBottom <= regions.bottomInset + 0.10f * regions.height -> Zone.RECENTER
            x < regions.leftInset + 0.05f * regions.width -> Zone.LEFT
            fromRight < regions.rightInset + 0.05f * regions.width -> Zone.RIGHT
            else -> Zone.POINTER
        }
    }

    private fun updateTouch(x: Float, y: Float, eventTime: Long) {
        val dx = x - downX
        val dy = y - downY
        when (zone) {
            Zone.POINTER -> pointerMoved = pointerMoved || abs(dx) >= 5f || abs(dy) >= 5f
            Zone.RECENTER -> if (homeStart == 0L && -dy >= 40f && -dy > abs(dx)) {
                homeStart = eventTime
                view.postDelayed(finishHomePress, Cv10ControllerLauncherInput.HOME_HOLD_MILLIS)
            }
            Zone.LEFT -> backPressed = backPressed || dx >= 40f && dx > abs(dy)
            Zone.RIGHT -> backPressed = backPressed || -dx >= 40f && -dx > abs(dy)
            Zone.SYSTEM -> Unit
        }
    }

    fun cancelTouch() {
        finger = MotionEvent.INVALID_POINTER_ID
        pointerMoved = false
        homeStart = 0
        homeLongPressed = false
        backPressed = false
        view.removeCallbacks(finishHomePress)
    }
}
