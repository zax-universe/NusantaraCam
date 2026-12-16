package com.hinnka.mycamera.ui.camera.m3

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.camera.CameraInfo
import com.hinnka.mycamera.camera.LensType
import com.hinnka.mycamera.camera.MeteringMode
import com.hinnka.mycamera.ui.camera.MeteringModeButton
import com.hinnka.mycamera.ui.camera.LiquidIndicatorState
import com.hinnka.mycamera.ui.camera.drawLiquidGlassLens
import com.hinnka.mycamera.ui.camera.drawLiquidIndicator
import com.hinnka.mycamera.ui.camera.liquidGlassTrack
import com.hinnka.mycamera.ui.camera.ZoomDisplayMode
import com.hinnka.mycamera.ui.camera.ZoomStopItem
import com.hinnka.mycamera.ui.camera.autoRotate
import com.hinnka.mycamera.ui.camera.buildZoomStopItems
import com.hinnka.mycamera.ui.camera.formatZoomRatioLabel
import com.hinnka.mycamera.ui.camera.frontDisplayZoomBase
import com.hinnka.mycamera.ui.camera.frontDisplayZoomRange
import com.hinnka.mycamera.ui.camera.includeCurrentZoomStop
import com.hinnka.mycamera.ui.camera.settleContinuousZoomStop
import com.hinnka.mycamera.ui.camera.zoomRatioToFocalLength
import com.hinnka.mycamera.ui.icons.AppIcons
import com.hinnka.mycamera.ui.prefs.preferenceValue
import com.hinnka.mycamera.ui.components.glassSurface
import com.hinnka.mycamera.ui.theme.M3Motion
import com.hinnka.mycamera.ui.theme.tabularNumerals
import com.hinnka.mycamera.viewmodel.CameraViewModel
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.exp
import kotlin.math.PI
import kotlin.math.ln

internal val M3ZoomBarHeight = 36.dp

// Wave ruler that floats above the zoom buttons while the zoom is being dragged / pinched.
private val M3WaveRulerHeight = 76.dp
private val M3WaveRulerGap = 10.dp
private val M3WaveRulerSidePadding = 20.dp
private val M3WaveRulerCrestRadius = 72.dp
private val M3WaveRulerAmplitude = 20.dp

/**
 * Material 3 Horizontal Zoom Control Bar.
 * Left button, center discrete zoom pill, and right metering button all share the exact
 * same `36.dp` height, and all focal labels share a single crisp vertical baseline.
 */
