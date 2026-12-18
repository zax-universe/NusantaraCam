package com.hinnka.mycamera.lut

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.hinnka.mycamera.stabilization.GyroSidecarRecorder
import com.hinnka.mycamera.stabilization.MgcEisNativeEngine
import com.hinnka.mycamera.stabilization.STABILIZATION_ROW_COUNT
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Offline EIS using gyro sidecar + MGC native engine.
 * Produces MotionPath with per-frame row homographies (backward-compat extension) so the
 * existing OfflineEisGlEffect can apply the real MGC mesh warp.
 */
class OfflineGyroEisMotionAnalyzer(
    private val sampleIntervalUs: Long = 33_333L,
) {
    companion object {
        private const val TAG = "OfflineGyroEis"
    }

    suspend fun analyze(
        context: Context,
        uri: Uri,
        strength: Float = 1f,
        onProgress: ((processed: Int, total: Int) -> Unit)? = null,
    ): OfflineEisMotionAnalyzerResult? = withContext(Dispatchers.IO) {
        val sidecarFile = GyroSidecarRecorder.sidecarFileForUri(context, uri)
        if (sidecarFile == null || !sidecarFile.exists()) {
            PLog.i(TAG, "Offline EIS source: optical (no gyro sidecar for $uri)")
            return@withContext null
        }
        val loaded = GyroSidecarRecorder(context).load(sidecarFile)
        if (loaded == null || loaded.samples.isEmpty()) {
            PLog.w(TAG, "Offline EIS source: optical (sidecar unreadable/empty: ${sidecarFile.name})")
            return@withContext null
        }

        val retriever = MediaMetadataRetriever()
        val engine = MgcEisNativeEngine(context.cacheDir)
        try {
            retriever.setDataSource(context, uri)
            val durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.times(1000L) ?: return@withContext null
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            if (durationUs <= 0L || rawWidth <= 0 || rawHeight <= 0) return@withContext null
            val sourceWidth = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
            val sourceHeight = if (rotation == 90 || rotation == 270) rawWidth else rawHeight

            val header = loaded.header
            val frameWidth = header.optInt("frameWidth", sourceWidth).coerceAtLeast(1)
            val frameHeight = header.optInt("frameHeight", sourceHeight).coerceAtLeast(1)
            val fps = header.optInt("recordingFps", 30).coerceAtLeast(1)
            val frameDurationNs = (1_000_000_000L / fps)
            val calibration = parseCalibration(header, frameWidth, frameHeight)

            val started = engine.start(
                width = frameWidth,
                height = frameHeight,
                frontFacing = header.optInt("lensFacing", 0) == 0 /* LENS_FACING_FRONT=0 */,
                strength = strength.coerceIn(0f, 1f),
                lookaheadFrames = 7,
            )
            if (!started) {
                PLog.w(TAG, "Offline EIS source: optical (MGC engine failed to start)")
                return@withContext null
            }

            // Feed calibration intrinsics if present.
            calibration.nominalIntrinsics?.let { intr ->
                // timestamp 0 is fine as nominal seed; engine stores by timestamp.
                engine.processLensIntrinsics(intr, 0L, 0)
            }

            // Map gyro timestamps to camera timeline. Gyro is SENSOR_EVENT timestamp (elapsedRealtime nanos).
            // Camera frames from MediaMetadataRetriever don't carry sensor timestamps; we synthesize a
            // monotonic camera timeline starting at first gyro timestamp (or 0) with fixed frameDuration.
            // We also apply cameraTimestampToBoottimeOffsetNs in reverse if calibrated: cameraNs + offset = boottimeNs,
            // so boottime gyro ts corresponds to cameraNs = gyroTs - offset. If not calibrated, use raw gyro ts.
            val offsetNs = header.optLong("cameraTimestampToBoottimeOffsetNs", 0L)
            val calibrated = header.optBoolean("cameraTimestampCalibrated", false)
            val useOffset = calibrated && offsetNs != 0L
            fun gyroToCameraNs(gyroTs: Long): Long = if (useOffset) gyroTs - offsetNs else gyroTs

            val sortedGyro = loaded.samples.sortedBy { it.timestampNs }
            for (s in sortedGyro) {
                engine.processGyro(s.x, s.y, s.z, gyroToCameraNs(s.timestampNs))
            }
            PLog.i(TAG, "OfflineGyroEis: fed ${sortedGyro.size} gyro samples (offset=$offsetNs calibrated=$calibrated)")

            // Decode frames and feed in order.
            val frameTimesUs = ArrayList<Long>()
            var t = 0L
            while (t < durationUs) {
                frameTimesUs.add(t)
                t += sampleIntervalUs
            }
            if (frameTimesUs.isEmpty()) frameTimesUs.add(0L)

            val samplesOut = ArrayList<OfflineEisMotionAnalyzer.MotionSample>(frameTimesUs.size)
            var processed = 0
            var stabilizedCount = 0
            var droppedCount = 0
            // Use a synthetic camera timestamp timeline aligned to gyro domain.
            // Anchor: first frame timestamp = first gyro camera-mapped timestamp (or 0).
            val baseCameraNs = sortedGyro.firstOrNull()?.let { gyroToCameraNs(it.timestampNs) } ?: 0L
            val total = frameTimesUs.size
            // Read actual frame timestamps when possible via getFrameAtTime; we still need a
            // monotonically increasing sensorTimestampNs for the engine. Use index*frameDuration.
            for ((index, timeUs) in frameTimesUs.withIndex()) {
                // Decode to ensure frame exists / keep timing consistent with optical analyzer
                val bitmap = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                // We don't need bitmap pixels for gyro path, but decoding gives us consistent count/order.
                bitmap?.recycle()

                val sensorTs = baseCameraNs + index.toLong() * frameDurationNs
                val input = MgcEisNativeEngine.FrameInput(
                    sensorTimestampNs = sensorTs,
                    exposureTimeNs = (frameDurationNs / 2L).coerceAtLeast(1L),
                    frameDurationNs = frameDurationNs,
                    rollingShutterSkewNs = frameDurationNs, // conservative; real skew unknown from sidecar v1
                    cropRegion = Rect(0, 0, frameWidth, frameHeight),
                    activeArray = calibration.activeArray,
                    preCorrectionActiveArray = calibration.preCorrectionActiveArray,
                    nominalLensIntrinsics = calibration.nominalIntrinsics,
                    physicalSensorWidthMm = calibration.physicalWidthMm,
                    focalLengthMm = calibration.focalLengthMm,
                    opticallyInverted = false,
                )
                val result = engine.processFrame(input)
                val rowHomographies = when (result) {
                    is MgcEisNativeEngine.FrameResult.Stabilized -> {
                        stabilizedCount++
                        result.rowHomographies.copyOf()
                    }
                    is MgcEisNativeEngine.FrameResult.Dropped -> {
                        droppedCount++
                        null
                    }
                    null -> {
                        droppedCount++
                        null
                    }
                }
                samplesOut.add(
                    OfflineEisMotionAnalyzer.MotionSample(
                        timeUs = timeUs,
                        correctionX = 0f,
                        correctionY = 0f,
                        rowHomographies = rowHomographies,
                    )
                )
                processed++
                if (processed % 10 == 0 || processed == total) {
                    onProgress?.invoke(processed, total)
                }
            }

            val path = OfflineEisMotionAnalyzer.MotionPath(
                samples = samplesOut,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                usesMeshWarp = true,
            )
            PLog.i(TAG, "Offline EIS source: gyro (samples=${sortedGyro.size}, frames=$processed, stabilized=$stabilizedCount, dropped=$droppedCount)")
            OfflineEisMotionAnalyzerResult(path = path, usedGyro = true, gyroSamples = sortedGyro.size, framesProcessed = processed)
        } catch (e: Throwable) {
            PLog.w(TAG, "Offline EIS source: optical (gyro path failed: ${e.message})", e)
            null
        } finally {
            runCatching { engine.stop() }
            runCatching { retriever.release() }
        }
    }

    private data class ParsedCalibration(
        val activeArray: Rect,
        val preCorrectionActiveArray: Rect,
        val physicalWidthMm: Float,
        val focalLengthMm: Float,
        val nominalIntrinsics: FloatArray?,
    )

    private fun parseCalibration(header: org.json.JSONObject, frameWidth: Int, frameHeight: Int): ParsedCalibration {
        val aa = header.optJSONObject("activeArray")
        val active = if (aa != null) Rect(aa.optInt("left"), aa.optInt("top"), aa.optInt("right", frameWidth), aa.optInt("bottom", frameHeight))
        else Rect(0, 0, frameWidth, frameHeight)
        val paa = header.optJSONObject("preCorrectionActiveArray")
        val pre = if (paa != null) Rect(paa.optInt("left"), paa.optInt("top"), paa.optInt("right", active.right), paa.optInt("bottom", active.bottom))
        else Rect(active)
        val phys = header.optJSONObject("physicalSizeMm")
        val physW = phys?.optDouble("width", 4.8)?.toFloat() ?: 4.8f
        val intrArr = header.optJSONArray("nominalLensIntrinsics")
        val intr = if (intrArr != null && intrArr.length() == 5) FloatArray(5) { i -> intrArr.optDouble(i, 0.0).toFloat() } else null
        // Focal length mm not stored directly; approximate from intrinsics fx and physical width/active width.
        val focalMm = if (intr != null && intr[0] > 0f && active.width() > 0) {
            intr[0] * physW / active.width().toFloat()
        } else {
            4.5f
        }.coerceAtLeast(1f)
        return ParsedCalibration(active, pre, physW, focalMm, intr)
    }
}

data class OfflineEisMotionAnalyzerResult(
    val path: OfflineEisMotionAnalyzer.MotionPath,
    val usedGyro: Boolean,
    val gyroSamples: Int,
    val framesProcessed: Int,
)
