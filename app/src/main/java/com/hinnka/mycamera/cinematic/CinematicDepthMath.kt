package com.hinnka.mycamera.cinematic

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/*
 * Pure-Kotlin helpers of the cinematic video mode (no Android classes), unit-tested on a desktop JVM.
 * Depth convention everywhere: normalized DISPARITY in [0,1], 1 = nearest, row 0 = top of the image.
 */

/** Rack-focus: the focus plane glides to its target instead of jumping, like a focus puller. */
internal class RackFocusSmoother(
    initial: Float = 0.5f,
    /** Time constant of the exponential approach, seconds. */
    private val timeConstantSeconds: Float = 0.18f,
    /** Hard limit of the focus plane speed, disparity units per second. */
    private val maxSpeedPerSecond: Float = 2.5f,
) {
    var current: Float = initial.coerceIn(0f, 1f)
        private set

    fun reset(value: Float) {
        current = value.coerceIn(0f, 1f)
    }

    fun update(target: Float, dtSeconds: Float): Float {
        val t = target.coerceIn(0f, 1f)
        val dt = dtSeconds.coerceIn(0f, 0.5f)
        if (dt <= 0f) return current
        val alpha = 1f - exp(-dt / timeConstantSeconds)
        var delta = (t - current) * alpha
        val limit = maxSpeedPerSecond * dt
        delta = delta.coerceIn(-limit, limit)
        current = (current + delta).coerceIn(0f, 1f)
        return current
    }
}

/**
 * Exponential smoothing of successive depth maps. The model normalizes every frame on its own, so
 * without this the background "breathes" from frame to frame.
 */
internal class DepthTemporalFilter(private val alpha: Float = 0.55f) {
    private var state: FloatArray? = null
    private var width = 0
    private var height = 0

    fun reset() {
        state = null
    }

    /** Returns the smoothed map (a fresh array; the caller may keep it). */
    fun update(values: FloatArray, w: Int, h: Int): FloatArray {
        require(values.size == w * h) { "Depth size mismatch" }
        val prev = state
        val out = if (prev == null || width != w || height != h) {
            values.copyOf()
        } else {
            FloatArray(values.size) { prev[it] + alpha * (values[it] - prev[it]) }
        }
        for (i in out.indices) out[i] = out[i].coerceIn(0f, 1f)
        state = out.copyOf()
        width = w
        height = h
        return out
    }
}

internal object CinematicFocusMath {
    /** Median disparity of a small square patch around a normalized image point (0..1, origin top-left). */
    fun sampleDisparity(
        values: FloatArray, w: Int, h: Int, nx: Float, ny: Float, radiusFraction: Float = 0.03f,
    ): Float {
        require(values.size == w * h)
        val cx = (nx.coerceIn(0f, 1f) * (w - 1)).roundToInt()
        val cy = (ny.coerceIn(0f, 1f) * (h - 1)).roundToInt()
        val r = max(1, (radiusFraction * max(w, h)).roundToInt())
        val patch = ArrayList<Float>((2 * r + 1) * (2 * r + 1))
        for (y in max(0, cy - r)..min(h - 1, cy + r)) {
            for (x in max(0, cx - r)..min(w - 1, cx + r)) patch.add(values[y * w + x])
        }
        patch.sort()
        return patch[patch.size / 2]
    }

    /** Fallback when no subject is detected: median of the central 20% of the frame. */
    fun centerDisparity(values: FloatArray, w: Int, h: Int): Float = sampleDisparity(values, w, h, 0.5f, 0.5f, 0.10f)

    /**
     * Tap-to-focus tracking: the locked disparity follows the depth at the tapped spot, but only while it stays
     * close to the locked value (same subject). A jump means something else moved in, so the lock is kept.
     */
    fun trackLockedDisparity(locked: Float, sampled: Float, maxJump: Float = 0.12f, gain: Float = 0.35f): Float =
        if (abs(sampled - locked) <= maxJump) locked + (sampled - locked) * gain else locked
}

/** Decoding of DEPTH16 images from a hardware depth camera (ToF / "bokeh lens"). */
internal object Depth16 {
    const val RANGE_MASK = 0x1FFF

    /** Confidence in [0,1]: 0 -> 100%, 1 -> 0%, n -> (n-1)/7, as documented for ImageFormat.DEPTH16. */
    fun confidence(sample: Int): Float {
        val c = (sample shr 13) and 0x7
        return if (c == 0) 1f else (c - 1) / 7f
    }

