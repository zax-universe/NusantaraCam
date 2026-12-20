package com.hinnka.mycamera.stabilization.post

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Decodes an already recorded video and measures the camera motion between every pair of
 * consecutive frames. Nothing here touches the recording pipeline: it only reads the file.
 *
 * Frames are decoded to ByteBuffers (not a Surface), so only the luma plane is read and
 * down-scaled natively to roughly [ANALYSIS_LONG_EDGE] pixels before tracking.
 */
internal class VideoMotionAnalyzer(private val context: Context) {

    /** Thrown when the file cannot be analysed (no video track, unsupported decoder output...). */
    class AnalysisException(message: String, cause: Throwable? = null) : Exception(message, cause)

    suspend fun analyze(uri: Uri, onProgress: (Float) -> Unit = {}): RawMotionTrack =
        withContext(Dispatchers.Default) { analyzeBlocking(uri, onProgress) }

    private suspend fun analyzeBlocking(uri: Uri, onProgress: (Float) -> Unit): RawMotionTrack {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var handle = 0L
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw AnalysisException("No video track in $uri")
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                format.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                0
            }
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            val out = FloatArray(7)
            val ts = LongList()
            val tx = FloatList()
            val ty = FloatList()
            val rot = FloatList()
            val logS = FloatList()
            val quality = FloatList()
            var analysisW = 0
            var analysisH = 0
            var firstPts = Long.MIN_VALUE
            var scratch: ByteBuffer? = null
            var inputDone = false
            var outputDone = false
            var emptyPolls = 0

            while (!outputDone) {
                currentCoroutineContext().ensureActive()

                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (outIndex < 0) {
                    // INFO_TRY_AGAIN_LATER / format changes carry no frame. Guard against a decoder
                    // that never produces output so the loop cannot spin forever.
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone && ++emptyPolls > MAX_EMPTY_POLLS) {
                        break
                    }
                    continue
                }
                emptyPolls = 0
                val isCodecConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (info.size > 0 && !isCodecConfig) {
                    val image = decoder.getOutputImage(outIndex)
                        ?: throw AnalysisException("Decoder returned no Image for $mime")
                    try {
                        val crop = image.cropRect
                        val srcW = crop.width()
                        val srcH = crop.height()
                        if (handle == 0L) {
                            val size = analysisSize(srcW, srcH)
                            analysisW = size.first
                            analysisH = size.second
                            handle = VideoMotionNative.nativeCreate(analysisW, analysisH)
                            if (handle == 0L) throw AnalysisException("Unsupported analysis size ${analysisW}x$analysisH")
                        }
                        val plane = image.planes[0]
                        var buffer = plane.buffer
                        if (!buffer.isDirect) {
                            // The JNI side needs a direct buffer; copy once into a reusable scratch.
                            val s = scratch?.takeIf { it.capacity() >= buffer.remaining() }
                                ?: ByteBuffer.allocateDirect(buffer.remaining()).also { scratch = it }
                            s.clear()
                            s.put(buffer.duplicate())
                            s.flip()
                            buffer = s
                        }
                        val bytesPerSample = if (image.format == FORMAT_YCBCR_P010) 2 else 1
                        val offset = crop.top * plane.rowStride + crop.left * plane.pixelStride
                        val ok = VideoMotionNative.nativeAddFrame(
                            handle, buffer, offset, srcW, srcH,
                            plane.rowStride, plane.pixelStride, bytesPerSample, out,
                        )
                        if (!ok) throw AnalysisException("Native motion estimation rejected frame ${ts.size}")
                        if (firstPts == Long.MIN_VALUE) firstPts = info.presentationTimeUs
                        val rel = info.presentationTimeUs - firstPts
                        ts.add(rel)
                        tx.add(out[0]); ty.add(out[1]); rot.add(out[2]); logS.add(out[3]); quality.add(out[4])
                        if (durationUs > 0) onProgress(min(1f, rel.toFloat() / durationUs.toFloat()))
                    } finally {
                        image.close()
                    }
                }
                decoder.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }

            if (ts.size < 2) throw AnalysisException("Only ${ts.size} frame(s) decoded from $uri")
            onProgress(1f)
            val tsArray = ts.toArray()
            val qArray = quality.toArray()
            val avgQuality = if (qArray.isNotEmpty()) qArray.sum() / qArray.size else 0f
            PLog.i(TAG, "Stabilization analysis done: frames=${tsArray.size}, size=${analysisW}x${analysisH}, " +
                "durationUs=${tsArray.last()}, avgQuality=${"%.2f".format(java.util.Locale.US, avgQuality)}")
            return RawMotionTrack(
                tsArray, tx.toArray(), ty.toArray(), rot.toArray(), logS.toArray(),
                qArray, analysisW, analysisH, ((rotation % 360) + 360) % 360,
            )
        } catch (e: AnalysisException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            PLog.e(TAG, "Video motion analysis failed for $uri", e)
            throw AnalysisException("Video motion analysis failed: ${e.message}", e)
        } finally {
            if (handle != 0L) VideoMotionNative.nativeRelease(handle)
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun analysisSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        val scale = min(1.0, ANALYSIS_LONG_EDGE.toDouble() / max(srcW, srcH))
        val w = max(64, (srcW * scale).roundToInt())
        val h = max(64, (srcH * scale).roundToInt())
        return w to h
    }

    // Tiny growable primitive buffers (a long clip is thousands of frames; avoid boxing).
    private class FloatList {
        private var data = FloatArray(1024)
        var size = 0; private set
        fun add(v: Float) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
        fun toArray(): FloatArray = data.copyOf(size)
    }

    private class LongList {
        private var data = LongArray(1024)
        var size = 0; private set
        fun add(v: Long) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
        fun toArray(): LongArray = data.copyOf(size)
    }

    private companion object {
        const val TAG = "VideoMotionAnalyzer"
        const val ANALYSIS_LONG_EDGE = 480
        const val DEQUEUE_TIMEOUT_US = 10_000L
        const val MAX_EMPTY_POLLS = 300 // ~3 s of "no output after EOS" before giving up
        const val FORMAT_YCBCR_P010 = 54 // android.graphics.ImageFormat.YCBCR_P010 (API 33)
    }
}