@Composable
internal fun M3ZoomControlBar(
    viewModel: CameraViewModel,
    zoomRatio: Float,
    availableCameras: List<CameraInfo>,
    currentCameraId: String,
    onZoomChange: (Float) -> Unit,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onMeteringModeChange: (MeteringMode) -> Unit,
    trailingAction: (@Composable () -> Unit)? = null,
    horizontalInset: Dp = 24.dp,
    floatingOverPreview: Boolean = true,
    dialState: M3ZoomDialState? = null,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val displayMode by viewModel.zoomDisplayMode.collectAsState()
    val currentCameraIdState by rememberUpdatedState(currentCameraId)
    val currentCamera = availableCameras.find { it.cameraId == currentCameraId }
    val isCameraReady = currentCamera != null
    val frontCamera = currentCamera?.takeIf { it.lensType == LensType.FRONT }
    val mainCamera = frontCamera ?: availableCameras.find { it.lensType == LensType.BACK_MAIN }

    val customFocalLengths by preferenceValue { it.customFocalLengths }
    val hiddenFocalLengths by preferenceValue { it.hiddenFocalLengths }
    val lensZoomStops = viewModel.calculateLensZoomStops(availableCameras, currentCamera)
    val zoomStops = viewModel.allZoomStops(lensZoomStops, mainCamera, currentCamera, customFocalLengths, hiddenFocalLengths)
    val macroCameras = remember(availableCameras) {
        availableCameras.filter { it.lensType == LensType.BACK_MACRO }
    }

    val cameraState by viewModel.state.collectAsState()
    val frontZoomRatio = frontCamera?.let { cameraState.zoomRatio * it.frontDisplayZoomBase() }
    val frontZoomRange = frontCamera?.frontDisplayZoomRange()
    val minZoom = remember(cameraState.availableCameras, frontCamera) {
        frontZoomRange?.start ?: cameraState.availableCameras.filter { it.lensType != LensType.FRONT }
            .minOfOrNull { it.minZoom * it.displayIntrinsicZoomRatio } ?: 1f
    }
    val maxZoom = remember(cameraState.availableCameras, frontCamera) {
        frontZoomRange?.endInclusive ?: cameraState.availableCameras.filter { it.lensType != LensType.FRONT }
            .maxOfOrNull { it.maxZoom * it.displayIntrinsicZoomRatio } ?: 20f
    }

    var isContinuousZooming by remember { mutableStateOf(false) }
    var lastInteractionTime by remember { mutableLongStateOf(0L) }
    var internalZoomRatio by remember { mutableFloatStateOf(zoomRatio) }
    var isDragging by remember { mutableStateOf(false) }
    // True when the continuous zoom UI is the curved dial (swipe up) instead of the straight ruler (swipe sideways).
    var isDialMode by remember { mutableStateOf(false) }
    var customZoomStop by remember { mutableStateOf<Float?>(null) }
    var replacedStopIndex by remember { mutableIntStateOf(-1) }
    var originalStopRatio by remember { mutableFloatStateOf(0f) }

    // The wave ruler (drag sideways / pinch) floats above the buttons; the curved dial (swipe up) keeps its own layer.
    val rulerActive = isContinuousZooming && !isDialMode

    fun closeContinuousZoomBar() {
        if (!isContinuousZooming) return
        isContinuousZooming = false
        isDialMode = false
        val settlement = settleContinuousZoomStop(zoomStops = zoomStops, zoomRatio = internalZoomRatio)
        customZoomStop = settlement.customZoomStop.takeIf { frontCamera == null }
        replacedStopIndex = settlement.replacedStopIndex
        originalStopRatio = settlement.originalStopRatio
        settlement.snapZoomStop?.let(onZoomChange)
    }

    val currentZoomRatio = frontZoomRatio ?: zoomRatio
    LaunchedEffect(currentZoomRatio, isDragging, isContinuousZooming, viewModel.isZooming) {
        val keepCustomZoomStop = frontCamera == null && customZoomStop != null
        if (viewModel.isZooming || (!isDragging && !isContinuousZooming && !keepCustomZoomStop)) {
            internalZoomRatio = currentZoomRatio
        }
    }
    LaunchedEffect(viewModel.isZooming) {
        if (viewModel.isZooming) {
            isContinuousZooming = true
            customZoomStop = null
            replacedStopIndex = -1
        }
        lastInteractionTime = System.currentTimeMillis()
    }
    LaunchedEffect(zoomStops, customZoomStop, replacedStopIndex) {
        if (customZoomStop != null && replacedStopIndex !in zoomStops.indices) {
            customZoomStop = null
            replacedStopIndex = -1
        }
    }
    LaunchedEffect(isContinuousZooming, lastInteractionTime, isDragging, viewModel.isZooming) {
        if (isContinuousZooming && !isDragging && !viewModel.isZooming) {
            delay(if (isDialMode) 2500 else 2000)
            if (isContinuousZooming && !isDragging && !viewModel.isZooming) {
                closeContinuousZoomBar()
            }
        }
    }

    // Rotating the dial by dx pixels along its edge changes the zoom by the matching angle.
    fun applyDialDrag(dx: Float, dialWidthPx: Float) {
        if (dx == 0f || dialWidthPx <= 0f) return
        lastInteractionTime = System.currentTimeMillis()
        val radiusPx = dialWidthPx * M3ZoomDialRadiusFraction
        val degrees = (dx / radiusPx) * (180f / PI.toFloat())
        val lnDelta = -degrees / M3ZoomDialDegreesPerLn
        val newZoom = (internalZoomRatio * exp(lnDelta.toDouble()).toFloat()).coerceIn(minZoom, maxZoom)
        internalZoomRatio = newZoom
        onZoomChange(newZoom)
    }

    if (dialState != null) {
        val dialZoom = frontZoomRatio ?: internalZoomRatio
        val dialVisible = isContinuousZooming && isDialMode
        val dialStops = if (frontZoomRatio != null) includeCurrentZoomStop(zoomStops, frontZoomRatio) else zoomStops
        SideEffect {
            dialState.zoomRatio = dialZoom
            dialState.minZoom = minZoom
            dialState.maxZoom = maxZoom
            dialState.stops = dialStops
            dialState.mainCamera = mainCamera
            dialState.displayMode = displayMode
            dialState.visible = dialVisible
            dialState.onInteraction = { lastInteractionTime = System.currentTimeMillis() }
            dialState.onDragStart = {
                isDragging = true
                customZoomStop = null
                replacedStopIndex = -1
                lastInteractionTime = System.currentTimeMillis()
            }
            dialState.onDrag = { dx, widthPx -> applyDialDrag(dx, widthPx) }
            dialState.onDragEnd = {
                isDragging = false
                lastInteractionTime = System.currentTimeMillis()
            }
            dialState.onDismiss = {
                isDragging = false
                closeContinuousZoomBar()
            }
        }
        DisposableEffect(dialState) {
            onDispose { dialState.visible = false }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalInset)
            .height(M3ZoomBarHeight)
            .pointerInput(isCameraReady, minZoom, maxZoom, zoomStops, frontCamera?.cameraId, dialState) {
                if (!isCameraReady) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val slop = viewConfiguration.touchSlop
                    val dialWidthPx = size.width + 2 * horizontalInset.toPx()
                    var total = Offset.Zero
                    // 0 = undecided, 1 = straight ruler (sideways), 2 = curved dial (upward), -1 = ignored
                    var intent = 0
                    var dragAccumulated = 0f
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            when (intent) {
                                1 -> {
                                    val shouldClose = isContinuousZooming && !viewModel.isZooming
                                    isDragging = false
                                    lastInteractionTime = System.currentTimeMillis()
                                    if (shouldClose) closeContinuousZoomBar()
                                }
                                2 -> {
                                    // Keep the dial open for a moment so it can be grabbed again.
                                    isDragging = false
                                    lastInteractionTime = System.currentTimeMillis()
                                }
                            }
                            break
                        }
                        val delta = change.positionChange()
                        if (intent == 0) {
                            if (change.isConsumed) break
                            total += delta
                            if (total.getDistance() <= slop) continue
                            val horizontal = abs(total.x) >= abs(total.y)
                            val dialOpen = isContinuousZooming && isDialMode
                            intent = when {
                                dialOpen && horizontal -> 2
                                dialOpen -> {
                                    if (total.y > 0f) {
                                        isDragging = false
                                        closeContinuousZoomBar()
                                    }
                                    -1
                                }
                                horizontal -> 1
                                total.y < 0f && dialState != null -> 2
                                else -> -1
                            }
                            if (intent == -1) break
                            isDragging = true
                            customZoomStop = null
                            replacedStopIndex = -1
                            dragAccumulated = 0f
                            if (intent == 2) {
                                isDialMode = true
                                isContinuousZooming = true
                            }
                        }
                        when (intent) {
                            1 -> {
                                if (!isContinuousZooming) {
                                    dragAccumulated += delta.x
                                    if (abs(dragAccumulated) > 10.dp.toPx()) {
                                        isDialMode = false
                                        isContinuousZooming = true
                                    }
                                }
                                if (isContinuousZooming) {
                                    change.consume()
                                    lastInteractionTime = System.currentTimeMillis()
                                    // The wave crest sits at the zoom's position on a min..max axis, so dragging
                                    // right moves the crest right (zoom in) and the crest follows the finger.
                                    val usablePx = (size.width - 2 * M3WaveRulerSidePadding.toPx()).coerceAtLeast(1f)
                                    val lnRange = ln(maxZoom / minZoom).coerceAtLeast(0.01f)
                                    val gain = (3f / lnRange).coerceIn(0.5f, 1f)
                                    val newZoom = (internalZoomRatio * exp((delta.x / usablePx * lnRange * gain).toDouble()).toFloat())
                                        .coerceIn(minZoom, maxZoom)
                                    internalZoomRatio = newZoom
                                    onZoomChange(newZoom)
                                }
                            }
                            2 -> {
                                change.consume()
                                applyDialDrag(delta.x, dialWidthPx)
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        AnimatedVisibility(
            visible = !(isContinuousZooming && isDialMode),
            enter = fadeIn(M3Motion.fastEffects()) + expandHorizontally(),
            exit = fadeOut(M3Motion.fastEffects()) + shrinkHorizontally(),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            Surface(
                onClick = { viewModel.saveZoomDisplayMode(displayMode.next()) },
                shape = CircleShape,
                color = Color.Transparent,
                contentColor = colorScheme.onSurface,
                modifier = Modifier.size(M3ZoomBarHeight).glassSurface(CircleShape)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = AppIcons.SwapHoriz,
                        contentDescription = stringResource(R.string.toggle_display_mode),
                        modifier = Modifier.size(17.dp).autoRotate()
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = !(isContinuousZooming && isDialMode),
            enter = fadeIn(M3Motion.fastEffects()) + expandHorizontally(),
            exit = fadeOut(M3Motion.fastEffects()) + shrinkHorizontally(),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            if (trailingAction != null) {
                trailingAction()
            } else {
                Surface(
                    shape = CircleShape,
                    color = Color.Transparent,
                    contentColor = Color.White,
                    modifier = Modifier.size(M3ZoomBarHeight).glassSurface(CircleShape)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        MeteringModeButton(
                            mode = cameraState.meteringMode,
                            onModeChange = onMeteringModeChange,
                            enabled = !cameraState.videoRecordingState.isRecording &&
                                !cameraState.videoRecordingState.isProcessing
                        )
                    }
                }
            }
        }

        // Wave ruler: floats ABOVE the zoom buttons without taking any layout height.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(
                        constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
                    )
                    layout(placeable.width, 0) {
                        placeable.place(0, -placeable.height - M3WaveRulerGap.roundToPx())
                    }
                }
        ) {
            AnimatedVisibility(
                visible = rulerActive && isCameraReady,
                enter = fadeIn(M3Motion.fastEffects()) +
                    slideInVertically(animationSpec = M3Motion.offsetSpatial()) { it / 3 } +
                    scaleIn(
                        animationSpec = M3Motion.defaultSpatial(),
                        initialScale = 0.92f,
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    ),
                exit = fadeOut(M3Motion.fastEffects()) +
                    slideOutVertically(animationSpec = M3Motion.offsetSpatial()) { it / 3 } +
                    scaleOut(
                        animationSpec = M3Motion.defaultSpatial(),
                        targetScale = 0.92f,
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    )
            ) {
                M3WaveZoomRuler(
                    zoomRatio = frontZoomRatio ?: internalZoomRatio,
                    minZoom = minZoom,
                    maxZoom = maxZoom,
                    stops = if (frontZoomRatio != null) includeCurrentZoomStop(zoomStops, frontZoomRatio) else zoomStops,
                    mainCamera = mainCamera,
                    displayMode = displayMode,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(M3WaveRulerHeight)
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = if (isContinuousZooming && isDialMode) 0.dp else 44.dp)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            if (!isCameraReady) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = colorScheme.primary,
                    strokeWidth = 2.dp
                )
            } else {
                val effectiveStops = remember(zoomStops, customZoomStop, replacedStopIndex, frontZoomRatio) {
                    if (frontZoomRatio != null) {
                        includeCurrentZoomStop(zoomStops, frontZoomRatio)
                    } else {
                        buildM3EffectiveZoomStops(zoomStops, customZoomStop, replacedStopIndex)
                    }
                }
                val stopItems = remember(effectiveStops, availableCameras, currentCamera) {
                    buildZoomStopItems(
                        stops = effectiveStops,
                        availableCameras = availableCameras,
                        currentCamera = currentCamera
                    )
                }
                M3DiscreteZoomPill(
                    zoomRatio = frontZoomRatio ?: internalZoomRatio,
                    stopItems = stopItems,
                    macroCameras = macroCameras,
                    currentCameraId = currentCameraIdState,
                    mainCamera = mainCamera,
                    displayMode = displayMode,
                    rulerActive = rulerActive,
                    onZoomChange = { stop ->
                        val targetStop = if (customZoomStop != null && stop == customZoomStop) originalStopRatio else stop
                        if (frontZoomRatio == null || abs(stop - frontZoomRatio) > 0.01f) {
                            onZoomStopClick(targetStop)
                        }
                        customZoomStop = null
                        replacedStopIndex = -1
                        // When the curved dial is already open, move its pointer to the tapped
                        // stop and keep the dial from auto-closing early.
                        if (dialState != null && isDialMode) {
                            internalZoomRatio = targetStop
                            lastInteractionTime = System.currentTimeMillis()
                        }
                    },
                    onLensSwitch = onLensSwitch
                )
            }
        }
    }
}

