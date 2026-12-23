package com.hinnka.mycamera.cinematic

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optics of the simulated lens. Pure Kotlin (no Android classes) so it can be unit-tested on a desktop JVM.
 *
 * The f-number maps to blur strength exactly like the photo bokeh (`LensBlurParams.forAperture`):
 * f/1.2 and wider is full strength, and the blur falls off as 1.2 / f toward f/16.
 */
internal object CinematicOptics {
    const val MIN_APERTURE = 1.0f
    const val MAX_APERTURE = 16.0f
    const val DEFAULT_APERTURE = 2.0f

    /** Same reference as the photo pipeline: f/1.2 is Blur Amount 100%. */
    private const val FULL_BLUR_F_NUMBER = 1.2f

    /** Largest blur radius as a fraction of the working long edge (the photo pipeline uses 2%). */
    const val MAX_RADIUS_FRACTION = 0.025f

    /** Disparity distance (beyond the in-focus slab) at which the blur reaches its maximum. */
    const val DEPTH_SOFT_RANGE = 0.5f

    /** The gather runs at this long edge regardless of the encoded resolution. */
    const val WORKING_LONG_EDGE = 960
    const val TILE_PX = 16

    fun clampAperture(fNumber: Float): Float =
        if (fNumber.isFinite()) fNumber.coerceIn(MIN_APERTURE, MAX_APERTURE) else DEFAULT_APERTURE

    /** 1.0 at f/1.2 and wider, 0.075 at f/16. */
    fun blurAmount(fNumber: Float): Float = min(1f, FULL_BLUR_F_NUMBER / clampAperture(fNumber))

    /** Blur radius, in working-resolution pixels, of an object at full defocus. */
    fun cocScalePx(fNumber: Float, workLongEdgePx: Int): Float =
        blurAmount(fNumber) * MAX_RADIUS_FRACTION * workLongEdgePx

    /** Half width of the in-focus band (disparity units): the depth of field grows as the lens closes down. */
    fun focusSlab(fNumber: Float): Float {
        val t = ((clampAperture(fNumber) - MIN_APERTURE) / (MAX_APERTURE - MIN_APERTURE)).coerceIn(0f, 1f)
        return 0.03f + 0.20f * t
    }

    /** Working resolution: never larger than the source and at most [WORKING_LONG_EDGE] on the long side. */
    fun workingSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        val longEdge = max(srcWidth, srcHeight).coerceAtLeast(1)
        val scale = min(1f, WORKING_LONG_EDGE.toFloat() / longEdge)
        return max(2, (srcWidth * scale).roundToInt()) to max(2, (srcHeight * scale).roundToInt())
    }

    /** Size of the small frame handed to the depth model: long edge <= 504 (a multiple of 14), even dimensions. */
    const val AI_LONG_EDGE = 504

    fun aiInputSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        val longEdge = max(srcWidth, srcHeight).coerceAtLeast(1)
        val scale = min(1f, AI_LONG_EDGE.toFloat() / longEdge)
        fun even(v: Float) = max(2, (v.roundToInt() / 2) * 2)
        return even(srcWidth * scale) to even(srcHeight * scale)
    }

    /** CPU reference of the signed circle of confusion computed by the PREPARE shader (px, negative = near). */
    fun signedCocPx(disparity: Float, focusDisparity: Float, fNumber: Float, workLongEdgePx: Int): Float {
        val diff = disparity - focusDisparity
        val slab = focusSlab(fNumber) * if (diff > 0f) 1.25f else 1f
        val t = ((kotlin.math.abs(diff) - slab) / DEPTH_SOFT_RANGE).coerceIn(0f, 1f)
        val coc = cocScalePx(fNumber, workLongEdgePx) * t * t * (3f - 2f * t) * if (diff > 0f) 0.84f else 1f
        return if (diff > 0f) -coc else coc
    }
}
