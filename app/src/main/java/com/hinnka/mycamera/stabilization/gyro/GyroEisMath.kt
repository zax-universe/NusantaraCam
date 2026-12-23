package com.hinnka.mycamera.stabilization.gyro

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/*
 * Pure-Kotlin core of the gyro EIS (no Android classes).
 * Quaternions are [w, x, y, z], device-to-world, in the Android sensor frame
 * (x right, y up, z out of the screen).
 */

/** Ring buffer of integrated device orientations. Written by the sensor thread, read by the GL thread. */
internal class OrientationTrack(private val capacity: Int = 4096) {
    private val times = LongArray(capacity)
    private val quats = FloatArray(capacity * 4)
    private var head = 0
    private var size = 0
    private var w = 1.0
    private var x = 0.0
    private var y = 0.0
    private var z = 0.0
    private var lastRx = 0f
    private var lastRy = 0f
    private var lastRz = 0f

    @Synchronized
    fun reset() {
        head = 0; size = 0; w = 1.0; x = 0.0; y = 0.0; z = 0.0
    }

    /** Integrates one body-rate sample (rad/s). */
    @Synchronized
    fun addGyro(timeNs: Long, rx: Float, ry: Float, rz: Float) {
        if (size > 0) {
            val last = times[(head - 1 + capacity) % capacity]
            if (timeNs <= last) return
            val dt = ((timeNs - last) * 1e-9).coerceAtMost(0.05)
            // Trapezoidal integration: using only the newest rate would shift the path by half a sample.
            val mx = 0.5f * (rx + lastRx)
            val my = 0.5f * (ry + lastRy)
            val mz = 0.5f * (rz + lastRz)
            val rate = sqrt((mx * mx + my * my + mz * mz).toDouble())
            if (rate > 1e-9) {
                val half = 0.5 * rate * dt
                val s = sin(half) / rate
                val dw = cos(half)
                val dx = mx * s
                val dy = my * s
                val dz = mz * s
                val nw = w * dw - x * dx - y * dy - z * dz
                val nx = w * dx + x * dw + y * dz - z * dy
                val ny = w * dy - x * dz + y * dw + z * dx
                val nz = w * dz + x * dy - y * dx + z * dw
                val n = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
                w = nw / n; x = nx / n; y = ny / n; z = nz / n
            }
        }
        lastRx = rx
        lastRy = ry
        lastRz = rz
        times[head] = timeNs
        val o = head * 4
        quats[o] = w.toFloat(); quats[o + 1] = x.toFloat(); quats[o + 2] = y.toFloat(); quats[o + 3] = z.toFloat()
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    /** Orientation at [timeNs], clamped to the recorded range. False while the track is empty. */
    @Synchronized
    fun sample(timeNs: Long, out: FloatArray): Boolean {
        if (size == 0) return false
        val first = (head - size + capacity) % capacity
        var lo = 0
        var hi = size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (times[(first + mid) % capacity] < timeNs) lo = mid + 1 else hi = mid
        }
        val b = (first + lo) % capacity
        val a = if (lo > 0) (first + lo - 1) % capacity else b
        val span = times[b] - times[a]
        val f = if (span > 0) ((timeNs - times[a]).toFloat() / span).coerceIn(0f, 1f) else 0f
        for (i in 0..3) out[i] = quats[a * 4 + i] * (1f - f) + quats[b * 4 + i] * f
        GyroEisMath.normalize(out)
        return true
    }
}

internal object GyroEisMath {
    private const val TAPS = 12

