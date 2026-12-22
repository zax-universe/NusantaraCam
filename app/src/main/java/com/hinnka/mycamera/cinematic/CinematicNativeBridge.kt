package com.hinnka.mycamera.cinematic

import java.nio.ByteBuffer

internal object CinematicNativeBridge {
    init {
        runCatching { System.loadLibrary("my-native-lib") }
    }

    external fun nativeCreate(analysisWidth: Int, analysisHeight: Int): Long
    external fun nativeRelease(handle: Long)
    /**
     * Feeds one luma plane (direct ByteBuffer).
     * [out] = {tx, ty, rotation, logScale, quality, tracked, inliers, source, txN, tyN, scale}
     * source: 0=visual 1=gyro 2=hybrid
     */
    external fun nativeProcessFrame(
        handle: Long,
        plane: ByteBuffer,
        byteOffset: Int,
        srcWidth: Int,
        srcHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        bytesPerSample: Int,
        out: FloatArray,
    ): Boolean

    external fun nativeReset(handle: Long)

    external fun nativeConfigure(
        handle: Long,
        maxCropFraction: Float,
        strength: Float,
        deadbandPx: Float,
        smoothingAlpha: Float,
        lookaheadFrames: Int,
    )

    external fun nativeSetGyroDelta(
        handle: Long,
        rx: Float,
        ry: Float,
        rz: Float,
        confidence: Float,
    )

    external fun nativeSetHorizon(handle: Long, enabled: Boolean, rollRad: Float)

    external fun nativeGetStats(handle: Long, out: IntArray)
}
