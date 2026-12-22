package com.hinnka.mycamera.cinematic

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.hinnka.mycamera.utils.PLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Cinematic-only gyro/quaternion tracker. Separate from RealtimeStabilizationCoordinator.
 * Captures TYPE_GAME_ROTATION_VECTOR + TYPE_GYROSCOPE at SENSOR_DELAY_FASTEST into a
 * lock-free ring buffer for the cinematic JNI engine.
 */
class CinematicGyroTracker(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val rotVec = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private val running = AtomicBoolean(false)

    // Ring buffer (power-of-two). Stores interleaved: tsNs(as 2 floats not possible) - use parallel arrays.
    private val capacity = 1024
    private val mask = capacity - 1
    private val tsNs = LongArray(capacity)
    private val qx = FloatArray(capacity)
    private val qy = FloatArray(capacity)
    private val qz = FloatArray(capacity)
    private val qw = FloatArray(capacity)
    private val gx = FloatArray(capacity)
    private val gy = FloatArray(capacity)
    private val gz = FloatArray(capacity)
    @Volatile private var writeIdx = 0

    // latest gyro rate (rad/s)
    @Volatile private var lastGx = 0f
    @Volatile private var lastGy = 0f
    @Volatile private var lastGz = 0f
    @Volatile private var hasGyro = false
    @Volatile private var hasRot = false

    val isAvailable: Boolean get() = rotVec != null || gyro != null
    val hasRotationVector: Boolean get() = hasRot

    fun start(): Boolean {
        val sm = sensorManager ?: return false
        if (!isAvailable) return false
        if (!running.compareAndSet(false, true)) return true
        val t = HandlerThread("CinematicGyro", Thread.MAX_PRIORITY).also { it.start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        rotVec?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
        gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
        PLog.i(TAG, "Gyro tracker started gyro=${gyro != null} rotVec=${rotVec != null}")
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { sensorManager?.unregisterListener(this) }
        handler = null
        thread?.quitSafely()
        thread = null
        PLog.i(TAG, "Gyro tracker stopped samples=$writeIdx")
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                lastGx = event.values.getOrNull(0) ?: 0f
                lastGy = event.values.getOrNull(1) ?: 0f
                lastGz = event.values.getOrNull(2) ?: 0f
                hasGyro = true
                // also record gyro-only sample so we have dense timestamps
                appendSample(event.timestamp, Float.NaN, Float.NaN, Float.NaN, Float.NaN, lastGx, lastGy, lastGz)
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                // q = [w,x,y,z]
                appendSample(event.timestamp, q[1], q[2], q[3], q[0], lastGx, lastGy, lastGz)
                hasRot = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun appendSample(ts: Long, qxv: Float, qyv: Float, qzv: Float, qwv: Float,
                             gxv: Float, gyv: Float, gzv: Float) {
        val i = writeIdx and mask
        tsNs[i] = ts
        qx[i] = qxv; qy[i] = qyv; qz[i] = qzv; qw[i] = qwv
        gx[i] = gxv; gy[i] = gyv; gz[i] = gzv
        writeIdx = (writeIdx + 1)
    }

    /**
     * Compute relative rotation quaternion (device frame) between two timestamps using
     * GAME_ROTATION_VECTOR samples. Returns null if unavailable.
     * Output is [qx,qy,qz,qw] representing rotation from t0 to t1 in sensor frame.
     */
    fun relativeRotation(t0Ns: Long, t1Ns: Long): FloatArray? {
        if (!hasRot) return null
        val q0 = nearestQuaternion(t0Ns) ?: return null
        val q1 = nearestQuaternion(t1Ns) ?: return null
        return quatMultiply(quatConjugate(q0), q1) // q0^-1 * q1
    }

    /**
     * Estimate roll angle (radians) from latest game rotation vector relative to gravity.
     * Uses rotation vector to derive device roll; null if unavailable.
     */
    fun currentRollRadians(): Float? {
        if (!hasRot) return null
        val i = ((writeIdx - 1) and mask)
        val qw0 = qw[i]; val qx0 = qx[i]; val qy0 = qy[i]; val qz0 = qz[i]
        if (qw0.isNaN()) return null
        // roll from quaternion
        val sinrCosp = 2f * (qw0 * qz0 + qx0 * qy0)
        val cosrCosp = 1f - 2f * (qy0 * qy0 + qz0 * qz0)
        return kotlin.math.atan2(sinrCosp, cosrCosp)
    }

    /**
     * Snapshot samples in [tStart, tEnd] into flat arrays for JNI ingestion.
     * Returns count; arrays are filled with (ts,qx,qy,qz,qw,gx,gy,gz) packed by caller.
     */
    fun snapshot(tStartNs: Long, tEndNs: Long, maxSamples: Int,
                 outTs: LongArray, outVals: FloatArray): Int {
        val end = writeIdx
        val start = maxOf(0, end - capacity)
        var n = 0
        for (idx in start until end) {
            val i = idx and mask
            val ts = tsNs[i]
            if (ts < tStartNs || ts > tEndNs) continue
            if (n >= maxSamples) break
            outTs[n] = ts
            val base = n * 7
            outVals[base] = qx[i]; outVals[base + 1] = qy[i]; outVals[base + 2] = qz[i]; outVals[base + 3] = qw[i]
            outVals[base + 4] = gx[i]; outVals[base + 5] = gy[i]; outVals[base + 6] = gz[i]
            n++
        }
        return n
    }

    fun latestGyroRate(): FloatArray = floatArrayOf(lastGx, lastGy, lastGz)

    private fun nearestQuaternion(targetNs: Long): FloatArray? {
        val end = writeIdx
        val start = maxOf(0, end - capacity)
        var bestI = -1
        var bestDist = Long.MAX_VALUE
        // linear scan over recent window; capacity 1024 but we only need recent; limit scan.
        val scanStart = maxOf(start, end - 512)
        for (idx in scanStart until end) {
            val i = idx and mask
            val w = qw[i]
            if (w.isNaN()) continue
            val d = kotlin.math.abs(tsNs[i] - targetNs)
            if (d < bestDist) { bestDist = d; bestI = i }
        }
        if (bestI < 0) return null
        // reject if too far (> 50ms)
        if (bestDist > 50_000_000L) return null
        return floatArrayOf(qx[bestI], qy[bestI], qz[bestI], qw[bestI])
    }

    private fun quatConjugate(q: FloatArray): FloatArray = floatArrayOf(-q[0], -q[1], -q[2], q[3])

    private fun quatMultiply(a: FloatArray, b: FloatArray): FloatArray {
        val ax = a[0]; val ay = a[1]; val az = a[2]; val aw = a[3]
        val bx = b[0]; val by = b[1]; val bz = b[2]; val bw = b[3]
        return floatArrayOf(
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw,
            aw * bw - ax * bx - ay * by - az * bz
        )
    }

    companion object {
        private const val TAG = "CinematicGyro"
        fun quatToRotationZ(q: FloatArray): Float {
            // extract yaw-ish rotation around Z for screen stabilization (approx)
            val sinrCosp = 2f * (q[3] * q[2] + q[0] * q[1])
            val cosrCosp = 1f - 2f * (q[1] * q[1] + q[2] * q[2])
            return kotlin.math.atan2(sinrCosp, cosrCosp)
        }
        fun quatToPitchYaw(q: FloatArray): Pair<Float, Float> {
            val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
            val sinp = 2f * (w * y - z * x)
            val pitch = if (kotlin.math.abs(sinp) >= 1f) (Math.PI.toFloat() / 2f).withSign(sinp) else kotlin.math.asin(sinp)
            val siny = 2f * (w * z + x * y)
            val cosy = 1f - 2f * (y * y + z * z)
            val yaw = kotlin.math.atan2(siny, cosy)
            return pitch to yaw
        }
        private fun Float.withSign(s: Float): Float = if (s < 0f) -kotlin.math.abs(this) else kotlin.math.abs(this)
    }
}
