package com.hinnka.mycamera.cinematic

import android.content.Context
import android.graphics.Bitmap
import com.hinnka.mycamera.ml.DepthModel
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.ml.SharedDepthEstimator
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/** Where the depth of a lane comes from. */
enum class CinematicDepthKind { NONE, AI, HARDWARE }

/** Everything the GL pass needs for one frame. */
enum class CinematicBokehStyle(val blades: Int) {
    ROUND(0),
    SWIRLY(0),
    ANAMORPHIC(0),
    POLYGON(7),
}

data class CinematicFrameParams(
    val aperture: Float,
    val focusDisparity: Float,
    val style: CinematicBokehStyle,
    val highlight: Float,
    val samples: Int,
)

/** Handed to the renderers (preview and recorder); each owns one depth lane. */
interface CinematicFrameSource {
    val lane: CinematicDepthLane

    /** Null while the effect is off or no depth is available yet; the renderer then passes the frame through. */
    fun frameParams(nowNs: Long): CinematicFrameParams?

    /** Recorder only: tells the source whether the encoded frames are mirrored relative to the viewfinder. */
    fun onRecordingStarted(mirrorX: Boolean) {}
}

/**
 * The newest depth map for ONE consumer (the viewfinder or the recorder).
 *
 * The two consumers have their own lane because their frames may be framed or flipped differently (front camera
 * mirroring, aspect crop), and a depth map is only valid for the image it was computed from. In AI mode a lane
 * asks its renderer for a small copy of the frame, runs the depth model on it off the GL thread, smooths the result
 * over time and publishes it. In hardware mode the depth camera publishes into the lane instead.
 */
class CinematicDepthLane(context: Context, private val scope: CoroutineScope, val name: String) {
    class Frame(
        val version: Long,
        val width: Int,
        val height: Int,
        /** Normalized disparity, 1 = nearest, row 0 = top. */
        val values: FloatArray,
        val timestampNs: Long,
        /** Disparity of the main subject (auto focus target). */
        val subjectDisparity: Float,
    )

    private val appContext = context.applicationContext
    private val inFlight = AtomicBoolean(false)
    private var previousValues: FloatArray? = null
    private var previousSize = 0
    private var subject = Float.NaN
    private var bitmap: Bitmap? = null
    private var version = 0L

    @Volatile
    var latest: Frame? = null
        private set

    @Volatile
    var kind: CinematicDepthKind = CinematicDepthKind.NONE
        private set

    /** Minimum time between two model runs; adapts to the measured inference time. */
    @Volatile
    var intervalNs: Long = MIN_INTERVAL_NS
        private set

    @Volatile
    private var lastClaimNs = 0L

    @Volatile
    var lastPublishNs = 0L
        private set

    /** When true the lanes force the high-quality DA3 model instead of the bundled V2. */
    @Volatile
    var forceHighQualityModel: Boolean = false

    private var usedModelLogged = false

    fun configure(newKind: CinematicDepthKind) {
        if (kind == newKind) return
        kind = newKind
        latest = null
        resetHistory()
    }

    fun clear() {
        latest = null
        resetHistory()
    }

    private fun resetHistory() {
        previousValues = null
        subject = Float.NaN
    }

    /** GL thread: true when the caller should now capture a small frame and call [submitAiFrame]. */
    fun tryClaimAiFrame(nowNs: Long): Boolean {
        if (kind != CinematicDepthKind.AI) return false
        if (nowNs - lastClaimNs < intervalNs) return false
        if (!inFlight.compareAndSet(false, true)) return false
        lastClaimNs = nowNs
        return true
    }

    /** GL thread: the claimed capture could not be completed. */
    fun releaseClaim() {
        inFlight.set(false)
    }

    /** [argb] is top-down, [w]x[h]. Returns immediately; inference runs on the depth model's own thread. */
    fun submitAiFrame(argb: IntArray, w: Int, h: Int, nowNs: Long) {
        val claimNs = lastClaimNs
        scope.launch(Dispatchers.Default) {
            val started = System.nanoTime()
            try {
                val bmp = bitmap?.takeIf { it.width == w && it.height == h }
                    ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
                bmp.setPixels(argb, 0, w, 0, 0, w, h)
                // Cheap bundled V2 by default (98x98); DA3 only when the user forces quality.
                val model = DepthModelManager.cinematicLaneModel(forceHighQualityModel)
                if (model == DepthModel.DEPTH_ANYTHING_V2_BUNDLED &&
                    !DepthModelManager.ensureBundledV2ForCinematicLanes(appContext)
                ) {
                    // Cheap model unavailable: fall back to whatever estimator model resolves.
                    return@launch
                }
                if (!usedModelLogged) {
                    usedModelLogged = true
                    PLog.i(TAG, "Cinematic depth lane $name using depth model=$model (forceDa3=${forceHighQualityModel})")
                }
                val map = SharedDepthEstimator.estimateDepth(appContext, bmp, model)
                if (map != null && kind == CinematicDepthKind.AI) {
                    val matte = CinematicMatte.refine(argb, w, h, map.values, map.width, map.height)
                    publishNormalized(matte.values, matte.width, matte.height, nowNs)
                }
                val tookNs = System.nanoTime() - started
                // Adaptive inference interval: if the publish latency (claim -> publish) exceeds
                // the target interval, grow the interval instead of accumulating a backlog.
                val publishLatencyNs = System.nanoTime() - claimNs
                if (publishLatencyNs > intervalNs) {
                    val next = max(MIN_INTERVAL_NS, min(publishLatencyNs, MAX_INTERVAL_NS))
                    if (next > intervalNs) {
                        if (intervalNs <= MIN_INTERVAL_NS) {
                            PLog.i(TAG, "Cinematic depth lane $name: publish latency ${publishLatencyNs / 1_000_000L}ms exceeds target ${intervalNs / 1_000_000L}ms, inference interval -> ${next / 1_000_000L}ms")
                        }
                        intervalNs = next
                    }
                } else {
                    intervalNs = max(MIN_INTERVAL_NS, (tookNs * 1.2).toLong())
                }
            } catch (e: Exception) {
                PLog.e(TAG, "Depth inference failed on lane $name", e)
            } finally {
                inFlight.set(false)
            }
        }
    }

    /** Hardware depth: [values] are already normalized disparity (1 = near), top-down. */
    fun publishExternal(values: FloatArray, w: Int, h: Int, nowNs: Long) {
        if (kind != CinematicDepthKind.HARDWARE) return
        publishNormalized(values, w, h, nowNs)
    }

    private fun publishNormalized(raw: FloatArray, w: Int, h: Int, nowNs: Long) {
        if (previousSize != w * 10_000 + h) resetHistory()
        previousSize = w * 10_000 + h
        val smoothed = CinematicMatte.blendOverTime(previousValues, raw)
        previousValues = smoothed
        subject = CinematicMatte.followFocus(subject, CinematicMatte.subjectDisparity(smoothed, w, h))
        version += 1
        lastPublishNs = nowNs
        latest = Frame(version, w, h, smoothed, nowNs, subject)
    }

    private companion object {
        const val TAG = "CinematicDepthLane"
        const val MIN_INTERVAL_NS = 90_000_000L
        /** Upper bound for the adaptive inference interval (never slower than ~2 s). */
        const val MAX_INTERVAL_NS = 2_000_000_000L
    }
}
