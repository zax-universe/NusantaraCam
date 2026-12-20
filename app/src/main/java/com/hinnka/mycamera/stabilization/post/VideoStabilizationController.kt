package com.hinnka.mycamera.stabilization.post

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * State holder for the gallery video editor's stabilizer (post-recording).
 *
 * One instance lives in the GalleryViewModel. The editor calls [attach] when a video is opened
 * for editing, the panel drives [updateStrength], and [effect] is handed to the preview player.
 * Analysis runs once per video (and is cached on disk); moving the slider only re-runs the cheap
 * smoothing solver.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class VideoStabilizationController(
    context: Context,
    private val scope: CoroutineScope,
) {
    enum class Phase { IDLE, ANALYZING, READY, FAILED }

    private val appContext = context.applicationContext
    private val analyzer = VideoMotionAnalyzer(appContext)

    /** Add this to the preview player's video effects, before the LUT effect. */
    val effect = VideoStabilizationEffect()

    var phase by mutableStateOf(Phase.IDLE)
        private set

    /** 0..1 while [phase] is ANALYZING. */
    var analysisProgress by mutableFloatStateOf(0f)
        private set

    /** 0 = off. This is the value to persist with the edit. */
    var strength by mutableFloatStateOf(0f)
        private set

    /** How much of the frame the current path crops away, in percent (for the panel's hint). */
    var cropPercent by mutableIntStateOf(0)
        private set

    /** Incremented whenever the effect's path changed, so the player can redraw a paused frame. */
    var revision by mutableIntStateOf(0)
        private set

    private var currentUri: Uri? = null
    private var track: RawMotionTrack? = null
    private var trackJob: Job? = null
    private var solveJob: Job? = null

    fun attach(uri: Uri, savedStrength: Float) {
        if (currentUri == uri) return
        detach()
        currentUri = uri
        strength = savedStrength.coerceIn(0f, 1f)
        if (strength > 0f) ensureTrack(uri)
    }

    fun detach() {
        trackJob?.cancel()
        solveJob?.cancel()
        trackJob = null
        solveJob = null
        track = null
        currentUri = null
        strength = 0f
        cropPercent = 0
        phase = Phase.IDLE
        analysisProgress = 0f
        effect.setPath(null)
        revision++
    }

    fun updateStrength(value: Float) {
        val uri = currentUri ?: return
        strength = value.coerceIn(0f, 1f)
        if (strength <= 0f) {
            solveJob?.cancel()
            effect.setPath(null)
            cropPercent = 0
            revision++
            return
        }
        if (track != null) {
            applyStrength()
        } else if (trackJob?.isActive != true) {
            ensureTrack(uri)
        }
    }

    fun retry() {
        val uri = currentUri ?: return
        if (strength <= 0f) strength = StabilizationSettings.DEFAULT_STRENGTH
        ensureTrack(uri)
    }

    private fun ensureTrack(uri: Uri) {
        trackJob?.cancel()
        trackJob = scope.launch {
            try {
                phase = Phase.ANALYZING
                analysisProgress = 0f
                val cached = withContext(Dispatchers.IO) { StabilizationTrackStore.load(appContext, uri) }
                PLog.i(TAG, "Stabilization analysis started for $uri (trackCache=${cached != null})")
                val result = cached ?: analyzer.analyze(uri) { analysisProgress = it }.also { fresh ->
                    withContext(Dispatchers.IO) { StabilizationTrackStore.save(appContext, uri, fresh) }
                }
                if (currentUri != uri) return@launch
                track = result
                phase = Phase.READY
                if (strength > 0f) applyStrength()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Stabilization analysis failed for $uri", e)
                if (currentUri == uri) phase = Phase.FAILED
            }
        }
    }

    private fun applyStrength() {
        val t = track ?: return
        val s = strength
        solveJob?.cancel()
        solveJob = scope.launch(Dispatchers.Default) {
            val path = StabilizationSolver.solve(t, StabilizationSettings(strength = s))
            withContext(Dispatchers.Main) {
                if (currentUri == null) return@withContext
                effect.setPath(path)
                cropPercent = ((path.zoom - 1f) * 100f).roundToInt().coerceAtLeast(0)
                PLog.i(TAG, "Stabilization preview: strength=${"%.2f".format(java.util.Locale.US, s)}, " +
                    "zoom=${"%.3f".format(java.util.Locale.US, path.zoom)}, crop=${cropPercent}%")
                revision++
            }
        }
    }

    private companion object {
        const val TAG = "VideoStabilization"
    }
}

/** Builds the final path for an export, reusing the cached analysis when the editor made one. */
object VideoStabilizationExport {
    private const val TAG = "VideoStabilization"
    /**
     * Returns null when [strength] is 0. Analysis errors propagate to the caller, so a failed
     * stabilization fails the export instead of silently producing an un-stabilized file.
     */
    suspend fun buildPath(
        context: Context,
        uri: Uri,
        strength: Float,
        onAnalysisProgress: (Float) -> Unit = {},
    ): StabilizationPath? {
        if (strength <= 0f) return null
        PLog.i(TAG, "Stabilization export: building path (strength=${"%.2f".format(java.util.Locale.US, strength)})")
        val app = context.applicationContext
        val track = withContext(Dispatchers.IO) { StabilizationTrackStore.load(app, uri) }
        PLog.i(TAG, "Stabilization export: track loaded from cache=${track != null}, frames=${track?.frameCount ?: 0}")
        val solvedTrack = track
            ?: VideoMotionAnalyzer(app).analyze(uri, onAnalysisProgress).also { fresh ->
                withContext(Dispatchers.IO) { StabilizationTrackStore.save(app, uri, fresh) }
            }
        return withContext(Dispatchers.Default) {
            StabilizationSolver.solve(solvedTrack, StabilizationSettings(strength = strength)).also {
                PLog.i(TAG, "Stabilization export: path solved, zoom=${"%.3f".format(java.util.Locale.US, it.zoom)}")
            }
        }
    }
}

/** The stabilization strength is persisted next to the other video edit state. */
object VideoStabilizationMetadata {
    const val STRENGTH_KEY = "nsc.video.stabilizationStrength"

    fun read(properties: Map<String, String>?): Float =
        properties?.get(STRENGTH_KEY)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f

    /** Removes the key when stabilization is off so unedited videos keep clean metadata. */
    fun write(properties: MutableMap<String, String>, strength: Float) {
        properties.remove(STRENGTH_KEY)
        if (strength > 0.001f) properties[STRENGTH_KEY] = "%.3f".format(java.util.Locale.US, strength)
    }
}
