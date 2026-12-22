package com.hinnka.mycamera.cinematic

import android.opengl.Matrix
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

enum class CinematicQualityTier(val label: String) {
    LIGHT("Light"),
    MEDIUM("Medium"),
    FULL("Full"),
}

enum class CinematicStrength(val value: Float, val labelKey: String) {
    OFF(0f, "off"),
    LOW(0.55f, "low"),
    HIGH(1f, "high");
}

data class CinematicEngineConfig(
    val tier: CinematicQualityTier = CinematicQualityTier.MEDIUM,
    val strength: CinematicStrength = CinematicStrength.HIGH,
    /** Analysis downscale long edge. */
    val analysisLongEdge: Int = when (tier) {
        CinematicQualityTier.LIGHT -> 320
        CinematicQualityTier.MEDIUM -> 480
        CinematicQualityTier.FULL -> 640
    },
    /** EMA alpha for path smoothing (higher = more responsive / less smoothing). */
    val smoothingAlpha: Float = when (tier) {
        CinematicQualityTier.LIGHT -> 0.12f
        CinematicQualityTier.MEDIUM -> 0.08f
        CinematicQualityTier.FULL -> 0.06f
    },
    /** Max crop fraction allowed for correction (each side budget expressed as overscan). */
    val maxCropFraction: Float = when (tier) {
        CinematicQualityTier.LIGHT -> 0.08f
        CinematicQualityTier.MEDIUM -> 0.12f
        CinematicQualityTier.FULL -> 0.15f
    },
    /** Deadband in analysis pixels; tiny motion below this is fully damped. */
    val deadbandPx: Float = 0.35f,
    /** Lookahead frames (0 = no lookahead). Capped per tier. */
    val lookaheadFrames: Int = when (tier) {
        CinematicQualityTier.LIGHT -> 0
        CinematicQualityTier.MEDIUM -> 1
        CinematicQualityTier.FULL -> 2
    },
    /** Enable gyro fusion when sensor is available. */
    val gyroFusionEnabled: Boolean = tier != CinematicQualityTier.LIGHT,
    /** Horizon lock mode. */
    val horizonMode: CinematicHorizonMode = CinematicHorizonMode.OFF,
)

data class CinematicFrameTransform(
    /** 4x4 column-major matrix to apply in clip space (after crop) for stabilization. */
    val clipMatrix: FloatArray = IDENTITY.copyOf(),
    /** Crop rect as [x, y, w, h] in normalized texture coords. */
    val cropRect: FloatArray = floatArrayOf(0f, 0f, 1f, 1f),
    val appliedCropFraction: Float = 0f,
    val valid: Boolean = false,
    val source: Int = 0, // 0 visual, 1 gyro, 2 hybrid
) {
    companion object {
        val IDENTITY: FloatArray = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val DEFAULT = CinematicFrameTransform()
    }
}

interface CinematicStabilizer {
    fun configure(config: CinematicEngineConfig, analysisWidth: Int, analysisHeight: Int)
    /** Feed one analyzed-frame motion (in analysis pixels/radians). Returns transform for this frame. */
    fun onMotion(tx: Float, ty: Float, rotation: Float, logScale: Float, quality: Float): CinematicFrameTransform
    fun reset()
    fun release()
}

/**
 * Realtime 4-DOF stabilizer: cumulative camera path + EMA smoothing + bounded correction.
 * Pure Kotlin, no allocations in steady state. Used as fallback/reference; primary path is native.
 */
class RealtimeCinematicStabilizer : CinematicStabilizer {
    private var config = CinematicEngineConfig()
    private var analysisW = 480
    private var analysisH = 270
    // cumulative camera motion (path)
    private var pathX = 0f
    private var pathY = 0f
    private var pathR = 0f
    private var pathS = 0f // log scale
    // smoothed path
    private var smoothX = 0f
    private var smoothY = 0f
    private var smoothR = 0f
    private var smoothS = 0f
    private var frameCount = 0
    private val outMatrix = FloatArray(16)

    override fun configure(config: CinematicEngineConfig, analysisWidth: Int, analysisHeight: Int) {
        this.config = config
        this.analysisW = analysisWidth.coerceAtLeast(64)
        this.analysisH = analysisHeight.coerceAtLeast(64)
        reset()
    }

    override fun reset() {
        pathX = 0f; pathY = 0f; pathR = 0f; pathS = 0f
        smoothX = 0f; smoothY = 0f; smoothR = 0f; smoothS = 0f
        frameCount = 0
    }

    override fun release() = reset()

