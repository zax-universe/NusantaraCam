package com.hinnka.mycamera.stabilization.post

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Turns the raw frame-to-frame motion into a smooth virtual camera path and the per-frame
 * correction that moves every frame onto it.
 *
 *   P_i = A_i * ... * A_1        where the frame-0 content sits in frame i (shaky trajectory)
 *   S_i = smooth(P_i)            desired trajectory
 *   C_i = S_i * P_i^-1           correction applied to frame i
 *
 * Because C_i keeps only the *difference* between the shaky and the smooth trajectory, slow
 * drift of the integrated motion cancels out and is never visible.
 *
 * Pure Kotlin (no Android classes), cheap enough (milliseconds for thousands of frames) to be
 * re-run live while the strength slider is dragged.
 */
object StabilizationSolver {

    /** Gaussian sigma in seconds for strength 0..1. */
    private fun sigmaSeconds(strength: Float): Double = 0.10 + 1.40 * strength.coerceIn(0f, 1f)

    fun solve(track: RawMotionTrack, settings: StabilizationSettings): StabilizationPath {
        val n = track.frameCount
        val rotDeg = ((track.displayRotationDegrees % 360) + 360) % 360
        val swap = rotDeg == 90 || rotDeg == 270
        val dispW = if (swap) track.analysisHeight else track.analysisWidth
        val dispH = if (swap) track.analysisWidth else track.analysisHeight
        if (n < 3 || settings.strength <= 0.001f) {
            return StabilizationPath.identity(track.timestampsUs, dispW, dispH)
        }

        // 1) Cumulative shaky trajectory in display orientation.
        val pTheta = DoubleArray(n)
        val pLog = DoubleArray(n)
        val pbx = DoubleArray(n)
        val pby = DoubleArray(n)
        var theta = 0.0
        var logS = 0.0
        var bx = 0.0
        var by = 0.0
        for (i in 1 until n) {
            val tx = track.tx[i].toDouble()
            val ty = track.ty[i].toDouble()
            val dx: Double
            val dy: Double
            when (rotDeg) {
                90 -> { dx = -ty; dy = tx }
                180 -> { dx = -tx; dy = -ty }
                270 -> { dx = ty; dy = -tx }
                else -> { dx = tx; dy = ty }
            }
            val r = track.rotation[i].toDouble()
            val l = track.logScale[i].toDouble()
            val s = exp(l)
            val c = s * cos(r)
            val sn = s * sin(r)
            val nbx = c * bx - sn * by + dx
            val nby = sn * bx + c * by + dy
            bx = nbx
            by = nby
            theta += r
            logS += l
            pTheta[i] = theta
            pLog[i] = logS
            pbx[i] = bx
            pby[i] = by
        }

        // 2) Smooth the trajectory.
        val fps = estimateFps(track.timestampsUs)
        val sigmaFrames = sigmaSeconds(settings.strength) * fps
        val sTheta = gaussianSmooth(pTheta, sigmaFrames)
        val sLog = gaussianSmooth(pLog, sigmaFrames)
        val sbx = gaussianSmooth(pbx, sigmaFrames)
        val sby = gaussianSmooth(pby, sigmaFrames)

        // 3) Correction C_i = S_i * P_i^-1.
        val cTheta = DoubleArray(n)
        val cLog = DoubleArray(n)
        val cbx = DoubleArray(n)
        val cby = DoubleArray(n)
        for (i in 0 until n) {
            cTheta[i] = sTheta[i] - pTheta[i]
            cLog[i] = sLog[i] - pLog[i]
            val s = exp(cLog[i])
            val car = s * cos(cTheta[i])
            val cai = s * sin(cTheta[i])
            cbx[i] = sbx[i] - (car * pbx[i] - cai * pby[i])
            cby[i] = sby[i] - (cai * pbx[i] + car * pby[i])
        }

        // 4) Respect the zoom budget: shrink the correction where it would need more than maxZoom.
        val halfW = dispW / 2.0
        val halfH = dispH / 2.0
        val zLimit = max(1.0, settings.maxZoom.toDouble())
        val alpha = DoubleArray(n) { 1.0 }
        for (i in 0 until n) {
            if (requiredZoom(cLog[i], cTheta[i], cbx[i], cby[i], halfW, halfH) <= zLimit) continue
            var lo = 0.0
            var hi = 1.0
            repeat(24) {
                val mid = 0.5 * (lo + hi)
                val z = requiredZoom(cLog[i] * mid, cTheta[i] * mid, cbx[i] * mid, cby[i] * mid, halfW, halfH)
                if (z <= zLimit) lo = mid else hi = mid
            }
            alpha[i] = lo
        }
        // min-filter then box blur: the blurred value never exceeds the per-frame limit, but the
        // correction fades in and out smoothly instead of jumping.
        val radius = (0.5 * fps).roundToInt().coerceIn(2, 60)
        val limited = boxBlur(minFilter(alpha, radius), radius)

        val rot = FloatArray(n)
        val ls = FloatArray(n)
        val tx = FloatArray(n)
        val ty = FloatArray(n)
        var zoom = 1.0
        for (i in 0 until n) {
            val a = limited[i]
            rot[i] = (cTheta[i] * a).toFloat()
            ls[i] = (cLog[i] * a).toFloat()
            tx[i] = (cbx[i] * a).toFloat()
            ty[i] = (cby[i] * a).toFloat()
            zoom = max(zoom, requiredZoom(cLog[i] * a, cTheta[i] * a, cbx[i] * a, cby[i] * a, halfW, halfH))
        }
        if (zoom > 1.0) zoom *= 1.003 // sampling margin so interpolation never reads outside the frame
        return StabilizationPath(track.timestampsUs, rot, ls, tx, ty, zoom.toFloat(), dispW, dispH)
    }

