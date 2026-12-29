// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.cos

internal data class Cv10PhoneRotation(val x: Float, val y: Float, val z: Float, val w: Float) {
    operator fun times(b: Cv10PhoneRotation) = Cv10PhoneRotation(
        w*b.x + x*b.w + y*b.z - z*b.y,
        w*b.y - x*b.z + y*b.w + z*b.x,
        w*b.z + x*b.y - y*b.x + z*b.w,
        w*b.w - x*b.x - y*b.y - z*b.z,
    )
}

/** Resolves the phone's aim and grip from its sensor quaternion and last heading calibration. */
internal class Cv10PhoneOrientation {
    private val matrix = FloatArray(9)
    private val sensorQuaternion = FloatArray(4)
    private val rotationVector = FloatArray(4)
    private var worldFromSensor = enuToXr
    private var rotation = Surface.ROTATION_0

    var hasSample = false
        private set
    var armUsesTopEdge = false
        private set

    fun reset() {
        hasSample = false
    }

    /** Returns true when the sample starts a new calibration. */
    fun update(values: FloatArray, displayRotation: Int): Boolean {
        SensorManager.getQuaternionFromVector(sensorQuaternion, values) // Android orders this as WXYZ.
        val needsCenter = !hasSample || rotation != displayRotation
        hasSample = true
        rotation = displayRotation
        return needsCenter
    }

    /** Compute the rotation matrix and top-edge flag from the latest quaternion. */
    private fun computeMatrix() {
        // Only centering needs the matrix. Convert Android's WXYZ quaternion to a rotation vector.
        rotationVector[0] = sensorQuaternion[1]
        rotationVector[1] = sensorQuaternion[2]
        rotationVector[2] = sensorQuaternion[3]
        rotationVector[3] = sensorQuaternion[0]
        SensorManager.getRotationMatrixFromVector(matrix, rotationVector)

        val top = if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) 0 else 1
        // Use the top edge of a flat phone and the back of an upright phone.
        armUsesTopEdge = abs(matrix[top + 6]) < abs(matrix[8])
    }

    /**
     * First-sample alignment: keep the phone's current direction instead of
     * snapping the laser to the view forward. The yaw offset is zero, so the
     * laser follows the phone in its sensor frame. Pitch and roll stay
     * gravity-referenced; a long-press Home recenter can redefine the
     * forward reference at any time.
     */
    fun alignInitial() {
        if (!hasSample) return
        computeMatrix()
        worldFromSensor = enuToXr
    }

    fun center(heading: Float) {
        if (!hasSample) return
        computeMatrix()

        val top = if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) 0 else 1
        val axis = if (armUsesTopEdge) top else 2
        val sign = if (armUsesTopEdge && rotation != Surface.ROTATION_90 && rotation != Surface.ROTATION_180) 1f else -1f
        // The device's +Y is the physical top in natural orientation, even if the pad UI is rotated.
        // Near vertical its azimuth is unstable, so use the more horizontal reference selected above.
        val centerAzimuth = if (hypot(matrix[1], matrix[4]) >= MIN_TOP_HEADING_PROJECTION) {
            atan2(-matrix[1], matrix[4])
        } else {
            atan2(-(sign * matrix[axis]), sign * matrix[axis + 3])
        }
        val halfYaw = (heading - centerAzimuth) * 0.5f
        val worldYaw = Cv10PhoneRotation(0f, sin(halfYaw), 0f, cos(halfYaw))
        worldFromSensor = worldYaw * enuToXr
    }

    /** World ENU -> XR (east/up/south), with a yaw-only calibration. */
    fun deviceRotation(): Cv10PhoneRotation {
        val sensor = Cv10PhoneRotation(sensorQuaternion[1], sensorQuaternion[2], sensorQuaternion[3], sensorQuaternion[0])
        return worldFromSensor * sensor
    }

    fun grip(device: Cv10PhoneRotation) = device * displayAxes[rotation]

    // OpenXR forward (-Z) points along the physical phone's longitudinal axis toward its top (+Y).
    fun aim(device: Cv10PhoneRotation) = device * forwardToTop

    private companion object {
        const val S = 0.70710678f
        const val MIN_TOP_HEADING_PROJECTION = 0.1f
        val enuToXr = Cv10PhoneRotation(-S, 0f, 0f, S)
        val forwardToTop = Cv10PhoneRotation(S, 0f, 0f, S)
        // Surface.ROTATION_0, 90, 180 and 270: portrait axes expressed in the device's natural axes.
        val displayAxes = arrayOf(Cv10PhoneRotation(0f, 0f, 0f, 1f), Cv10PhoneRotation(0f, 0f, S, S),
            Cv10PhoneRotation(0f, 0f, 1f, 0f), Cv10PhoneRotation(0f, 0f, -S, S))
    }
}