    fun normalize(q: FloatArray) {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n > 1e-9f) for (i in 0..3) q[i] /= n else { q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f }
    }

    /** Rotation vector of conj([from]) * [to]: the device-frame rotation that takes [from] to [to]. */
    fun relativeRotation(from: FloatArray, to: FloatArray, out: FloatArray) {
        val aw = from[0]; val ax = -from[1]; val ay = -from[2]; val az = -from[3]
        val bw = to[0]; val bx = to[1]; val by = to[2]; val bz = to[3]
        var w = aw * bw - ax * bx - ay * by - az * bz
        var x = aw * bx + ax * bw + ay * bz - az * by
        var y = aw * by - ax * bz + ay * bw + az * bx
        var z = aw * bz + ax * by - ay * bx + az * bw
        if (w < 0f) { w = -w; x = -x; y = -y; z = -z }
        val s = sqrt(x * x + y * y + z * z)
        val k = if (s > 1e-7f) 2f * atan2(s, w) / s else 2f
        out[0] = x * k; out[1] = y * k; out[2] = z * k
    }

    /**
     * Zero-phase Gaussian smoothing of the camera path around [centerNs], using both past and future samples.
     * A fast, sustained pan narrows the kernel so the frame follows the hand instead of hitting the crop limit.
     */
    fun smoothedOrientation(track: OrientationTrack, centerNs: Long, halfWindowNs: Long, out: FloatArray): Boolean {
        val center = FloatArray(4)
        if (!track.sample(centerNs, center)) return false
        val a = FloatArray(4)
        val b = FloatArray(4)
        val travel = FloatArray(3)
        track.sample(centerNs - halfWindowNs, a)
        track.sample(centerNs + halfWindowNs, b)
        relativeRotation(a, b, travel)
        val speed = sqrt(travel[0] * travel[0] + travel[1] * travel[1] + travel[2] * travel[2]) /
            (2f * halfWindowNs * 1e-9f).coerceAtLeast(0.05f)
        // 0.6 of the window when steady, down to 0.3 when panning at about 1 rad/s or more.
        val sigma = 0.6f - 0.3f * (speed / 1.0f).coerceIn(0f, 1f)

        val sum = FloatArray(4)
        val q = FloatArray(4)
        for (k in -TAPS..TAPS) {
            track.sample(centerNs + halfWindowNs * k / TAPS, q)
            val t = k / (TAPS * sigma)
            val weight = exp(-0.5f * t * t)
            val dot = q[0] * center[0] + q[1] * center[1] + q[2] * center[2] + q[3] * center[3]
            val sign = if (dot < 0f) -1f else 1f
            for (i in 0..3) sum[i] += q[i] * sign * weight
        }
        normalize(sum)
        sum.copyInto(out)
        return true
    }

    /**
     * Device frame -> raw sensor image frame (x right, y down, z forward), row-major 3x3.
     * [inverted] is for an accessory lens that turns the picture upside down.
     */
    fun deviceToCamera(sensorOrientation: Int, front: Boolean, inverted: Boolean): FloatArray {
        val r = Math.toRadians(sensorOrientation.toDouble())
        val c = cos(r).toFloat()
        val s = sin(r).toFloat()
        val f = if (front) -1f else 1f
        val i = if (inverted) -1f else 1f
        return floatArrayOf(
            i * c * f, -i * s, 0f,
            -i * s * f, -i * c, 0f,
            0f, 0f, -f,
        )
    }

    /** Lets [v] pass up to 80 % of [limit], then bends it smoothly so it never exceeds the limit. */
    fun softLimit(v: Float, limit: Float): Float {
        if (limit <= 0f) return 0f
        val knee = 0.8f * limit
        val a = abs(v)
        if (a <= knee) return v
        val bent = knee + (limit - knee) * tanh((a - knee) / (limit - knee))
        return if (v < 0f) -bent else bent
    }
}

/**
 * Builds the warp mesh of one frame: for every output vertex the source texture coordinate to sample.
 * Each mesh row gets its own rotation (rolling shutter: a sensor row is exposed later than the row above).
 */
internal class GyroEisMesh(val columns: Int = 8, val rows: Int = 16) {
    val vertexCount = (columns + 1) * (rows + 1)
    val uv = FloatArray(vertexCount * 2)
    private val rowRotation = FloatArray((rows + 1) * 3)

