package com.hncscam.app.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 200Hz IMU Stabilization & Motion Scoring Engine:
 *  1. Records timestamped gyroscope angular velocity into a lock-free ring buffer to score
 *     6-frame HDR+ RAW bursts and pick the sharpest, least-shaken frame as Reference (RawLens / HDR+ style).
 *  2. Computes a real-time high-pass virtual gimbal correction (tx, ty, rollRad) for OpenGL GPU EIS
 *     on lenses that do not expose hardware Preview Stabilization.
 *  3. Computes a smooth low-pass gravity horizon roll angle for the viewfinder 3D level bar.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // 256-entry ring buffer (~1.3 seconds at 200Hz) for burst frame shake scoring
    private val ringSize = 256
    private val ringTimeNs = LongArray(ringSize)
    private val ringOmega = FloatArray(ringSize)
    private var ringHead = 0
    private val ringLock = Any()

    // High-pass virtual gimbal state for GPU EIS (cancels hand tremor, follows smooth pans)
    private var lastGyroNs = 0L
    private var hpPitch = 0f // radians (vertical tilt tremor -> UV Y shift)
    private var hpYaw = 0f   // radians (horizontal pan tremor -> UV X shift)
    private var hpRoll = 0f  // radians (in-plane twist tremor -> UV rotation)

    @Volatile var eisShiftX = 0f; private set
    @Volatile var eisShiftY = 0f; private set
    @Volatile var eisRollRad = 0f; private set

    // Low-pass filtered horizon tilt in degrees (0 = perfectly level portrait)
    private var gravX = 0f
    private var gravY = 9.8f
    @Volatile var horizonRollDeg = 0f; private set
    var onHorizonChanged: ((Float) -> Unit)? = null

    private var running = false

    fun start() {
        if (running) return
        running = true
        lastGyroNs = 0L
        hpPitch = 0f; hpYaw = 0f; hpRoll = 0f
        gyroSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(this)
        eisShiftX = 0f; eisShiftY = 0f; eisRollRad = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0] // pitch rate (around X)
                val gy = event.values[1] // yaw rate   (around Y)
                val gz = event.values[2] // roll rate  (around Z)
                val omega = sqrt(gx * gx + gy * gy + gz * gz)

                synchronized(ringLock) {
                    ringTimeNs[ringHead] = event.timestamp
                    ringOmega[ringHead] = omega
                    ringHead = (ringHead + 1) % ringSize
                }

                if (lastGyroNs != 0L) {
                    val dt = ((event.timestamp - lastGyroNs) * 1e-9f).coerceIn(0f, 0.05f)
                    // Leaky high-pass integrator (tau ~ 0.16s): cancels 1-20Hz hand tremor, ignores slow panning
                    val decay = (1f - dt * 6.2f).coerceIn(0.6f, 0.995f)
                    hpPitch = (hpPitch * decay + gx * dt).coerceIn(-0.08f, 0.08f)
                    hpYaw   = (hpYaw   * decay + gy * dt).coerceIn(-0.08f, 0.08f)
                    hpRoll  = (hpRoll  * decay + gz * dt).coerceIn(-0.06f, 0.06f)

                    // Convert angular tremor to normalized UV offset (~55 deg vertical FOV -> ~0.96 rad)
                    eisShiftX = (-hpYaw * 0.65f).coerceIn(-0.052f, 0.052f)
                    eisShiftY = (hpPitch * 0.65f).coerceIn(-0.052f, 0.052f)
                    eisRollRad = (-hpRoll * 0.85f).coerceIn(-0.045f, 0.045f)
                }
                lastGyroNs = event.timestamp
            }

            Sensor.TYPE_ACCELEROMETER -> {
                // Smooth low-pass gravity estimate for horizon level bar
                val alpha = 0.14f
                gravX += alpha * (event.values[0] - gravX)
                gravY += alpha * (event.values[1] - gravY)
                // Portrait level: gravX == 0, gravY > 0 -> 0 degrees
                val deg = Math.toDegrees(atan2(gravX.toDouble(), gravY.toDouble())).toFloat()
                horizonRollDeg = deg
                onHorizonChanged?.invoke(deg)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /**
     * Scores a RAW frame's handheld shake around its exposure timestamp (window ±18ms).
     * Lower score = steadier, sharper frame!
     */
    fun shakeScoreAt(sensorTimestampNs: Long): Float {
        if (gyroSensor == null) return 0f
        val windowNs = 18_000_000L
        var sum = 0f
        var count = 0
        var nearestOmega = 0f
        var nearestDist = Long.MAX_VALUE

        synchronized(ringLock) {
            for (i in 0 until ringSize) {
                val t = ringTimeNs[i]
                if (t == 0L) continue
                val d = abs(t - sensorTimestampNs)
                if (d < nearestDist) {
                    nearestDist = d
                    nearestOmega = ringOmega[i]
                }
                if (d <= windowNs) {
                    sum += ringOmega[i]
                    count++
                }
            }
        }
        return if (count > 0) sum / count else nearestOmega
    }

    /**
     * Reorders an HDR+ RAW burst so the steadiest (lowest angular velocity) frame becomes frames[0].
     * Eliminates shutter-button finger-tap blur on the reference frame!
     */
    /**
     * Reorders an HDR+ RAW burst so the steadiest NORMAL-exposure frame becomes frames[0],
     * strictly keeping -2.0 EV underexposed highlight bracket frames as alternate frames!
     */
    fun promoteSteadiestFrameFirst(frames: List<RawFrameSnapshot>): List<RawFrameSnapshot> {
        if (frames.size <= 1) return frames
        val maxExp = frames.maxOf { it.exposureTimeNs.toDouble() * it.isoSensitivity.coerceAtLeast(1) }
        val normalThreshold = maxExp * 0.70

        var bestIdx = -1
        var bestScore = Float.MAX_VALUE
        for (i in frames.indices) {
            val expP = frames[i].exposureTimeNs.toDouble() * frames[i].isoSensitivity.coerceAtLeast(1)
            if (expP < normalThreshold) continue // Never promote a -2.0 EV highlight frame to base reference!
            val focusPenalty = if (frames[i].afFocused) 0f else 100f
            val score = focusPenalty + (if (gyroSensor != null) shakeScoreAt(frames[i].timestampNs) else 0f)
            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        if (bestIdx <= 0) return frames
        return buildList(frames.size) {
            add(frames[bestIdx])
            frames.forEachIndexed { idx, f -> if (idx != bestIdx) add(f) }
        }
    }
}
