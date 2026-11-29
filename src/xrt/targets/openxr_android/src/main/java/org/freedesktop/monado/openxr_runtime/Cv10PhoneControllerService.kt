// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import org.freedesktop.monado.auxiliary.Cv10ControllerActions as Action
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost
import org.freedesktop.monado.ipc.Cv10PhonePadLayout

/** The Monado runtime owns the phone IMU; the focused app supplies only pad button transitions. */
@Singleton
class Cv10PhoneControllerService @Inject constructor(@ApplicationContext private val context: Context) :
    Cv10PhonePadHost, SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val rotationSensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private var sensorThread: HandlerThread? = null
    private var logSensorTiming = false
    private var firstSensorNs = 0L
    private var sensorSamples = 0
    private var worstDeliveryNs = 0L
    private val orientation = Cv10PhoneOrientation()
    private var owner: Any? = null
    private var rotation = 0
    private var heading = 0f
    private var centerPitch = 0f
    private var centerEpoch = 0
    @Volatile private var pose: Pose? = null
    private var uiHeld = 0
    private val hardware = IntArray(2)
    private var held = 0
    private var latched = 0
    private var pulsing = 0
    private val pulseUntil = LongArray(30)
    private var right = true
    private var nextLayoutCheck = 0L
    private var oppositeButtons = false
    private data class Touch(val x: Float, val y: Float)
    @Volatile private var contact: Touch? = null

    @Synchronized override fun activate(client: Any, portraitRotation: Int): Boolean {
        if (portraitRotation !in Surface.ROTATION_0..Surface.ROTATION_270 ||
            !Cv10ControllerRoles.enabled(context) || rotationSensor == null) return false
        if (owner === client && rotation == portraitRotation) return true
        if (owner == null) {
            val thread = HandlerThread("Cv10PhoneImu", Process.THREAD_PRIORITY_DISPLAY)
            thread.start()
            // Request up to 200 Hz with no batching. The sensor HAL chooses the actual rate.
            if (!sensors.registerListener(this, rotationSensor, 5_000, 0, Handler(thread.looper))) {
                thread.quitSafely()
                return false
            }
            sensorThread = thread
        }
        owner = client
        logSensorTiming = Log.isLoggable("Cv10PhoneImu", Log.DEBUG)
        firstSensorNs = 0L
        sensorSamples = 0
        worstDeliveryNs = 0L
        rotation = portraitRotation
        heading = 0f
        centerPitch = 0f
        resetButtons()
        right = Cv10ControllerRoles.phoneIsRight(context)
        nextLayoutCheck = 0
        contact = null
        pose = null
        orientation.reset()
        current = this
        return true
    }

    @Synchronized override fun release(client: Any) {
        if (owner !== client) return
        owner = null
        current = null
        sensors.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        pose = null
        resetButtons()
        contact = null
        orientation.reset()
    }

    @Synchronized override fun buttons(client: Any, buttons: Int) {
        if (owner !== client) return
        uiHeld = buttons
        mergeButtons()
    }

    private fun resetButtons() {
        uiHeld = 0
        hardware.fill(0)
        held = 0
        latched = 0
        pulsing = 0
    }

    private fun mergeButtons() {
        val next = uiHeld or hardware[0] or hardware[1]
        var rising = next and held.inv()
        val until = System.nanoTime() + 64_000_000L
        while (rising != 0) {
            val bit = Integer.lowestOneBit(rising)
            if (Integer.numberOfTrailingZeros(bit) % Action.LEFT_SHIFT == 9) {
                latched = latched xor (bit ushr 2)
            } else {
                pulsing = pulsing or bit
                pulseUntil[Integer.numberOfTrailingZeros(bit)] = until
            }
            rising = rising xor bit
        }
        held = next
    }

    private fun refreshHand(now: Long) {
        val currentRight = Cv10ControllerRoles.phoneIsRight(context)
        if (right != currentRight) {
            right = currentRight
            resetButtons()
            contact = null
            nextLayoutCheck = 0
        }
        if (now >= nextLayoutCheck) {
            oppositeButtons = Cv10PhonePadLayout.hasOppositeButtons(context, right)
            nextLayoutCheck = now + 250_000_000L
        }
    }

    private fun buttonsAt(now: Long): Int {
        var active = pulsing
        while (active != 0) {
            val bit = Integer.lowestOneBit(active)
            if (now >= pulseUntil[Integer.numberOfTrailingZeros(bit)]) pulsing = pulsing xor bit
            active = active xor bit
        }
        return held or latched or pulsing
    }

    @Synchronized private fun onVolume(index: Int, pressed: Boolean): Boolean {
        if (owner == null) return false
        refreshHand(System.nanoTime())
        if (!pressed) {
            hardware[index] = 0
        } else {
            val binding = Cv10PhonePadLayout.volumeBinding(context, right, index)
            if (binding == 0) return false
            hardware[index] = binding
        }
        mergeButtons()
        return true
    }

    @Synchronized override fun setVolume(client: Any, fraction: Float) {
        if (owner !== client) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val stream = AudioManager.STREAM_MUSIC
        val min = if (android.os.Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        val max = audio.getStreamMaxVolume(stream)
        val level = min + kotlin.math.round(fraction.coerceIn(0f, 1f) * (max - min)).toInt()
        try {
            if (audio.getStreamVolume(stream) != level) audio.setStreamVolume(stream, level, 0)
        } catch (e: SecurityException) {
            Log.w("Cv10PhoneController", "Media volume change unavailable", e)
        }
    }

    @Synchronized override fun touch(client: Any, active: Boolean, x: Float, y: Float) {
        if (owner !== client) return
        contact = if (active) Touch(x, y) else null
    }

    @Synchronized override fun recenter(client: Any) {
        if (owner !== client) return
        center()
        sharedCenterTime = System.nanoTime()
    }

    @Synchronized private fun center() {
        centerEpoch = (centerEpoch + 1) and 0xffff
        orientation.center()
        val head = Cv10SimulationSettings.head
        if (head != null && System.nanoTime() - head.ns in 0..500_000_000L) {
            if (head.hasHeading()) heading = head.yaw()
            centerPitch = asin((2f * (head.w * head.x - head.y * head.z)).coerceIn(-1f, 1f))
        }
        if (orientation.hasSample) publish()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Synchronized override fun onSensorChanged(event: SensorEvent) {
        if (owner == null) return
        val elapsed = SystemClock.elapsedRealtimeNanos()
        val monotonic = System.nanoTime()
        val sampleTime = (event.timestamp - elapsed + monotonic).coerceAtMost(monotonic)
        if (logSensorTiming) {
            if (firstSensorNs == 0L) firstSensorNs = event.timestamp
            val spanNs = event.timestamp - firstSensorNs
            worstDeliveryNs = maxOf(worstDeliveryNs, elapsed - event.timestamp)
            if (spanNs >= 2_000_000_000L) {
                Log.d("Cv10PhoneImu", "callbacks/s=" + sensorSamples * 1e9 / spanNs +
                        " maxDeliveryMs=" + worstDeliveryNs * 1e-6)
                firstSensorNs = event.timestamp
                sensorSamples = 0
                worstDeliveryNs = 0L
            }
            sensorSamples++
        }
        if (orientation.update(event.values, rotation)) center()
        else if (sampleTime > (pose?.time ?: 0L)) publish(sampleTime)
    }

    private fun publish(sampleTime: Long = System.nanoTime()) {
        val yaw = (heading - orientation.yaw) * 0.5f
        val pitch = (centerPitch + orientation.pitch) * 0.5f
        val cy = cos(yaw); val sy = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        pose = Pose(sampleTime, cy * sp, sy * cp, -sy * sp, cy * cp, centerEpoch, orientation.grip(heading),
                    orientation.aimsFromTopEdge)
    }

    private data class Pose(val time: Long, val x: Float, val y: Float, val z: Float, val w: Float, val centerEpoch: Int,
                            val grip: Cv10PhoneRotation, val aimsFromTopEdge: Boolean)

    @Synchronized private fun readReport(values: FloatArray): Long {
        val pose = pose ?: return 0
        val now = System.nanoTime()
        if (now - pose.time > 500_000_000L) return 0
        refreshHand(now)
        val buttons = buttonsAt(now)
        val primary = Action.forHand(buttons, right, true) and Action.BUTTON_MASK
        values[0] = pose.x; values[1] = pose.y; values[2] = pose.z; values[3] = pose.w
        values[4] = 1f
        values[5] = if (primary and Action.TRIGGER != 0) 1f else 0f
        values[6] = if (primary and (Action.MENU or Action.B or Action.HOME) != 0) 1f else 0f
        values[7] = 1f
        if (values.size > 14) {
            values[8] = pose.grip.x; values[9] = pose.grip.y; values[10] = pose.grip.z; values[11] = pose.grip.w
            values[12] = if (pose.aimsFromTopEdge) 1f else 0f
            values[14] = pose.centerEpoch.toFloat()
        }
        if (values.size >= 18) {
            val touch = contact
            values[15] = if (touch == null) 0f else 1f
            values[16] = touch?.x ?: 0f
            values[17] = touch?.y ?: 0f
        }
        if (values.size >= 19) values[18] = if (primary and Action.STICK != 0) 1f else 0f
        if (values.size >= 23) {
            values[20] = primary.toFloat()
            values[21] = Action.forHand(buttons, false, false).and(Action.BUTTON_MASK).toFloat()
            values[22] = if (right && oppositeButtons) 1f else 0f
        }
        org.freedesktop.monado.auxiliary.Cv10GamepadState.hand(values,right,true)
        return pose.time
    }

    @Synchronized private fun buttonsForOtherHand(targetRight: Boolean): Int {
        val now = System.nanoTime()
        refreshHand(now)
        if (targetRight == right) return 0
        return Action.forHand(buttonsAt(now), targetRight, false) and Action.BUTTON_MASK
    }

    companion object {
        @Volatile private var current: Cv10PhoneControllerService? = null
        @Volatile private var sharedCenterTime = 0L
        @JvmStatic fun isRunning() = current != null
        @JvmStatic fun sharedCenterRequestTime() = sharedCenterTime
        @JvmStatic fun read(values: FloatArray) = current?.readReport(values) ?: 0L
        @JvmStatic fun extraButtons(right: Boolean) = current?.buttonsForOtherHand(right) ?: 0
        @JvmStatic fun volumeKey(index: Int, pressed: Boolean) = current?.onVolume(index, pressed) ?: false
        @JvmStatic fun releaseVolumeKeys() { current?.let { it.onVolume(0, false); it.onVolume(1, false) } }
    }
}