@Composable
private fun M3DiscreteZoomPill(
    zoomRatio: Float,
    stopItems: List<ZoomStopItem>,
    macroCameras: List<CameraInfo>,
    currentCameraId: String,
    mainCamera: CameraInfo?,
    displayMode: ZoomDisplayMode,
    rulerActive: Boolean,
    onZoomChange: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val showCurrentFrontZoom = mainCamera?.lensType == LensType.FRONT
    val totalCount = stopItems.size + macroCameras.size
    val compact = totalCount > 5
    val scrollState = rememberScrollState()

    // Index space: stops first, then macro lenses.
    val isCurrentMacro = macroCameras.any { it.cameraId == currentCameraId }
    val selectedStopIndex = if (isCurrentMacro) -1 else stopItems.indices.minByOrNull {
        val item = stopItems[it]
        if (item.containsCamera(currentCameraId) && abs(item.zoomRatio - zoomRatio) <= 0.01f) {
            -1f
        } else {
            abs(item.zoomRatio - zoomRatio)
        }
    }
    val reportedIndex = when {
        isCurrentMacro -> stopItems.size + macroCameras.indexOfFirst { it.cameraId == currentCameraId }
        selectedStopIndex != null && abs(stopItems[selectedStopIndex].zoomRatio - zoomRatio) <= 0.01f -> selectedStopIndex
        else -> -1
    }

    // A tap moves the glass immediately; the zoom itself may take a moment to arrive at the stop.
    var pendingIndex by remember { mutableIntStateOf(-1) }
    LaunchedEffect(reportedIndex) { if (reportedIndex == pendingIndex) pendingIndex = -1 }
    LaunchedEffect(pendingIndex) {
        if (pendingIndex >= 0) {
            delay(1200)
            pendingIndex = -1
        }
    }
    LaunchedEffect(rulerActive) { if (rulerActive) pendingIndex = -1 }
    val activeIndex = if (pendingIndex in 0 until totalCount) pendingIndex else reportedIndex

    val itemLefts = remember(totalCount) { mutableStateListOf(*Array(totalCount) { Float.NaN }) }
    val itemRights = remember(totalCount) { mutableStateListOf(*Array(totalCount) { Float.NaN }) }
    val indicator = remember { LiquidIndicatorState() }
    val measured = itemLefts.none { it.isNaN() } && itemRights.none { it.isNaN() }
    val targetLeft = itemLefts.getOrNull(activeIndex)
    val targetRight = itemRights.getOrNull(activeIndex)
    LaunchedEffect(measured, targetLeft, targetRight) {
        if (measured && targetLeft != null && targetRight != null) {
            indicator.moveTo(targetLeft, targetRight)
        } else {
            indicator.hide()
        }
    }
    val recordBounds: (Int, LayoutCoordinates) -> Unit = { index, coordinates ->
        if (index in itemLefts.indices) {
            val x = coordinates.positionInParent().x
            val right = x + coordinates.size.width
            if (itemLefts[index] != x) itemLefts[index] = x
            if (itemRights[index] != right) itemRights[index] = right
        }
    }

    // One glass capsule (36.dp, same as both flanking buttons) with a lens that slides between stops.
    Surface(
        modifier = modifier.height(M3ZoomBarHeight).liquidGlassTrack(CircleShape),
        shape = CircleShape,
        color = Color.Transparent,
        contentColor = Color.White
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .then(if (compact) Modifier.horizontalScroll(scrollState) else Modifier)
                .padding(4.dp)
                .drawBehind { drawLiquidIndicator(indicator) }
        ) {
            Row(
                modifier = Modifier.fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                stopItems.forEachIndexed { index, item ->
                    val stop = item.zoomRatio
                    val isSelected = index == activeIndex
                    val displayedZoomRatio = if (showCurrentFrontZoom && isSelected) zoomRatio else stop
                    val label = when (displayMode) {
                        ZoomDisplayMode.ZOOM_RATIO -> formatZoomRatioLabel(displayedZoomRatio)
                        ZoomDisplayMode.FOCAL_LENGTH -> zoomRatioToFocalLength(displayedZoomRatio, mainCamera)
                    } + if (item.isCustomLensStop) "*" else ""

                    val fgColor by animateColorAsState(
                        targetValue = if (isSelected) Color.White else Color.White.copy(alpha = 0.72f),
                        animationSpec = M3Motion.fastEffects(),
                        label = "m3ZoomStopFg"
                    )
                    val labelScale by animateFloatAsState(
                        targetValue = if (isSelected) 1.08f else 1f,
                        animationSpec = M3Motion.fastSpatial(),
                        label = "m3ZoomStopScale"
                    )

                    // Constant padding + weight: the lens must not chase labels that resize.
                    Box(
                        modifier = Modifier
                            .onPlaced { recordBounds(index, it) }
                            .fillMaxHeight()
                            .semantics { selected = isSelected }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button
                            ) {
                                pendingIndex = index
                                val cameraId = item.targetCameraId(currentCameraId)
                                if (cameraId != null && cameraId != currentCameraId) {
                                    onLensSwitch(cameraId)
                                } else {
                                    onZoomChange(stop)
                                }
                            }
                            .padding(horizontal = 9.dp)
                            .autoRotate(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = fgColor,
                            style = MaterialTheme.typography.labelMedium.tabularNumerals().copy(
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.graphicsLayer {
                                scaleX = labelScale
                                scaleY = labelScale
                            }
                        )
                        if (item.isLensStop && !isSelected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 2.dp)
                                    .size(2.5.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.55f))
                            )
                        }
                    }
                }

                if (macroCameras.isNotEmpty()) {
                    if (stopItems.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(12.dp)
                                .background(Color.White.copy(alpha = 0.28f))
                        )
                    }
                    macroCameras.forEachIndexed { macroIndex, macroCam ->
                        val index = stopItems.size + macroIndex
                        val isSelected = index == activeIndex
                        val tint by animateColorAsState(
                            targetValue = if (isSelected) Color.White else Color.White.copy(alpha = 0.72f),
                            animationSpec = M3Motion.fastEffects(),
                            label = "m3MacroTint"
                        )
                        Box(
                            modifier = Modifier
                                .onPlaced { recordBounds(index, it) }
                                .fillMaxHeight()
                                .width(30.dp)
                                .semantics { selected = isSelected }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button
                                ) {
                                    pendingIndex = index
                                    onLensSwitch(macroCam.cameraId)
                                }
                                .autoRotate(),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.FilterVintage,
                                contentDescription = stringResource(R.string.m3_camera_macro),
                                tint = tint,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Wave-shaped zoom ruler shown above the zoom buttons while the zoom is dragged or pinched.
 *
 * The axis spans min..max zoom (log scale), so the crest literally sits where the current zoom is
 * and follows the finger. Ticks near the crest are taller and lifted along a smooth cosine bell,
 * the baseline bulges into a small liquid hump, lens stops get accent ticks, and the readout rides
 * on top of the crest.
 */
@Composable
private fun M3WaveZoomRuler(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    stops: List<Float>,
    mainCamera: CameraInfo?,
    displayMode: ZoomDisplayMode,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val baseStyle = MaterialTheme.typography.labelMedium.tabularNumerals()
    val readoutStyle = remember(baseStyle) {
        baseStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
    val label = when (displayMode) {
        ZoomDisplayMode.ZOOM_RATIO -> formatZoomRatioLabel(zoomRatio)
        ZoomDisplayMode.FOCAL_LENGTH -> zoomRatioToFocalLength(zoomRatio, mainCamera)
    }

    val minLn = ln(minZoom.coerceAtLeast(0.1f))
    val maxLn = ln(maxZoom.coerceAtLeast(minZoom + 0.01f))
    val rangeLn = (maxLn - minLn).coerceAtLeast(0.01f)
    fun fractionOf(zoom: Float): Float = ((ln(zoom.coerceAtLeast(0.1f)) - minLn) / rangeLn).coerceIn(0f, 1f)

    // A touch of spring keeps the crest feeling liquid instead of glued to the raw touch events.
    val crest = animateFloatAsState(
        targetValue = fractionOf(zoomRatio),
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 700f),
        label = "m3WaveRulerCrest"
    )

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val pad = M3WaveRulerSidePadding.toPx()
        val usable = (w - 2 * pad).coerceAtLeast(1f)
        val baseY = h - 6.dp.toPx()
        val amp = M3WaveRulerAmplitude.toPx()
        val radius = M3WaveRulerCrestRadius.toPx()
        val cursorX = pad + crest.value * usable

        // Smooth bell: 1 at the crest, 0 beyond `radius`, zero slope at both ends.
        fun bump(x: Float): Float {
            val d = abs(x - cursorX) / radius
            if (d >= 1f) return 0f
            val c = cos(d * PI.toFloat() / 2f)
            return c * c
        }

        // Baseline with a liquid hump under the crest, plus a soft filled body below it.
        val curve = Path()
        val body = Path()
        val step = 3.dp.toPx()
        var x = pad
        val startY = baseY - amp * bump(x)
        curve.moveTo(x, startY)
        body.moveTo(x, baseY)
        body.lineTo(x, startY)
        while (x < w - pad) {
            x = min(x + step, w - pad)
            val y = baseY - amp * bump(x)
            curve.lineTo(x, y)
            body.lineTo(x, y)
        }
        body.lineTo(w - pad, baseY)
        body.close()

        drawPath(path = body, color = Color.Black.copy(alpha = 0.26f))
        drawPath(
            path = body,
            brush = Brush.verticalGradient(
                colors = listOf(Color.White.copy(alpha = 0.26f), Color.White.copy(alpha = 0.04f)),
                startY = baseY - amp,
                endY = baseY
            )
        )
        drawPath(
            path = curve,
            color = Color.White.copy(alpha = 0.55f),
            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        // Tick comb standing on the curve; taller and brighter toward the crest.
        val tickCount = (usable / 6.dp.toPx()).toInt().coerceAtLeast(10)
        for (i in 0..tickCount) {
            val tx = pad + usable * i / tickCount
            val b = bump(tx)
            val major = i % 5 == 0
            val tickBase = baseY - amp * b
            val tickHeight = (if (major) 9.dp.toPx() else 5.dp.toPx()) + 14.dp.toPx() * b
            val tickAlpha = (0.30f + 0.70f * b + if (major) 0.10f else 0f).coerceIn(0f, 1f)
            val tickWidth = if (major) 1.8.dp.toPx() else 1.2.dp.toPx()
            drawLine(
                color = Color.Black.copy(alpha = 0.22f * tickAlpha),
                start = Offset(tx, tickBase),
                end = Offset(tx, tickBase - tickHeight),
                strokeWidth = tickWidth + 1.5.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawLine(
                color = Color.White.copy(alpha = tickAlpha),
                start = Offset(tx, tickBase),
                end = Offset(tx, tickBase - tickHeight),
                strokeWidth = tickWidth,
                cap = StrokeCap.Round
            )
        }

        // Lens stops (the 25 / 35 / 50 ... positions) get a longer accent tick.
        stops.filter { it in minZoom..maxZoom }.forEach { stop ->
            val sx = pad + fractionOf(stop) * usable
            val b = bump(sx)
            val sBase = baseY - amp * b
            val sHeight = 15.dp.toPx() + 10.dp.toPx() * b
            drawLine(
                color = Color.White.copy(alpha = 0.92f),
                start = Offset(sx, sBase),
                end = Offset(sx, sBase - sHeight),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        // Crest marker and the readout bubble riding on top of it.
        val crestBase = baseY - amp
        val crestTop = crestBase - 26.dp.toPx()
        drawLine(
            color = Color.White,
            start = Offset(cursorX, crestBase),
            end = Offset(cursorX, crestTop),
            strokeWidth = 2.5.dp.toPx(),
            cap = StrokeCap.Round
        )
        val layout = textMeasurer.measure(label, readoutStyle)
        val bubbleW = layout.size.width + 22.dp.toPx()
        val bubbleH = 24.dp.toPx()
        val bubbleLeft = (cursorX - bubbleW / 2f).coerceIn(2.dp.toPx(), (w - bubbleW - 2.dp.toPx()).coerceAtLeast(2.dp.toPx()))
        val bubbleTop = crestTop - 5.dp.toPx() - bubbleH
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.38f),
            topLeft = Offset(bubbleLeft, bubbleTop),
            size = Size(bubbleW, bubbleH),
            cornerRadius = CornerRadius(bubbleH / 2f)
        )
        drawLiquidGlassLens(left = bubbleLeft, top = bubbleTop, width = bubbleW, height = bubbleH)
        drawText(
            textLayoutResult = layout,
            topLeft = Offset(
                bubbleLeft + (bubbleW - layout.size.width) / 2f,
                bubbleTop + (bubbleH - layout.size.height) / 2f
            )
        )
    }
}

/**
 * Material 3 Borderless Vertical Zoom Rail for XPAN viewfinder side controls.
 */
@Composable
internal fun M3ZoomControlBarVertical(
    viewModel: CameraViewModel,
    zoomRatio: Float,
    availableCameras: List<CameraInfo>,
    currentCameraId: String,
    onZoomChange: (Float) -> Unit,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onMeteringModeChange: (MeteringMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val displayMode by viewModel.zoomDisplayMode.collectAsState()
    val currentCamera = availableCameras.find { it.cameraId == currentCameraId }
    val frontCamera = currentCamera?.takeIf { it.lensType == LensType.FRONT }
    val mainCamera = frontCamera ?: availableCameras.find { it.lensType == LensType.BACK_MAIN }
    val customFocalLengths by preferenceValue { it.customFocalLengths }
    val hiddenFocalLengths by preferenceValue { it.hiddenFocalLengths }
    val lensZoomStops = viewModel.calculateLensZoomStops(availableCameras, currentCamera)
    val zoomStops = viewModel.allZoomStops(lensZoomStops, mainCamera, currentCamera, customFocalLengths, hiddenFocalLengths)
    val macroCameras = remember(availableCameras) {
        availableCameras.filter { it.lensType == LensType.BACK_MACRO }
    }
    val cameraState by viewModel.state.collectAsState()
    val frontZoomRatio = frontCamera?.let { cameraState.zoomRatio * it.frontDisplayZoomBase() }
    val frontZoomRange = frontCamera?.frontDisplayZoomRange()
    val minZoom = remember(cameraState.availableCameras, frontCamera) {
        frontZoomRange?.start ?: cameraState.availableCameras.filter { it.lensType != LensType.FRONT }
            .minOfOrNull { it.minZoom * it.displayIntrinsicZoomRatio } ?: 1f
    }
    val maxZoom = remember(cameraState.availableCameras, frontCamera) {
        frontZoomRange?.endInclusive ?: cameraState.availableCameras.filter { it.lensType != LensType.FRONT }
            .maxOfOrNull { it.maxZoom * it.displayIntrinsicZoomRatio } ?: 20f
    }
    var internalZoomRatio by remember { mutableFloatStateOf(zoomRatio) }
    LaunchedEffect(frontZoomRatio ?: zoomRatio) {
        internalZoomRatio = frontZoomRatio ?: zoomRatio
    }

    val effectiveStops = remember(zoomStops, frontZoomRatio) {
        if (frontZoomRatio != null) includeCurrentZoomStop(zoomStops, frontZoomRatio) else zoomStops
    }
    val stopItems = remember(effectiveStops, availableCameras, currentCamera) {
        buildZoomStopItems(effectiveStops, availableCameras, currentCamera)
    }

    Surface(
        modifier = modifier
            .pointerInput(minZoom, maxZoom) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    val newZoom = (internalZoomRatio * exp(-dragAmount.toDouble() * 0.0025).toFloat())
                        .coerceIn(minZoom, maxZoom)
                    internalZoomRatio = newZoom
                    onZoomChange(newZoom)
                }
            },
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { viewModel.saveZoomDisplayMode(displayMode.next()) },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AppIcons.SwapHoriz,
                    contentDescription = stringResource(R.string.toggle_display_mode),
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp).autoRotate()
                )
            }

            val isCurrentMacro = macroCameras.any { it.cameraId == currentCameraId }
            val currentZoom = frontZoomRatio ?: internalZoomRatio
            val selectedIndex = if (isCurrentMacro) -1 else stopItems.indices.minByOrNull {
                abs(stopItems[it].zoomRatio - currentZoom)
            }

            stopItems.forEachIndexed { index, item ->
                val isSelected = index == selectedIndex && abs(item.zoomRatio - currentZoom) <= 0.01f
                val label = when (displayMode) {
                    ZoomDisplayMode.ZOOM_RATIO -> formatZoomRatioLabel(item.zoomRatio)
                    ZoomDisplayMode.FOCAL_LENGTH -> zoomRatioToFocalLength(item.zoomRatio, mainCamera)
                }
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 28.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) colorScheme.primary else Color.Transparent)
                        .clickable(role = Role.Button) {
                            val cameraId = item.targetCameraId(currentCameraId)
                            if (cameraId != null && cameraId != currentCameraId) {
                                onLensSwitch(cameraId)
                            } else {
                                onZoomStopClick(item.zoomRatio)
                            }
                        }
                        .autoRotate(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) colorScheme.onPrimary else colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabularNumerals(),
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }

            MeteringModeButton(
                mode = cameraState.meteringMode,
                onModeChange = onMeteringModeChange,
                enabled = !cameraState.videoRecordingState.isRecording &&
                    !cameraState.videoRecordingState.isProcessing
            )
        }
    }
}

private fun buildM3EffectiveZoomStops(
    zoomStops: List<Float>,
    customZoomStop: Float?,
    replacedStopIndex: Int
): List<Float> {
    if (customZoomStop == null || replacedStopIndex !in zoomStops.indices) {
        return zoomStops
    }
    return zoomStops.toMutableList().apply {
        this[replacedStopIndex] = customZoomStop
    }
}
