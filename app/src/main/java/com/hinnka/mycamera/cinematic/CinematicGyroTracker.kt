package com.hinnka.mycamera.cinematic

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.hinnka.mycamera.utils.PLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.cos

/**
 * Cinematic-only gyro/quaternion tracker. Separate from RealtimeStabilizationCoordinator.
 * Captures TYPE_GAME_ROTATION_VECTOR + TYPE_GYROSCOPE at SENSOR_DELAY_FASTEST into
 * two separate lock-free ring buffers (gyro samples at 400-1000 Hz and rotation-vector
 * samples at ~100 Hz no longer interleave in one ring) for the cinematic JNI engine.
 *
 * Timestamp policy: sensor events arrive in the SensorEvent.timestamp base
 * (elapsedRealtimeNanos / CLOCK_BOOTTIME on modern Android) while camera frames arrive in
 * the Camera2 SENSOR_INFO_TIMESTAMP_SOURCE base. [noteCameraFrameTimestamp] self-calibrates
 * the offset between the two bases from live frames (median of recent samples, EMA-of-min to
 * limit pipeline-latency bias, clamped to 0..2 h), and [toSensorTimeBase] converts a camera
 * frame timestamp so it can be queried against the sensor rings.
 */
class CinematicGyroTracker(
    context: Context,
    /** Camera sensor orientation (CameraCharacteristics SENSOR_ORIENTATION). */
    val sensorOrientationDegrees: Int = 0,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val rotVec = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private val running = AtomicBoolean(false)

    // --- Gyroscope ring (dense angular-rate samples). ---
    private val gyroCapacity = 1024
    private val gyroMask = gyroCapacity - 1
    private val gyroTsNs = LongArray(gyroCapacity)
    private val gx = FloatArray(gyroCapacity)
    private val gy = FloatArray(gyroCapacity)
    private val gz = FloatArray(gyroCapacity)
    @Volatile private var gyroWriteIdx = 0

    // --- Rotation-vector ring (quaternion samples, kept separate from gyro samples). ---
    private val rotCapacity = 256
    private val rotMask = rotCapacity - 1
    private val rotTsNs = LongArray(rotCapacity)
    private val qx = FloatArray(rotCapacity)
    private val qy = FloatArray(rotCapacity)
    private val qz = FloatArray(rotCapacity)
    private val qw = FloatArray(rotCapacity)
    private val rotGx = FloatArray(rotCapacity)
    private val rotGy = FloatArray(rotCapacity)
    private val rotGz = FloatArray(rotCapacity)
    @Volatile private var rotWriteIdx = 0

    // --- Camera frame timestamp -> sensor time base offset estimate (nanoseconds). ---
    private val tsOffsetLock = Any()
    private val tsOffsetWindow = LongArray(TS_OFFSET_WINDOW_SAMPLES)
    private var tsOffsetWindowIdx = 0
    private var tsOffsetWindowCount = 0
    @Volatile private var tsOffsetEstimateNs = -1L

    // --- Observed camera frame intervals (for the adaptive rotVec match gate). ---
    private val frameIntervalWindow = LongArray(FRAME_INTERVAL_WINDOW_SAMPLES)
    private var frameIntervalWindowIdx = 0
    private var frameIntervalWindowCount = 0
    @Volatile private var lastFrameTimestampNs = 0L

    // latest gyro rate (rad/s)
    @Volatile private var lastGx = 0f
    @Volatile private var lastGy = 0f
    @Volatile private var lastGz = 0f
    @Volatile private var hasGyro = false
    @Volatile private var hasRot = false

    val isAvailable: Boolean get() = rotVec != null || gyro != null
    val hasRotationVector: Boolean get() = hasRot
    val timestampOffsetEstimateNs: Long get() = tsOffsetEstimateNs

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
        PLog.i(TAG, "Gyro tracker stopped gyroSamples=$gyroWriteIdx rotSamples=$rotWriteIdx")
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                lastGx = event.values.getOrNull(0) ?: 0f
                lastGy = event.values.getOrNull(1) ?: 0f
                lastGz = event.values.getOrNull(2) ?: 0f
                hasGyro = true
                val i = gyroWriteIdx and gyroMask
                gyroTsNs[i] = event.timestamp
                gx[i] = lastGx; gy[i] = lastGy; gz[i] = lastGz
                gyroWriteIdx++
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                // q = [w,x,y,z]
                val i = rotWriteIdx and rotMask
                rotTsNs[i] = event.timestamp
                qx[i] = q[1]; qy[i] = q[2]; qz[i] = q[3]; qw[i] = q[0]
                rotGx[i] = lastGx; rotGy[i] = lastGy; rotGz[i] = lastGz
                rotWriteIdx++
                hasRot = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Feed one camera frame timestamp (Camera2 SENSOR_INFO_TIMESTAMP_SOURCE base) so the
     * tracker can self-calibrate the offset to the sensor time base. Call once per frame,
     * before querying [relativeRotation] / [currentRollRadians] with [toSensorTimeBase].
     */
    fun noteCameraFrameTimestamp(frameTimestampNs: Long) {
        if (frameTimestampNs <= 0L) return
        // Track the observed frame interval for the adaptive rotVec match gate
        // (at 5-9 fps recording frames are >110 ms apart by design).
        val prev = lastFrameTimestampNs
        if (prev > 0L && frameTimestampNs > prev) {
            val interval = frameTimestampNs - prev
            synchronized(tsOffsetLock) {
                frameIntervalWindow[frameIntervalWindowIdx] = interval
                frameIntervalWindowIdx = (frameIntervalWindowIdx + 1) % FRAME_INTERVAL_WINDOW_SAMPLES
                if (frameIntervalWindowCount < FRAME_INTERVAL_WINDOW_SAMPLES) frameIntervalWindowCount++
            }
        }
        lastFrameTimestampNs = frameTimestampNs
        val offset = (SystemClock.elapsedRealtimeNanos() - frameTimestampNs)
            .coerceIn(0L, MAX_TS_OFFSET_NS)
        synchronized(tsOffsetLock) {
            tsOffsetWindow[tsOffsetWindowIdx] = offset
            tsOffsetWindowIdx = (tsOffsetWindowIdx + 1) % TS_OFFSET_WINDOW_SAMPLES
            if (tsOffsetWindowCount < TS_OFFSET_WINDOW_SAMPLES) tsOffsetWindowCount++
            // Median over recent samples rejects outliers; an EMA toward the running minimum
            // keeps the estimate close to the true clock offset (pipeline latency inflates it).
            val median = tsOffsetWindow.copyOf(tsOffsetWindowCount).also { it.sort() }[tsOffsetWindowCount / 2]
            tsOffsetEstimateNs = if (tsOffsetEstimateNs < 0L) {
                median
            } else {
                val target = minOf(median, tsOffsetEstimateNs)
                (tsOffsetEstimateNs + (target - tsOffsetEstimateNs) / TS_OFFSET_EMA_SHIFT)
                    .coerceIn(0L, MAX_TS_OFFSET_NS)
            }
        }
    }

    /** Converts a camera frame timestamp to the sensor (elapsedRealtimeNanos) time base. */
    fun toSensorTimeBase(frameTimestampNs: Long): Long =
        frameTimestampNs + tsOffsetEstimateNs.coerceAtLeast(0L)

    /**
     * Compute relative rotation quaternion between two timestamps (sensor time base — use
     * [toSensorTimeBase] for camera frame timestamps) using rotation-vector samples only.
     * Returns null if unavailable. Output is [qx,qy,qz,qw] in the device/sensor frame.
     */
    fun relativeRotation(t0Ns: Long, t1Ns: Long): FloatArray? {
        if (!hasRot) return null
        val q0 = nearestQuaternion(t0Ns) ?: return null
        val q1 = nearestQuaternion(t1Ns) ?: return null
        return quatMultiply(quatConjugate(q0), q1) // q0^-1 * q1
    }

    /**
     * SmoothCam-style gyro-first fallback: relative rotation quaternion between two
     * timestamps (sensor time base) obtained by integrating the angular velocity from the
     * gyro ring over [t0Ns, t1Ns] (sum omega*dt, small-angle quaternion composition).
     * Returns null when no gyro samples cover the interval. Output [qx,qy,qz,qw] in the
     * device/sensor frame.
     */
    fun gyroIntegratedRotation(t0Ns: Long, t1Ns: Long): FloatArray? {
        if (!hasGyro || t1Ns <= t0Ns) return null
        val end = gyroWriteIdx
        val start = maxOf(0, end - gyroCapacity)
        var q = floatArrayOf(0f, 0f, 0f, 1f)
        var prevTs = t0Ns
        var prevWx = 0f
        var prevWy = 0f
        var prevWz = 0f
        var samples = 0
        for (idx in start until end) {
            val i = idx and gyroMask
            val ts = gyroTsNs[i]
            if (ts > t1Ns) break
            if (ts < prevTs) continue
            if (ts > prevTs && (prevWx != 0f || prevWy != 0f || prevWz != 0f)) {
                q = quatMultiply(quatFromAngularRate(prevWx, prevWy, prevWz, (ts - prevTs) / 1e9), q)
            }
            prevTs = ts
            prevWx = gx[i]; prevWy = gy[i]; prevWz = gz[i]
            samples++
        }
        if (samples == 0) return null
        // Tail: hold the last observed rate until t1Ns.
        if (t1Ns > prevTs && (prevWx != 0f || prevWy != 0f || prevWz != 0f)) {
            q = quatMultiply(quatFromAngularRate(prevWx, prevWy, prevWz, (t1Ns - prevTs) / 1e9), q)
        }
        return q
    }

    /** Small-angle quaternion for a constant angular rate (rad/s) applied for dt seconds. */
    private fun quatFromAngularRate(wx: Float, wy: Float, wz: Float, dtSeconds: Double): FloatArray {
        val norm = kotlin.math.sqrt(wx * wx + wy * wy + wz * wz)
        if (norm <= 1e-9f || dtSeconds <= 0.0) return floatArrayOf(0f, 0f, 0f, 1f)
        val angle = norm * dtSeconds
        val half = angle * 0.5
        val s = sin(half).toFloat() / norm
        val c = cos(half).toFloat()
        return floatArrayOf(wx * s, wy * s, wz * s, c)
    }

    /**
     * Estimate roll (radians) from the latest rotation-vector sample: the rotation of the
     * horizon in the image plane, i.e. the device tilt around the camera optical axis
     * (device +Z), not pitch. Null if unavailable.
     */
    fun currentRollRadians(): Float? {
        if (!hasRot) return null
        val i = (rotWriteIdx - 1) and rotMask
        val w = qw[i]; val x = qx[i]; val y = qy[i]; val z = qz[i]
        if (w == 0f && x == 0f && y == 0f && z == 0f) return null
        // World "down" (0,0,-1) expressed in the device frame via the conjugate quaternion.
        val downX = -2f * (w * y + x * z)
        val downY = 2f * (w * x - y * z)
        return atan2(downX, -downY)
    }

    /**
     * Snapshot samples in [tStart, tEnd] (sensor time base) into flat arrays for JNI
     * ingestion, gyro and rotation-vector rings merged in timestamp order.
     * Returns count; [outVals] holds (qx,qy,qz,qw,gx,gy,gz) per sample; quaternion fields
     * are NaN for gyro-only samples.
     */
    fun snapshot(tStartNs: Long, tEndNs: Long, maxSamples: Int,
                 outTs: LongArray, outVals: FloatArray): Int {
        val endG = gyroWriteIdx
        val startG = maxOf(0, endG - gyroCapacity)
        val endR = rotWriteIdx
        val startR = maxOf(0, endR - rotCapacity)
        var ig = startG
        var ir = startR
        var n = 0
        while ((ig < endG || ir < endR) && n < maxSamples) {
            val gts = if (ig < endG) gyroTsNs[ig and gyroMask] else Long.MAX_VALUE
            val rts = if (ir < endR) rotTsNs[ir and rotMask] else Long.MAX_VALUE
            val ts: Long
            when {
                gts <= rts -> {
                    ts = gts
                    if (ts in tStartNs..tEndNs) {
                        val i = ig and gyroMask
                        outTs[n] = ts
                        var base = n * 7
                        outVals[base] = Float.NaN; outVals[base + 1] = Float.NaN
                        outVals[base + 2] = Float.NaN; outVals[base + 3] = Float.NaN
                        outVals[base + 4] = gx[i]; outVals[base + 5] = gy[i]; outVals[base + 6] = gz[i]
                        n++
                    }
                    ig++
                }
                else -> {
                    ts = rts
                    if (ts in tStartNs..tEndNs) {
                        val i = ir and rotMask
                        outTs[n] = ts
                        var base = n * 7
                        outVals[base] = qx[i]; outVals[base + 1] = qy[i]
                        outVals[base + 2] = qz[i]; outVals[base + 3] = qw[i]
                        outVals[base + 4] = rotGx[i]; outVals[base + 5] = rotGy[i]; outVals[base + 6] = rotGz[i]
                        n++
                    }
                    ir++
                }
            }
        }
        return n
    }

    fun latestGyroRate(): FloatArray = floatArrayOf(lastGx, lastGy, lastGz)

    private fun nearestQuaternion(targetNs: Long): FloatArray? {
        val end = rotWriteIdx
        val start = maxOf(0, end - rotCapacity)
        var bestI = -1
        var bestDist = Long.MAX_VALUE
        for (idx in start until end) {
            val i = idx and rotMask
            val d = abs(rotTsNs[i] - targetNs)
            if (d < bestDist) { bestDist = d; bestI = i }
        }
        if (bestI < 0) return null
        // Adaptive gate: max(50 ms, 3x median observed frame interval) — at 5-9 fps the
        // recording frames are >110 ms apart by design, so a fixed 50 ms gate never matches.
        if (bestDist > matchGateNs()) return null
        return floatArrayOf(qx[bestI], qy[bestI], qz[bestI], qw[bestI])
    }

    private fun matchGateNs(): Long {
        val median = synchronized(tsOffsetLock) {
            if (frameIntervalWindowCount == 0) 0L
            else frameIntervalWindow.copyOf(frameIntervalWindowCount)
                .also { it.sort() }[frameIntervalWindowCount / 2]
        }
        return maxOf(50_000_000L, 3L * median)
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
        private const val MAX_TS_OFFSET_NS = 2L * 60L * 60L * 1_000_000_000L // 2 h
        private const val TS_OFFSET_WINDOW_SAMPLES = 33
        private const val TS_OFFSET_EMA_SHIFT = 4
        private const val FRAME_INTERVAL_WINDOW_SAMPLES = 16

        /**
         * Decomposes a relative device-frame quaternion (from [relativeRotation]) into
         * display-space Euler angles (roll, pitch, yaw) in radians. Roll is the rotation
         * about the camera optical axis (screen in-plane rotation, what nativeSetGyroDelta
         * expects as rx); pitch/yaw are remapped through the sensor orientation so the
         * corrections land on the correct screen axes.
         */
        fun screenEulerAngles(qRel: FloatArray, sensorOrientationDegrees: Int): Triple<Float, Float, Float> {
            val q = remapToDisplayFrame(qRel, sensorOrientationDegrees)
            val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
            // roll = rotation about display Z (optical axis)
            val roll = atan2(2f * (w * z + x * y), 1f - 2f * (y * y + z * z))
            // pitch = rotation about display X
            val pitch = atan2(2f * (w * x + y * z), 1f - 2f * (x * x + y * y))
            // yaw = rotation about display Y
            val siny = 2f * (w * y - z * x)
            val yaw = kotlin.math.asin(siny.coerceIn(-1f, 1f))
            return Triple(roll, pitch, yaw)
        }

        /** Rotates a quaternion about the Z axis by the sensor orientation (exact for 90° steps). */
        private fun remapToDisplayFrame(q: FloatArray, sensorOrientationDegrees: Int): FloatArray {
            val half = Math.toRadians(-sensorOrientationDegrees.toDouble()).toFloat() * 0.5f
            val r = floatArrayOf(0f, 0f, sin(half), cos(half))
            return quatMultiply(quatMultiply(r, q), quatConjugate(r))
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
    }
}
