package com.hinnka.mycamera.lut

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Estimates camera translation from an already-recorded clip. This is deliberately separate from
 * the realtime camera/gyro pipeline: imported clips do not reliably contain sensor timestamps.
 * Analysis is low-resolution block matching, followed by trajectory smoothing.
 */
class OfflineEisMotionAnalyzer(
    private val sampleIntervalUs: Long = 100_000L,
    private val analysisWidth: Int = 160,
    private val smoothingRadius: Int = 8,
) {
    data class MotionSample(
        val timeUs: Long,
        val correctionX: Float,
        val correctionY: Float,
        /** Optional per-frame MGC row homographies (12 rows * 9 floats). When present, mesh warp is used. */
        val rowHomographies: FloatArray? = null,
    )
    data class MotionPath(
        val samples: List<MotionSample>,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val usesMeshWarp: Boolean = false,
    ) {
        fun correctionAt(timeUs: Long): Pair<Float, Float> {
            val s = sampleAt(timeUs) ?: return 0f to 0f
            if (timeUs <= samples.first().timeUs || timeUs >= samples.last().timeUs) return s.correctionX to s.correctionY
            // linear interp for translation path
            val right = samples.binarySearch { it.timeUs.compareTo(timeUs) }.let { if (it >= 0) it else -it - 1 }
            val a = samples[right - 1]
            val b = samples[right]
            val t = ((timeUs - a.timeUs).toFloat() / (b.timeUs - a.timeUs).coerceAtLeast(1L)).coerceIn(0f, 1f)
            return (a.correctionX + (b.correctionX - a.correctionX) * t) to
                (a.correctionY + (b.correctionY - a.correctionY) * t)
        }

        fun sampleAt(timeUs: Long): MotionSample? {
            if (samples.isEmpty()) return null
            if (timeUs <= samples.first().timeUs) return samples.first()
            if (timeUs >= samples.last().timeUs) return samples.last()
            val idx = samples.binarySearch { it.timeUs.compareTo(timeUs) }.let { if (it >= 0) it else -it - 1 }
            // pick nearest for mesh warp (no interp of matrices)
            val a = samples[idx - 1]
            val b = samples[idx]
            return if ((timeUs - a.timeUs) <= (b.timeUs - timeUs)) a else b
        }
    }

    suspend fun analyze(context: Context, uri: Uri, strength: Float = 1f): MotionPath? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.times(1_000L) ?: return@withContext null
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (durationUs <= 0L || rawWidth <= 0 || rawHeight <= 0) return@withContext null
            val sourceWidth = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
            val sourceHeight = if (rotation == 90 || rotation == 270) rawWidth else rawHeight
            val scaledHeight = (analysisWidth * sourceHeight.toFloat() / sourceWidth).roundToInt().coerceAtLeast(48)
            val frames = ArrayList<Pair<Long, ByteArray>>()
            var time = 0L
            while (time < durationUs) {
                val bitmap = retriever.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST)
                if (bitmap != null) {
                    val scaled = Bitmap.createScaledBitmap(bitmap, analysisWidth, scaledHeight, true)
                    if (scaled !== bitmap) bitmap.recycle()
                    frames += time to toGray(scaled)
                    scaled.recycle()
                }
                time += sampleIntervalUs
            }
            if (frames.size < 3) return@withContext null

            val rawX = FloatArray(frames.size)
            val rawY = FloatArray(frames.size)
            for (i in 1 until frames.size) {
                val (dx, dy) = estimateTranslation(frames[i - 1].second, frames[i].second, analysisWidth, scaledHeight)
                rawX[i] = rawX[i - 1] + dx
                rawY[i] = rawY[i - 1] + dy
            }
            val radius = smoothingRadius.coerceIn(1, 30)
            val safeStrength = strength.coerceIn(0f, 1f)
            val output = frames.indices.map { i ->
                val from = (i - radius).coerceAtLeast(0)
                val to = (i + radius).coerceAtMost(frames.lastIndex)
                var sx = 0f
                var sy = 0f
                for (j in from..to) { sx += rawX[j]; sy += rawY[j] }
                val count = (to - from + 1).toFloat()
                // Convert analysis pixels to normalized source UV correction.
                val correctionX = ((sx / count) - rawX[i]) / analysisWidth * safeStrength
                val correctionY = ((sy / count) - rawY[i]) / scaledHeight * safeStrength
                MotionSample(frames[i].first, correctionX, correctionY)
            }
            MotionPath(output, sourceWidth, sourceHeight)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun toGray(bitmap: Bitmap): ByteArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return ByteArray(pixels.size) { i ->
            val p = pixels[i]
            ((Color.red(p) * 77 + Color.green(p) * 150 + Color.blue(p) * 29) shr 8).toByte()
        }
    }

    /** Robust coarse global translation via patch SAD; rejects textureless patches. */
    private fun estimateTranslation(previous: ByteArray, current: ByteArray, width: Int, height: Int): Pair<Float, Float> {
        val patch = 5
        val search = 8
        val stepX = (width / 12).coerceAtLeast(8)
        val stepY = (height / 8).coerceAtLeast(8)
        val dxs = ArrayList<Int>()
        val dys = ArrayList<Int>()
        for (cy in patch + search until height - patch - search step stepY) {
            for (cx in patch + search until width - patch - search step stepX) {
                var best = Long.MAX_VALUE
                var bestX = 0
                var bestY = 0
                var second = Long.MAX_VALUE
                for (dy in -search..search) for (dx in -search..search) {
                    var sad = 0L
                    for (py in -patch..patch step 2) for (px in -patch..patch step 2) {
                        val a = previous[(cy + py) * width + cx + px].toInt() and 0xff
                        val b = current[(cy + dy + py) * width + cx + dx + px].toInt() and 0xff
                        sad += abs(a - b)
                    }
                    if (sad < best) { second = best; best = sad; bestX = dx; bestY = dy }
                    else if (sad < second) second = sad
                }
                if (best < Long.MAX_VALUE && best * 100 < second * 98) { dxs += bestX; dys += bestY }
            }
        }
        if (dxs.size < 3) return 0f to 0f
        dxs.sort(); dys.sort()
        return -dxs[dxs.size / 2].toFloat() to -dys[dys.size / 2].toFloat()
    }
}
