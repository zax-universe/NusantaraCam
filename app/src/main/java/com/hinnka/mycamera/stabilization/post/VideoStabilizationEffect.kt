package com.hinnka.mycamera.stabilization.post

import android.graphics.Matrix
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation

/**
 * Media3 video effect that moves every frame onto the stabilized path.
 *
 * It is a plain [MatrixTransformation]: the matrix is looked up by presentation time, so the very
 * same effect works in the ExoPlayer preview (`setVideoEffects`) and in the Transformer export.
 * Without a path it applies the identity, which keeps it safe to leave in the preview chain while
 * the user toggles stabilization (an effect that reports `isNoOp` could be dropped from the graph).
 *
 * Put it BEFORE the LUT effect: geometry first, colour after.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class VideoStabilizationEffect : MatrixTransformation {

    @Volatile
    private var path: StabilizationPath? = null

    @Volatile
    private var frameWidth = 0

    @Volatile
    private var frameHeight = 0

    /**
     * Diagnostic aid: shifts the lookup time. Leave at 0. If a device reports frame timestamps that
     * are offset from the decoder's (the stabilized video then looks *worse* than the original),
     * a constant offset of one or two frame durations here confirms it.
     */
    @Volatile
    var timeOffsetUs: Long = 0L

    fun setPath(newPath: StabilizationPath?) {
        path = newPath
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        frameWidth = inputWidth
        frameHeight = inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val matrix = Matrix()
        val current = path ?: return matrix
        if (frameWidth <= 0 || frameHeight <= 0) return matrix
        matrix.setValues(current.ndcMatrixAt(presentationTimeUs + timeOffsetUs, frameWidth, frameHeight))
        return matrix
    }
}