    /**
     * Smallest constant zoom Z so that the corrected frame `Z * C(v)` still covers the output
     * rectangle [-halfW,halfW] x [-halfH,halfH]. Everything is in display analysis pixels, y down.
     */
    internal fun requiredZoom(
        logC: Double, thetaC: Double, cbx: Double, cby: Double, halfW: Double, halfH: Double,
    ): Double {
        val s = exp(logC)
        val car = s * cos(thetaC)
        val cai = s * sin(thetaC)
        val d = s * s
        // v(w) = w * u/Ca - Cb/Ca with w = 1/Z must stay inside the source rectangle.
        val rr = -(cbx * car + cby * cai) / d
        val ri = -(cby * car - cbx * cai) / d
        var wMax = 1.0
        for (sx in doubleArrayOf(-1.0, 1.0)) {
            for (sy in doubleArrayOf(-1.0, 1.0)) {
                val ux = sx * halfW
                val uy = sy * halfH
                val qr = (ux * car + uy * cai) / d
                val qi = (uy * car - ux * cai) / d
                wMax = min(wMax, maxW(qr, rr, halfW))
                wMax = min(wMax, maxW(qi, ri, halfH))
            }
        }
        return if (wMax <= 1e-3) 1000.0 else 1.0 / wMax
    }

    /** Largest w in [0,1] with |w*q + r| <= half. */
    private fun maxW(q: Double, r: Double, half: Double): Double {
        if (abs(r) > half) return 0.0
        if (abs(q) < 1e-12) return 1.0
        val bound = if (q > 0) (half - r) / q else (-half - r) / q
        return bound.coerceIn(0.0, 1.0)
    }

    private fun estimateFps(timestampsUs: LongArray): Double {
        if (timestampsUs.size < 2) return 30.0
        val deltas = LongArray(timestampsUs.size - 1) { timestampsUs[it + 1] - timestampsUs[it] }
        deltas.sort()
        val median = deltas[deltas.size / 2]
        return if (median > 0) (1_000_000.0 / median).coerceIn(5.0, 240.0) else 30.0
    }

    /** Gaussian smoothing with odd (point) reflection, which preserves linear trends at the ends. */
    internal fun gaussianSmooth(x: DoubleArray, sigma: Double): DoubleArray {
        val n = x.size
        if (sigma < 0.3 || n < 2) return x.copyOf()
        val radius = ceil(3.0 * sigma).toInt().coerceAtLeast(1)
        val kernel = DoubleArray(2 * radius + 1) {
            val d = (it - radius) / sigma
            exp(-0.5 * d * d)
        }
        val sum = kernel.sum()
        for (i in kernel.indices) kernel[i] /= sum
        fun at(i: Int): Double = when {
            i < 0 -> 2.0 * x[0] - x[min(-i, n - 1)]
            i >= n -> 2.0 * x[n - 1] - x[max(2 * (n - 1) - i, 0)]
            else -> x[i]
        }
        return DoubleArray(n) { i ->
            var acc = 0.0
            for (k in -radius..radius) acc += kernel[k + radius] * at(i + k)
            acc
        }
    }

    private fun minFilter(x: DoubleArray, radius: Int): DoubleArray {
        val n = x.size
        return DoubleArray(n) { i ->
            var m = x[i]
            for (k in max(0, i - radius)..min(n - 1, i + radius)) m = min(m, x[k])
            m
        }
    }

    private fun boxBlur(x: DoubleArray, radius: Int): DoubleArray {
        val n = x.size
        return DoubleArray(n) { i ->
            var acc = 0.0
            var cnt = 0
            for (k in max(0, i - radius)..min(n - 1, i + radius)) {
                acc += x[k]
                cnt++
            }
            acc / cnt
        }
    }
}