    /**
     * @param crop fraction of width and height given up as stabilization margin
     * @param focalPx focal length in source pixels
     * @param midExposureNs gyro-clock time at the middle of the exposure of the first sensor row
     * @param skewNs rolling-shutter readout time
     */
    fun build(
        track: OrientationTrack, width: Int, height: Int, crop: Float, focalPx: Float,
        midExposureNs: Long, skewNs: Long, lookaheadNs: Long, deviceToCamera: FloatArray,
    ) {
        val smooth = FloatArray(4)
        val actual = FloatArray(4)
        val v = FloatArray(3)
        val frameTime = midExposureNs + skewNs / 2
        val ready = GyroEisMath.smoothedOrientation(track, frameTime, lookaheadNs, smooth) && focalPx > 1f
        val m = deviceToCamera
        val yawLimit = atan(crop * width * 0.5f / focalPx.coerceAtLeast(1f))
        val pitchLimit = atan(crop * height * 0.5f / focalPx.coerceAtLeast(1f))
        val rollLimit = atan(crop * height.toFloat() / width.coerceAtLeast(1)).coerceAtMost(0.07f)
        rowRotation.fill(0f)
        if (ready) {
            for (row in 0..rows) {
                // Source row that this output row mostly reads, as a fraction of the sensor readout.
                val readout = crop * 0.5f + (1f - crop) * row / rows
                // Output rows are counted from the bottom (v = 0) while the sensor reads from the top.
                track.sample(midExposureNs + (skewNs * (1f - readout)).toLong(), actual)
                GyroEisMath.relativeRotation(actual, smooth, v)
                rowRotation[row * 3] = GyroEisMath.softLimit(m[0] * v[0] + m[1] * v[1] + m[2] * v[2], pitchLimit)
                rowRotation[row * 3 + 1] = GyroEisMath.softLimit(m[3] * v[0] + m[4] * v[1] + m[5] * v[2], yawLimit)
                rowRotation[row * 3 + 2] = GyroEisMath.softLimit(m[6] * v[0] + m[7] * v[1] + m[8] * v[2], rollLimit)
            }
        }
        if (fill(width, height, crop, focalPx, 1f)) return
        // Combined axes can still leave the frame: keep the largest share of the correction that fits.
        var lo = 0f
        var hi = 1f
        repeat(8) {
            val mid = (lo + hi) * 0.5f
            if (fill(width, height, crop, focalPx, mid)) lo = mid else hi = mid
        }
        fill(width, height, crop, focalPx, lo)
    }

    /** Fills [uv] with [amount] of the correction. False if any vertex samples outside the source. */
    private fun fill(width: Int, height: Int, crop: Float, focalPx: Float, amount: Float): Boolean {
        val f = focalPx.coerceAtLeast(1f)
        var inside = true
        for (row in 0..rows) {
            val rx = rowRotation[row * 3] * amount
            val ry = rowRotation[row * 3 + 1] * amount
            val rz = rowRotation[row * 3 + 2] * amount
            val angle = sqrt(rx * rx + ry * ry + rz * rz)
            val s = if (angle > 1e-7f) sin(angle) / angle else 1f
            val c = cos(angle)
            val k = if (angle > 1e-7f) (1f - c) / (angle * angle) else 0.5f
            // Rodrigues rotation matrix.
            val m00 = c + k * rx * rx
            val m01 = k * rx * ry - s * rz
            val m02 = k * rx * rz + s * ry
            val m10 = k * ry * rx + s * rz
            val m11 = c + k * ry * ry
            val m12 = k * ry * rz - s * rx
            val m20 = k * rz * rx - s * ry
            val m21 = k * rz * ry + s * rx
            val m22 = c + k * rz * rz
            // Texture v grows upwards, image y grows downwards.
            val y = (0.5f - row.toFloat() / rows) * height * (1f - crop)
            for (col in 0..columns) {
                val x = (col.toFloat() / columns - 0.5f) * width * (1f - crop)
                val pz = m20 * x + m21 * y + m22 * f
                val sx = f * (m00 * x + m01 * y + m02 * f) / pz
                val sy = f * (m10 * x + m11 * y + m12 * f) / pz
                val u = sx / width + 0.5f
                val vv = 0.5f - sy / height
                if (u < 0f || u > 1f || vv < 0f || vv > 1f) inside = false
                val i = (row * (columns + 1) + col) * 2
                uv[i] = u
                uv[i + 1] = vv
            }
        }
        return inside
    }
}
