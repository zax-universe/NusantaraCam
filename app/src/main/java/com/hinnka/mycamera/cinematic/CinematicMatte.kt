package com.hinnka.mycamera.cinematic

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Depth post-processing of the cinematic bokeh (pure Kotlin). The model's depth map is coarse (98x98 for the
 * small model), so its edges are snapped to the edges of the colour frame before the GPU turns it into blur.
 * Depth convention: normalized disparity, 1 = nearest, row 0 = top.
 */
internal object CinematicMatte {
    class Matte(val width: Int, val height: Int, val values: FloatArray)

    private const val FIT_LONG_EDGE = 192
    private const val EPSILON = 0.0016f

    /**
     * Fast guided filter: fits depth = a * luma + b in small windows at low resolution, then applies a and b to
     * the full-resolution luma. [argb] is the top-down colour frame of size [width] x [height]; the depth map
     * covers the same view and may have any size and aspect.
     */
    fun refine(argb: IntArray, width: Int, height: Int, depth: FloatArray, depthWidth: Int, depthHeight: Int): Matte {
        val luma = FloatArray(width * height) {
            val c = argb[it]
            (((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f) / 255f
        }
        val scale = min(1f, FIT_LONG_EDGE.toFloat() / max(width, height))
        val w = max(2, (width * scale).roundToInt())
        val h = max(2, (height * scale).roundToInt())
        // The window must reach across the blurred edge of a coarse depth map.
        val radius = (2f * w / depthWidth).roundToInt().coerceIn(4, 12)
        val i = resize(luma, width, height, w, h)
        val p = resize(depth, depthWidth, depthHeight, w, h)

        val meanI = boxBlur(i, w, h, radius)
        val meanP = boxBlur(p, w, h, radius)
        val meanIp = boxBlur(FloatArray(w * h) { i[it] * p[it] }, w, h, radius)
        val meanII = boxBlur(FloatArray(w * h) { i[it] * i[it] }, w, h, radius)
        val a = FloatArray(w * h) { (meanIp[it] - meanI[it] * meanP[it]) / (meanII[it] - meanI[it] * meanI[it] + EPSILON) }
        val b = FloatArray(w * h) { meanP[it] - a[it] * meanI[it] }

        val fullA = resize(boxBlur(a, w, h, radius), w, h, width, height)
        val fullB = resize(boxBlur(b, w, h, radius), w, h, width, height)
        return Matte(width, height, FloatArray(width * height) { (fullA[it] * luma[it] + fullB[it]).coerceIn(0f, 1f) })
    }

    /** Bilinear resize; averages 2x2 taps per output pixel so that shrinking does not alias badly. */
    fun resize(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        if (sw == dw && sh == dh) return src.copyOf()
        val out = FloatArray(dw * dh)
        val shrink = sw > dw * 3 / 2
        fun at(x: Float, y: Float): Float {
            val cx = x.coerceIn(0f, sw - 1f)
            val cy = y.coerceIn(0f, sh - 1f)
            val x0 = cx.toInt()
            val y0 = cy.toInt()
            val x1 = min(x0 + 1, sw - 1)
            val y1 = min(y0 + 1, sh - 1)
            val fx = cx - x0
            val fy = cy - y0
            val top = src[y0 * sw + x0] * (1f - fx) + src[y0 * sw + x1] * fx
            val bottom = src[y1 * sw + x0] * (1f - fx) + src[y1 * sw + x1] * fx
            return top * (1f - fy) + bottom * fy
        }
        val kx = sw.toFloat() / dw
        val ky = sh.toFloat() / dh
        for (y in 0 until dh) {
            val sy = (y + 0.5f) * ky - 0.5f
            for (x in 0 until dw) {
                val sx = (x + 0.5f) * kx - 0.5f
                out[y * dw + x] = if (shrink) {
                    0.25f * (at(sx - kx / 4, sy - ky / 4) + at(sx + kx / 4, sy - ky / 4) +
                        at(sx - kx / 4, sy + ky / 4) + at(sx + kx / 4, sy + ky / 4))
                } else at(sx, sy)
            }
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) blurLine(src, tmp, y * w, 1, w, radius)
        for (x in 0 until w) blurLine(tmp, out, x, w, h, radius)
        return out
    }

    private fun blurLine(src: FloatArray, dst: FloatArray, start: Int, step: Int, n: Int, radius: Int) {
        var sum = 0f
        for (k in -radius..radius) sum += src[start + k.coerceIn(0, n - 1) * step]
        for (i in 0 until n) {
            dst[start + i * step] = sum / (2 * radius + 1)
            sum += src[start + min(i + radius + 1, n - 1) * step] - src[start + max(i - radius, 0) * step]
        }
    }

    /**
     * Auto-focus target: the disparity of the nearest tenth of the frame, weighted towards the centre, so that the
     * subject wins over a near object at the border.
     */
    fun subjectDisparity(values: FloatArray, w: Int, h: Int): Float {
        val bins = FloatArray(64)
        var total = 0f
        for (y in h / 8 until h * 7 / 8) {
            val dy = (y + 0.5f) / h * 2f - 1f
            for (x in w / 8 until w * 7 / 8) {
                val dx = (x + 0.5f) / w * 2f - 1f
                val weight = max(0.2f, 1f - 0.4f * (dx * dx + dy * dy))
                bins[(values[y * w + x] * 63f + 0.5f).toInt().coerceIn(0, 63)] += weight
                total += weight
            }
        }
        var mass = 0f
        for (bin in 63 downTo 0) {
            mass += bins[bin]
            if (mass >= total * 0.1f && total > 0f) return bin / 63f
        }
        return 0.5f
    }

    /** Focus hysteresis: ignores model jitter but follows a real change of subject quickly. */
    fun followFocus(previous: Float, next: Float): Float {
        if (previous.isNaN()) return next
        val d = abs(next - previous)
        val gain = if (d < 0.016f) 0.05f else if (d < 0.055f) 0.22f else 0.5f
        return previous + (next - previous) * gain
    }

    /** Temporal filter: strong where depth barely changes (no flicker), weak where it moves (no ghosting). */
    fun blendOverTime(previous: FloatArray?, next: FloatArray): FloatArray {
        if (previous == null || previous.size != next.size) return next.copyOf()
        return FloatArray(next.size) {
            val t = ((abs(next[it] - previous[it]) - 0.02f) / 0.13f).coerceIn(0f, 1f)
            val gain = 0.3f + 0.6f * t * t * (3f - 2f * t)
            previous[it] + (next[it] - previous[it]) * gain
        }
    }
}
