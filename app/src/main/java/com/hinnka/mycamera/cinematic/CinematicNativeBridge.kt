package com.hinnka.mycamera.cinematic

import java.nio.ByteBuffer

internal object CinematicNativeBridge {
    init {
        runCatching { System.loadLibrary("my-native-lib") }
    }

    external fun nativeCreate(analysisWidth: Int, analysisHeight: Int): Long
    external fun nativeRelease(handle: Long)
    /**
     * Feeds one luma plane (direct ByteBuffer). [out] = {tx, ty, rotation, logScale, quality, tracked, inliers}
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
}