    override fun onMotion(
        tx: Float, ty: Float, rotation: Float, logScale: Float, quality: Float
    ): CinematicFrameTransform {
        if (config.strength == CinematicStrength.OFF) return CinematicFrameTransform.DEFAULT

        // Accumulate observed camera motion (content moved by motion => camera opposite)
        val q = quality.coerceIn(0f, 1f)
        // Low-quality estimates: dampen update to avoid chasing bad matches.
        val trust = if (q < 0.15f) 0f else min(1f, (q - 0.15f) / 0.35f)
        val dx = deadband(tx) * trust
        val dy = deadband(ty) * trust
        val dr = deadband(rotation, config.deadbandPx / 500f) * trust
        val ds = deadband(logScale, config.deadbandPx / 1000f) * trust

        pathX += dx; pathY += dy; pathR += dr; pathS += ds

        // EMA smoothing toward path (adaptive: when trust low, follow path more to avoid lag drift)
        val baseAlpha = config.smoothingAlpha
        val alpha = (baseAlpha + (1f - trust) * 0.10f).coerceIn(0.02f, 0.35f)
        smoothX += alpha * (pathX - smoothX)
        smoothY += alpha * (pathY - smoothY)
        smoothR += alpha * (pathR - smoothR)
        smoothS += alpha * (pathS - smoothS)

        // Correction = smoothed - actual path (bring frame toward smooth camera trajectory)
        var cx = (smoothX - pathX) * config.strength.value
        var cy = (smoothY - pathY) * config.strength.value
        var cr = (smoothR - pathR) * config.strength.value
        var cs = (smoothS - pathS) * config.strength.value

        // Limit correction to crop budget. Convert pixel translation to normalized clip.
        val maxCrop = config.maxCropFraction
        val halfW = analysisW * 0.5f
        val halfH = analysisH * 0.5f
        // Approximate normalized translation limit (conservative, ignores rotation coupling)
        val maxTxN = maxCrop * 2f
        val maxTyN = maxCrop * 2f
        var txN = (cx / halfW)
        var tyN = -(cy / halfH) // image y down -> clip y up
        txN = txN.coerceIn(-maxTxN, maxTxN)
        tyN = tyN.coerceIn(-maxTyN, maxTyN)
        // limit rotation/scale
        val maxRot = maxCrop * 1.5f // radians-ish small bound
        cr = cr.coerceIn(-maxRot, maxRot)
        val maxScaleLog = maxCrop * 0.8f
        cs = cs.coerceIn(-maxScaleLog, maxScaleLog)

        // If we clamped translation heavily, bias path toward smooth to prevent runaway drift.
        val clampedX = (txN * halfW)
        val clampedY = -(tyN * halfH)
        if (abs(cx) > 1e-3f) pathX += (cx - clampedX) * 0.15f
        if (abs(cy) > 1e-3f) pathY += (cy - clampedY) * 0.15f
        if (abs(cr - (smoothR - pathR) * config.strength.value) > 1e-4f) pathR += ((smoothR - pathR) * config.strength.value - cr) * 0.15f
        if (abs(cs - (smoothS - pathS) * config.strength.value) > 1e-4f) pathS += ((smoothS - pathS) * config.strength.value - cs) * 0.15f

        var scale = (exp(cs)).coerceIn(1f - maxCrop, 1f + maxCrop)
        // Inscribed crop guarantee: never zoom out below 1.0 (would reveal borders)
        scale = scale.coerceIn(1f, 1f + maxCrop)

        Matrix.setIdentityM(outMatrix, 0)
        // Apply in clip space: translate then rotate then scale around center.
        Matrix.translateM(outMatrix, 0, txN, tyN, 0f)
        Matrix.rotateM(outMatrix, 0, (cr * 180f / Math.PI.toFloat()), 0f, 0f, 1f)
        Matrix.scaleM(outMatrix, 0, scale, scale, 1f)

        // Crop: zoom in slightly to hide borders. Use dynamic margin based on applied correction.
        val usedCrop = max(
            max(abs(txN) * 0.5f, abs(tyN) * 0.5f),
            max(abs(scale - 1f), abs(cr) * 0.5f)
        )
        val baseCrop = maxCrop * 0.55f // static base overscan to give room
        val crop = (baseCrop + usedCrop * 0.25f).coerceIn(baseCrop, maxCrop)
        val cropRect = floatArrayOf(crop, crop, 1f - 2f * crop, 1f - 2f * crop)

        frameCount++
        return CinematicFrameTransform(
            clipMatrix = outMatrix.copyOf(),
            cropRect = cropRect,
            appliedCropFraction = crop,
            valid = true,
            source = 0,
        )
    }

    private fun deadband(v: Float, band: Float = config.deadbandPx): Float {
        val a = abs(v)
        return if (a <= band) 0f else (v - if (v > 0f) band else -band)
    }
}
