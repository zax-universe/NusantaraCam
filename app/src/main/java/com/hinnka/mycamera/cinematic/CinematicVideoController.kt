package com.hinnka.mycamera.cinematic

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hinnka.mycamera.ml.DepthModel
import com.hinnka.mycamera.ml.DepthModelDownloadState
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.ml.HfModelSource
import com.hinnka.mycamera.ml.SharedDepthEstimator
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * State and policy of the cinematic video mode (bokeh while recording, aperture f/1 .. f/16).
 *
 * Depth source, in order of preference:
 *  1. a hardware depth camera ("bokeh lens") when the device exposes one and it keeps delivering frames,
 *  2. the AI depth model (downloaded on demand, never bundled in the APK),
 *  3. nothing: the effect stays off and the UI explains that the model is needed.
 *
 * One instance lives in the CameraViewModel. The viewfinder renderer gets [previewSource], the recorder gets
 * [recordSource]; both read the live aperture and focus from here every frame.
 */
class CinematicVideoController(
    context: Context,
    private val scope: CoroutineScope,
    initialEnabled: Boolean,
    initialAperture: Float,
    initialStyle: CinematicBokehStyle,
    initialGyroStabilizer: Boolean,
    private val persist: (CinematicVideoController) -> Unit,
) {
    enum class FocusMode { AUTO, TAP }
    enum class Status { OFF, NEEDS_MODEL, DOWNLOADING, WARMING_UP, ACTIVE_AI, ACTIVE_HARDWARE }

    private val appContext = context.applicationContext

    val previewLane = CinematicDepthLane(appContext, scope, "preview")
    val recordLane = CinematicDepthLane(appContext, scope, "record")
    val previewSource: CinematicFrameSource = LaneSource(previewLane, mirrorX = { false })
    val recordSource: CinematicFrameSource = LaneSource(recordLane, mirrorX = { recordMirrorX })

    /** User toggle (chip). In CINEMATIC capture mode bokeh is forced on regardless of this. */
    var baseEnabled by mutableStateOf(initialEnabled)
        private set

    /** True while CINEMATIC mode is active: bokeh stays locked on. */
    var forcedOn by mutableStateOf(false)
        private set

    val enabled: Boolean
        get() = baseEnabled || forcedOn
    var aperture by mutableFloatStateOf(CinematicOptics.clampAperture(initialAperture))
        private set
    var bokehStyle by mutableStateOf(initialStyle)
        private set

    /** Stabilizer of CINEMATIC recordings: false = visual (image based), true = gyro EIS with lookahead. */
    var gyroStabilizer by mutableStateOf(initialGyroStabilizer)
        private set
    var onGyroStabilizerChanged: ((Boolean) -> Unit)? = null

    var focusMode by mutableStateOf(FocusMode.AUTO)
        private set
    var tapPoint by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    var modelState by mutableStateOf<DepthModelDownloadState>(DepthModelDownloadState.Missing)
        private set
    var depthReady by mutableStateOf(false)
        private set
    var showModelDialog by mutableStateOf(false)

    /** True while the recorder's frames are mirrored relative to the viewfinder (front camera selfie video). */
    @Volatile
    var recordMirrorX: Boolean = false

    @Volatile
    private var hardwareReader: HardwareDepthReader? = null

    @Volatile
    private var hardwareStale = false

    @Volatile
    private var tapGeneration = 0

    private var persistJob: Job? = null

    /** True once the bundled V2 model file is extracted and usable by the cinematic lanes. */
    @Volatile
    private var bundledV2Ready = false
    private var prewarmModel: DepthModel.Estimator? = null

    init {
        scope.launch(Dispatchers.Default) {
            DepthModelManager.observe(appContext, DepthModel.DEPTH_ANYTHING_V3).collect { state ->
                modelState = state
                resolveSource()
            }
        }
        // The cinematic lanes run the cheap bundled Depth Anything V2 by default, so extract its
        // asset and prewarm the estimator in the background as soon as the controller exists.
        // Without this the first inference (asset copy + interpreter init + model hash) happened
        // only when the first frame needed depth, keeping the chip on "Menyiapkan kedalaman…"
        // for seconds and stalling the first recorded frames.
        scope.launch(Dispatchers.Default) {
            val ready = runCatching {
                DepthModelManager.ensureBundledV2ForCinematicLanes(appContext)
            }.getOrElse { error ->
                PLog.w(TAG, "Bundled V2 depth model preparation failed", error)
                false
            }
            if (ready) {
                bundledV2Ready = true
                PLog.i(TAG, "Bundled V2 depth model ready for cinematic lanes")
            }
            resolveSource()
        }
        resolveSource()
    }

    /** True when the model the lanes would actually use is available (bundled V2 by default). */
    private val aiModelReady: Boolean
        get() = if (previewLane.forceHighQualityModel) {
            modelState is DepthModelDownloadState.Ready
        } else {
            bundledV2Ready || modelState is DepthModelDownloadState.Ready
        }

    val status: Status
        get() = when {
            !enabled -> Status.OFF
            previewLane.kind == CinematicDepthKind.HARDWARE -> if (depthReady) Status.ACTIVE_HARDWARE else Status.WARMING_UP
            aiModelReady -> if (depthReady) Status.ACTIVE_AI else Status.WARMING_UP
            modelState is DepthModelDownloadState.Downloading -> Status.DOWNLOADING
            else -> Status.NEEDS_MODEL
        }

    /** True when the recorder should build its cinematic pass for a new recording. */
    val canRecord: Boolean
        get() = enabled && (hardwareReader != null || aiModelReady)

    private var silentRecordBlockedLogged = false

    /**
     * Called when recording starts. If bokeh is enabled but cannot be recorded (model not
     * ready and no hardware depth), surface the reason once instead of silently recording
     * without the effect.
     */
    fun onRecordingStarted() {
        if (enabled && !canRecord) {
            if (!silentRecordBlockedLogged) {
                silentRecordBlockedLogged = true
                PLog.w(
                    TAG,
                    "Cinematic recording started without bokeh: model not ready " +
                        "(state=$modelState, hardwareDepth=${hardwareReader != null})"
                )
                // Reuse the existing "model needed" channel so the user sees why.
                showModelDialog = true
            }
        } else {
            silentRecordBlockedLogged = false
        }
    }

    fun updateEnabled(value: Boolean) {
        baseEnabled = if (forcedOn) true else value
        if (value && hardwareReader == null && modelState !is DepthModelDownloadState.Ready) showModelDialog = true
        if (!value) depthReady = false
        resolveSource()
        schedulePersist()
    }

    /** CINEMATIC capture mode locks bokeh on; other modes restore the user's toggle. */
    fun setCinematicModeActive(active: Boolean) {
        forcedOn = active
        if (active) {
            baseEnabled = true
            if (hardwareReader == null && modelState !is DepthModelDownloadState.Ready) showModelDialog = true
            resolveSource()
        }
    }

    fun updateAperture(fNumber: Float) {
        aperture = CinematicOptics.clampAperture(fNumber)
        schedulePersist()
    }

    fun updateBokehStyle(style: CinematicBokehStyle) {
        bokehStyle = style
        schedulePersist()
    }

    fun updateGyroStabilizer(value: Boolean) {
        gyroStabilizer = value
        onGyroStabilizerChanged?.invoke(value)
        schedulePersist()
    }

    /** [nx], [ny] are 0..1 in the displayed frame, origin top-left. */
    fun tapFocus(nx: Float, ny: Float) {
        tapPoint = nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
        focusMode = FocusMode.TAP
        tapGeneration++
    }

    fun autoFocus() {
        focusMode = FocusMode.AUTO
        tapPoint = null
    }

    fun startModelDownload(source: HfModelSource) {
        DepthModelManager.download(appContext, source, DepthModel.DEPTH_ANYTHING_V3)
    }

    /**
     * Depth model choice for the AI lanes: the cheap bundled Depth Anything V2 (98x98) by
     * default; [enabled] forces the higher-quality (and much heavier) DA3 model.
     */
    fun setForceHighQualityDepthModel(enabled: Boolean) {
        previewLane.forceHighQualityModel = enabled
        recordLane.forceHighQualityModel = enabled
        resolveSource()
    }

    /** Call when a hardware depth stream was added to the camera session (or removed with null). */
    internal fun attachHardwareDepth(reader: HardwareDepthReader?) {
        hardwareReader = reader
        hardwareStale = false
        resolveSource()
    }

    internal fun hardwareLanes(): List<CinematicDepthLane> = listOf(previewLane, recordLane)

    private fun resolveSource() {
        val kind = when {
            !enabled -> CinematicDepthKind.NONE
            hardwareReader != null && !hardwareStale -> CinematicDepthKind.HARDWARE
            aiModelReady -> CinematicDepthKind.AI
            else -> CinematicDepthKind.NONE
        }
        previewLane.configure(kind)
        recordLane.configure(kind)
        if (kind == CinematicDepthKind.NONE) depthReady = false
        if (kind == CinematicDepthKind.AI) scheduleDepthPrewarm()
    }

    /**
     * Initializes the depth interpreter for the model the lanes will run before any frame needs
     * it, so warm-up (model load + GPU delegate) does not stall the first recorded frames.
     */
    private fun scheduleDepthPrewarm() {
        val model = DepthModelManager.cinematicLaneModel(previewLane.forceHighQualityModel)
        if (prewarmModel == model) return
        prewarmModel = model
        scope.launch(Dispatchers.Default) {
            try {
                if (model == DepthModel.DEPTH_ANYTHING_V2_BUNDLED &&
                    !DepthModelManager.ensureBundledV2ForCinematicLanes(appContext)
                ) {
                    return@launch
                }
                if (DepthModelManager.isInstalled(appContext, model)) {
                    SharedDepthEstimator.prewarm(appContext, model)
                    PLog.i(TAG, "Cinematic depth model prewarmed: $model")
                }
            } catch (e: Exception) {
                PLog.w(TAG, "Cinematic depth prewarm failed for $model: ${e.message}")
            }
        }
    }

    private fun schedulePersist() {
        persistJob?.cancel()
        persistJob = scope.launch {
            delay(400) // a slider drag is one write, not hundreds
            persist(this@CinematicVideoController)
        }
    }

    private inner class LaneSource(
        override val lane: CinematicDepthLane,
        private val mirrorX: () -> Boolean,
    ) : CinematicFrameSource {
        private val smoother = RackFocusSmoother(0.5f)
        private var lastNs = 0L
        private var lockedDisparity = Float.NaN
        private var handledTap = -1
        private var lastVersion = -1L

        override fun onRecordingStarted(mirrorX: Boolean) {
            recordMirrorX = mirrorX
        }

        override fun frameParams(nowNs: Long): CinematicFrameParams? {
            if (!enabled) return null
            if (lane.kind == CinematicDepthKind.HARDWARE && lane.lastPublishNs != 0L &&
                nowNs - lane.lastPublishNs > HARDWARE_STALE_NS
            ) {
                // The depth lens stopped delivering: fall back to the AI model if it is installed.
                hardwareStale = true
                resolveSource()
            }
            val frame = lane.latest ?: return null
            if (!depthReady) depthReady = true

            val target = when (focusMode) {
                FocusMode.AUTO -> {
                    lockedDisparity = Float.NaN
                    frame.subjectDisparity
                }
                FocusMode.TAP -> tapTarget(frame)
            }
            val first = lastNs == 0L
            val dt = if (first) 0f else (nowNs - lastNs) / 1_000_000_000f
            lastNs = nowNs
            val focus = if (first || smoother.current.isNaN()) {
                smoother.reset(target)
                target
            } else {
                smoother.update(target, dt)
            }
            return CinematicFrameParams(
                aperture = aperture,
                focusDisparity = focus,
                style = bokehStyle,
                highlight = HIGHLIGHT,
                samples = SAMPLES,
            )
        }

        private fun tapTarget(frame: CinematicDepthLane.Frame): Float {
            val point = tapPoint ?: return frame.subjectDisparity
            val nx = if (mirrorX()) 1f - point.first else point.first
            val sampled = CinematicFocusMath.sampleDisparity(frame.values, frame.width, frame.height, nx, point.second)
            val generation = tapGeneration
            if (generation != handledTap || lockedDisparity.isNaN()) {
                handledTap = generation
                lockedDisparity = sampled
            } else if (frame.version != lastVersion) {
                lockedDisparity = CinematicFocusMath.trackLockedDisparity(lockedDisparity, sampled)
            }
            lastVersion = frame.version
            return lockedDisparity
        }
    }

    private companion object {
        const val HARDWARE_STALE_NS = 1_500_000_000L
        const val HIGHLIGHT = 0.6f
        const val SAMPLES = 48
        private const val TAG = "CinematicVideo"
    }
}
