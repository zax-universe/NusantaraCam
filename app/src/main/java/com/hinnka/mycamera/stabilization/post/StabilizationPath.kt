package com.hinnka.mycamera.stabilization.post

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** User-facing knobs of the offline stabilizer. */
data class StabilizationSettings(
    /** 0 = off .. 1 = strongest smoothing. */
    val strength: Float = DEFAULT_STRENGTH,
    /** Upper bound of the constant zoom used to hide the borders exposed by the correction. */
    val maxZoom: Float = DEFAULT_MAX_ZOOM,
) {
    companion object {
        const val DEFAULT_STRENGTH = 0.5f
        const val DEFAULT_MAX_ZOOM = 1.25f
    }
}

/**
 * Per-frame stabilizing correction, ready to be turned into a GL matrix for any timestamp.
 *
 * The correction of frame i is the similarity (about the frame centre, y pointing DOWN, expressed
 * in display-orientation analysis pixels)
 *     out = exp(logScale[i] + j*rotation[i]) * in + (tx[i], ty[i])
 * followed by a constant zoom about the centre that hides the exposed borders.
 */
class StabilizationPath(
    val timestampsUs: LongArray,
    val rotation: FloatArray,
    val logScale: FloatArray,
    val tx: FloatArray,
    val ty: FloatArray,
    /** Constant zoom applied after the correction (>= 1). */
    val zoom: Float,
    /** Size of the display-orientation analysis frame that `tx`/`ty` are measured in. */
    val displayWidth: Int,
    val displayHeight: Int,
) {
    val frameCount: Int get() = timestampsUs.size

    /**
     * Row-major 3x3 matrix for Media3's `MatrixTransformation` (NDC space: x right, y UP,
     * -1..1 over the whole frame). It moves frame content forward, which is what the
     * vertex-shader-based effect expects.
     *
     * [frameWidth]/[frameHeight] are the effect-space frame dimensions (display orientation); only
     * their aspect ratio matters because rotation is not conformal in non-square NDC.
     */
    fun ndcMatrixAt(
        presentationTimeUs: Long,
        frameWidth: Int,
        frameHeight: Int,
        out: FloatArray = FloatArray(9),
    ): FloatArray {
        var rot = 0f
        var logS = 0f
        var dx = 0f
        var dy = 0f
        val n = frameCount
        if (n > 0) {
            val t = presentationTimeUs
            if (t <= timestampsUs[0]) {
                rot = rotation[0]; logS = logScale[0]; dx = tx[0]; dy = ty[0]
            } else if (t >= timestampsUs[n - 1]) {
                rot = rotation[n - 1]; logS = logScale[n - 1]; dx = tx[n - 1]; dy = ty[n - 1]
            } else {
                // Greatest index with timestamp <= t.
                var lo = 0
                var hi = n - 1
                while (lo < hi - 1) {
                    val mid = (lo + hi) ushr 1
                    if (timestampsUs[mid] <= t) lo = mid else hi = mid
                }
                val span = (timestampsUs[hi] - timestampsUs[lo]).coerceAtLeast(1L)
                val f = (t - timestampsUs[lo]).toFloat() / span.toFloat()
                rot = rotation[lo] + (rotation[hi] - rotation[lo]) * f
                logS = logScale[lo] + (logScale[hi] - logScale[lo]) * f
                dx = tx[lo] + (tx[hi] - tx[lo]) * f
                dy = ty[lo] + (ty[hi] - ty[lo]) * f
            }
        }
        val s = exp(logS.toDouble())
        val c = s * cos(rot.toDouble())
        val sn = s * sin(rot.toDouble())
        val aspect = frameHeight.toDouble() / frameWidth.toDouble() // H / W
        val z = zoom.toDouble()
        // M_ndc = F * M_pixel * F^-1 with F = diag(1/(W/2), -1/(H/2)): see Integration notes.
        out[0] = (z * c).toFloat()
        out[1] = (z * sn * aspect).toFloat()
        out[2] = (z * 2.0 * dx / displayWidth).toFloat()
        out[3] = (-z * sn / aspect).toFloat()
        out[4] = (z * c).toFloat()
        out[5] = (-z * 2.0 * dy / displayHeight).toFloat()
        out[6] = 0f
        out[7] = 0f
        out[8] = 1f
        return out
    }

    companion object {
        fun identity(timestampsUs: LongArray, displayWidth: Int, displayHeight: Int): StabilizationPath {
            val n = timestampsUs.size
            return StabilizationPath(
                timestampsUs, FloatArray(n), FloatArray(n), FloatArray(n), FloatArray(n),
                1f, displayWidth, displayHeight,
            )
        }
    }
}