    /**
     * Converts a DEPTH16 plane to disparity (1 / range). Pixels without a valid, confident range become NaN;
     * [fillHoles] then fills them from the nearest valid neighbour on the same row/column sweep.
     * [samples] are 16-bit values (use `toInt() and 0xFFFF`), [rowStride] is in samples.
     */
    fun toDisparity(
        samples: ShortArray, w: Int, h: Int, rowStride: Int, minConfidence: Float = 0.3f,
        minRangeMm: Int = 150, maxRangeMm: Int = 8000,
    ): FloatArray {
        val out = FloatArray(w * h) { Float.NaN }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val s = samples[y * rowStride + x].toInt() and 0xFFFF
                val range = s and RANGE_MASK
                if (range < minRangeMm || range > maxRangeMm || confidence(s) < minConfidence) continue
                out[y * w + x] = 1000f / range
            }
        }
        return fillHoles(out, w, h)
    }

    /** Fills NaN holes with the nearest valid value (two sweeps), so the map has no gaps. All-NaN stays NaN. */
    fun fillHoles(v: FloatArray, w: Int, h: Int): FloatArray {
        val out = v.copyOf()
        // Forward then backward sweep along rows, then along columns.
        for (y in 0 until h) {
            var last = Float.NaN
            for (x in 0 until w) { val i = y * w + x; if (out[i].isNaN()) out[i] = last else last = out[i] }
            last = Float.NaN
            for (x in w - 1 downTo 0) { val i = y * w + x; if (out[i].isNaN()) out[i] = last else last = out[i] }
        }
        for (x in 0 until w) {
            var last = Float.NaN
            for (y in 0 until h) { val i = y * w + x; if (out[i].isNaN()) out[i] = last else last = out[i] }
            last = Float.NaN
            for (y in h - 1 downTo 0) { val i = y * w + x; if (out[i].isNaN()) out[i] = last else last = out[i] }
        }
        return out
    }
}

/**
 * Maps raw disparity (any scale) to [0,1] using robust percentiles that are themselves smoothed over time, so
 * the focus plane does not drift when a far wall briefly leaves the frame.
 */
internal class DisparityNormalizer(private val lowPercentile: Float = 0.02f, private val highPercentile: Float = 0.98f, private val alpha: Float = 0.1f) {
    private var lo = Float.NaN
    private var hi = Float.NaN

    fun reset() { lo = Float.NaN; hi = Float.NaN }

    fun normalize(values: FloatArray): FloatArray {
        val sorted = values.filter { it.isFinite() }.sorted()
        if (sorted.isEmpty()) return FloatArray(values.size) { 0.5f }
        val l = sorted[((sorted.size - 1) * lowPercentile).toInt()]
        val hgh = sorted[((sorted.size - 1) * highPercentile).toInt()]
        lo = if (lo.isNaN()) l else lo + alpha * (l - lo)
        hi = if (hi.isNaN()) hgh else hi + alpha * (hgh - hi)
        val span = max(hi - lo, 1e-6f)
        return FloatArray(values.size) { ((values[it] - lo) / span).coerceIn(0f, 1f) }
    }
}

/** Aligns the field of view of a depth camera with the main camera (concentric axes, small baseline). */
internal object FovAlignment {
    /** Horizontal field of view in radians from sensor width and focal length (same units). */
    fun horizontalFov(sensorWidth: Float, focalLength: Float): Float =
        (2.0 * kotlin.math.atan((sensorWidth / (2f * focalLength)).toDouble())).toFloat()

    /**
     * Centered crop (fractions of the depth image, 0..1) that matches the main camera's view. Returns null when
     * the depth camera sees LESS than the main camera (it cannot cover the frame) so the caller falls back to AI.
     * Crop = [left, top, right, bottom] in depth-image fractions; the aspect ratio of the main camera is kept.
     */
    fun cropForMainView(depthFovH: Float, mainFovH: Float, depthAspect: Float, mainAspect: Float): FloatArray? {
        if (mainFovH > depthFovH * 1.02f) return null
        val visibleW = (tan(mainFovH / 2f) / tan(depthFovH / 2f)).coerceIn(0.05f, 1f)
        // Height fraction that keeps the main camera's aspect inside the depth image.
        val visibleH = (visibleW * depthAspect / mainAspect).coerceIn(0.05f, 1f)
        val w = if (visibleH >= 1f) mainAspect / depthAspect else visibleW
        val finalW = min(1f, if (visibleH >= 1f) w else visibleW)
        val finalH = min(1f, visibleH)
        return floatArrayOf((1f - finalW) / 2f, (1f - finalH) / 2f, (1f + finalW) / 2f, (1f + finalH) / 2f)
    }
}
