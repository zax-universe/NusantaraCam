package com.hinnka.mycamera.stabilization.post

import java.nio.ByteBuffer

/** JNI boundary of the offline video motion estimator (cpp/video_stab). */
internal object VideoMotionNative {
    init {
        System.loadLibrary("my-native-lib")
    }

    /** Returns 0 when the analysis size is unsupported or allocation fails. */
    external fun nativeCreate(analysisWidth: Int, analysisHeight: Int): Long

    external fun nativeRelease(handle: Long)

    /**
     * Feeds one decoded luma plane. [plane] must be a direct buffer; [out] receives
     * {tx, ty, rotation, logScale, quality, tracked, inliers} and must hold at least 7 floats.
     * Returns false when the frame could not be processed.
     */
    external fun nativeAddFrame(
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
}
