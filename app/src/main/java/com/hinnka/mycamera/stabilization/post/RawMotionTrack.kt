package com.hinnka.mycamera.stabilization.post

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Frame-to-frame camera motion measured by the native estimator, in the **coded** (undecoded
 * rotation) orientation of the video and in analysis-image pixels.
 *
 * Index 0 is the first frame and always holds identity motion. For i > 0 the arrays describe how
 * the content moved from frame i-1 to frame i as a similarity about the image centre
 * (`q = exp(logScale + i*rotation) * p + (tx, ty)`, y pointing down).
 *
 * Pure Kotlin on purpose: no Android classes, so it can be unit-tested on a desktop JVM.
 */
class RawMotionTrack(
    /** Presentation time of every analysed frame, relative to the first frame (first = 0). */
    val timestampsUs: LongArray,
    val tx: FloatArray,
    val ty: FloatArray,
    val rotation: FloatArray,
    val logScale: FloatArray,
    val quality: FloatArray,
    /** Analysis frame size in coded orientation. */
    val analysisWidth: Int,
    val analysisHeight: Int,
    /** MediaFormat.KEY_ROTATION: degrees clockwise to apply for display (0/90/180/270). */
    val displayRotationDegrees: Int,
) {
    val frameCount: Int get() = timestampsUs.size

    init {
        require(
            tx.size == frameCount && ty.size == frameCount && rotation.size == frameCount &&
                logScale.size == frameCount && quality.size == frameCount
        ) { "RawMotionTrack arrays must have the same length" }
    }

    fun toBytes(): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeInt(analysisWidth)
            out.writeInt(analysisHeight)
            out.writeInt(displayRotationDegrees)
            out.writeInt(frameCount)
            for (i in 0 until frameCount) {
                out.writeLong(timestampsUs[i])
                out.writeFloat(tx[i])
                out.writeFloat(ty[i])
                out.writeFloat(rotation[i])
                out.writeFloat(logScale[i])
                out.writeFloat(quality[i])
            }
        }
        return bos.toByteArray()
    }

    companion object {
        private const val MAGIC = 0x4E534D54 // "NSMT"

        /** Bump whenever the native estimator changes in a way that invalidates cached tracks. */
        const val FORMAT_VERSION = 1

        /** Returns null for unknown magic/version or truncated data, so callers simply re-analyse. */
        fun fromBytes(bytes: ByteArray): RawMotionTrack? = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != FORMAT_VERSION) return null
                val w = input.readInt()
                val h = input.readInt()
                val rot = input.readInt()
                val n = input.readInt()
                if (w <= 0 || h <= 0 || n < 0 || n > 5_000_000) return null
                val ts = LongArray(n)
                val tx = FloatArray(n)
                val ty = FloatArray(n)
                val r = FloatArray(n)
                val ls = FloatArray(n)
                val q = FloatArray(n)
                for (i in 0 until n) {
                    ts[i] = input.readLong()
                    tx[i] = input.readFloat()
                    ty[i] = input.readFloat()
                    r[i] = input.readFloat()
                    ls[i] = input.readFloat()
                    q[i] = input.readFloat()
                }
                RawMotionTrack(ts, tx, ty, r, ls, q, w, h, rot)
            }
        } catch (_: Exception) {
            null
        }
    }
}
