package com.hinnka.mycamera.ui.camera.m3

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.camera.CameraInfo
import com.hinnka.mycamera.ui.camera.ZoomDisplayMode
import com.hinnka.mycamera.ui.camera.zoomRatioToFocalLength
import com.hinnka.mycamera.ui.theme.M3Motion
import com.hinnka.mycamera.ui.theme.tabularNumerals
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Dial radius as a fraction of the screen width. Shared with the drag handler so the dial follows the finger. */
internal const val M3ZoomDialRadiusFraction = 0.74f

/** Degrees of dial rotation per natural-log unit of zoom (zoom is spaced logarithmically along the arc). */
internal const val M3ZoomDialDegreesPerLn = 42f

/**
 * Height of the dial's visible arc region. The arc is drawn at the top of the composable, so keeping
 * this close to the arc's own extent makes the dial hug the zoom buttons instead of floating high.
 */
private val M3ZoomDialHeight = 180.dp

private const val VisibleHalfSpanDegrees = 52f
private const val ReadoutHideLabelDegrees = 11f

/**
 * Shared state between [M3ZoomControlBar] (which owns the zoom logic and gestures) and [M3ZoomDial]
 * (which draws the curved dial in its own layer so it can use a large touch area).
 */
@Stable
internal class M3ZoomDialState {
    var visible by mutableStateOf(false)
    var zoomRatio by mutableFloatStateOf(1f)
    var minZoom by mutableFloatStateOf(1f)
    var maxZoom by mutableFloatStateOf(1f)
    var stops by mutableStateOf<List<Float>>(emptyList())
    var mainCamera by mutableStateOf<CameraInfo?>(null)
    var displayMode by mutableStateOf(ZoomDisplayMode.ZOOM_RATIO)

    // Installed by M3ZoomControlBar on every composition.
    var onInteraction: () -> Unit = {}
    var onDragStart: () -> Unit = {}
    var onDrag: (dx: Float, dialWidthPx: Float) -> Unit = { _, _ -> }
    var onDragEnd: () -> Unit = {}
    var onDismiss: () -> Unit = {}
}

/** A big circle whose top edge sits at the top of the composable; also defines the touch area. */
private object ZoomDialDiscShape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val radius = size.width * M3ZoomDialRadiusFraction
        val path = Path().apply {
            addOval(Rect(Offset(size.width / 2f - radius, 0f), Size(radius * 2f, radius * 2f)))
        }
        return Outline.Generic(path)
    }
}

/**
 * Curved zoom dial shown when the zoom buttons are swiped upward.
 * The dial rotates with the zoom level: a fixed pointer sits at the top centre, the current value
 * is read out under it, and the lens stops are labelled along the arc.
 */
@Composable
internal fun M3ZoomDial(
    state: M3ZoomDialState,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = state.visible,
        enter = fadeIn(M3Motion.fastEffects()) + slideInVertically(initialOffsetY = { it / 8 }),
        exit = fadeOut(M3Motion.fastEffects()),
        modifier = modifier
    ) {
        val textMeasurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.labelMedium.tabularNumerals()
        val readoutStyle = remember(baseStyle) {
            baseStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        val readoutSubStyle = remember(baseStyle) {
            baseStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.62f))
        }
        val stopStyle = remember(baseStyle) {
            baseStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        val stopSubStyle = remember(baseStyle) {
            baseStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.5f))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(M3ZoomDialHeight)
                .clip(ZoomDialDiscShape)
                .dialDragGestures(state)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawZoomDial(
                    state = state,
                    textMeasurer = textMeasurer,
                    readoutStyle = readoutStyle,
                    readoutSubStyle = readoutSubStyle,
                    stopStyle = stopStyle,
                    stopSubStyle = stopSubStyle
                )
            }
        }
    }
}

/** Horizontal drag rotates the dial; a downward swipe dismisses it. */
private fun Modifier.dialDragGestures(state: M3ZoomDialState): Modifier =
    pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            state.onInteraction()
            val slop = viewConfiguration.touchSlop
            var total = Offset.Zero
            // 0 = undecided, 1 = horizontal dial drag, 2 = vertical (handled / ignored)
            var mode = 0
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (mode == 1) state.onDragEnd() else state.onInteraction()
                    break
                }
                val delta = change.positionChange()
                if (mode == 0) {
                    total += delta
                    if (total.getDistance() > slop) {
                        if (abs(total.x) >= abs(total.y)) {
                            mode = 1
                            state.onDragStart()
                        } else {
                            mode = 2
                            if (total.y > 0f) state.onDismiss()
                        }
                    } else {
                        continue
                    }
                }
                when (mode) {
                    1 -> {
                        change.consume()
                        state.onDrag(delta.x, size.width.toFloat())
                    }
                    2 -> change.consume()
                }
            }
        }
    }

private fun DrawScope.drawZoomDial(
    state: M3ZoomDialState,
    textMeasurer: TextMeasurer,
    readoutStyle: TextStyle,
    readoutSubStyle: TextStyle,
    stopStyle: TextStyle,
    stopSubStyle: TextStyle
) {
    val w = size.width
    val radius = w * M3ZoomDialRadiusFraction
    val center = Offset(w / 2f, radius)

    // Dial face and thin outer edge, like the reference design.
    drawRect(color = Color(0xFF0E0E10).copy(alpha = 0.92f))
    drawCircle(
        color = Color.White.copy(alpha = 0.26f),
        radius = radius - 0.5.dp.toPx(),
        center = center,
        style = Stroke(width = 1.dp.toPx())
    )

    val zoom = state.zoomRatio.coerceAtLeast(0.1f)
    val minZoom = state.minZoom.coerceAtLeast(0.1f)
    val maxZoom = state.maxZoom.coerceAtLeast(minZoom + 0.01f)
    val curLn = ln(zoom)
    val minLn = ln(minZoom)
    val maxLn = ln(maxZoom)
    val degPerLn = M3ZoomDialDegreesPerLn
    val spanLn = VisibleHalfSpanDegrees / degPerLn
    val loLn = max(minLn, curLn - spanLn)
    val hiLn = min(maxLn, curLn + spanLn)

    fun polar(r: Float, degrees: Float): Offset {
        val rad = Math.toRadians(degrees.toDouble())
        return Offset(
            center.x + r * sin(rad).toFloat(),
            center.y - r * cos(rad).toFloat()
        )
    }

    fun degreesFor(ln: Float): Float = (ln - curLn) * degPerLn
    fun fadeFor(degrees: Float): Float = (1f - 0.65f * (abs(degrees) / 42f)).coerceIn(0.25f, 1f)

    // Consistent tick hierarchy: minor < whole-number < lens stop.
    val tickMinorLength = 6.dp.toPx()
    val tickWholeLength = 10.dp.toPx()
    val tickStopLength = 16.dp.toPx()
    val tickOuter = radius - 12.dp.toPx()

    fun drawTick(ln: Float, length: Float, widthPx: Float, alpha: Float) {
        val deg = degreesFor(ln)
        val fade = fadeFor(deg)
        drawLine(
            color = Color.White.copy(alpha = (alpha * fade).coerceIn(0f, 1f)),
            start = polar(tickOuter, deg),
            end = polar(tickOuter - length, deg),
            strokeWidth = widthPx,
            cap = StrokeCap.Round
        )
    }

    // Marked values: the lens/zoom stops (labelled) plus whole-number zoom levels (unlabelled).
    val stops = state.stops.filter { it in minZoom..maxZoom }
    val wholeNumbers = buildList {
        val first = max(1, ceil(exp(loLn)).toInt())
        val last = floor(exp(hiLn)).toInt()
        for (n in first..last) {
            if (stops.none { abs(it - n) < 0.02f }) add(n.toFloat())
        }
    }
    val markerLns = (stops.map { ln(it) } + wholeNumbers.map { ln(it) })

    // Minor ticks: evenly spaced in log space and anchored to minZoom so they don't "swim" while scrolling.
    val stepLn = 0.075f
    var i = ceil((loLn - minLn) / stepLn).toInt().coerceAtLeast(0)
    while (true) {
        val t = minLn + i * stepLn
        if (t > hiLn + 1e-4f) break
        if (markerLns.none { abs(it - t) < 0.02f }) {
            drawTick(t, length = tickMinorLength, widthPx = 1.dp.toPx(), alpha = 0.4f)
        }
        i++
    }

    // Unlabelled whole-number ticks.
    wholeNumbers.forEach { n ->
        val deg = degreesFor(ln(n))
        if (abs(deg) <= VisibleHalfSpanDegrees) {
            drawTick(ln(n), length = tickWholeLength, widthPx = 1.5.dp.toPx(), alpha = 0.6f)
        }
    }

    // Stops: long tick + upright label just above the tick end.
    val labelRadius = tickOuter - tickStopLength - 14.dp.toPx()
    stops.forEach { stop ->
        val stopLn = ln(stop)
        val deg = degreesFor(stopLn)
        if (abs(deg) > VisibleHalfSpanDegrees) return@forEach
        drawTick(stopLn, length = tickStopLength, widthPx = 2.dp.toPx(), alpha = 0.95f)
        if (abs(deg) < ReadoutHideLabelDegrees) return@forEach

        val fade = fadeFor(deg)
        val (primary, secondary) = dialTexts(stop, state.mainCamera, state.displayMode, forStopLabel = true)
        val labelCenter = polar(labelRadius, deg)
        drawCenteredText(textMeasurer, primary, stopStyle, labelCenter.copy(y = labelCenter.y - 7.dp.toPx()), fade)
        drawCenteredText(textMeasurer, secondary, stopSubStyle, labelCenter.copy(y = labelCenter.y + 7.dp.toPx()), fade)
    }

    // Fixed pointer at the top centre.
    val pointer = Path().apply {
        moveTo(center.x - 6.dp.toPx(), 2.dp.toPx())
        lineTo(center.x + 6.dp.toPx(), 2.dp.toPx())
        lineTo(center.x, 11.dp.toPx())
        close()
    }
    drawPath(path = pointer, color = Color.White, style = Fill)

    // Current value under the pointer.
    val (readout, readoutSub) = dialTexts(zoom, state.mainCamera, state.displayMode, forStopLabel = false)
    drawCenteredText(textMeasurer, readout, readoutStyle, Offset(center.x, 30.dp.toPx()), 1f)
    drawCenteredText(textMeasurer, readoutSub, readoutSubStyle, Offset(center.x, 46.dp.toPx()), 1f)
}

private fun DrawScope.drawCenteredText(
    textMeasurer: TextMeasurer,
    text: String,
    style: TextStyle,
    center: Offset,
    alpha: Float
) {
    val layout = textMeasurer.measure(text, style)
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(center.x - layout.size.width / 2f, center.y - layout.size.height / 2f),
        alpha = alpha
    )
}

/** Returns (primary, secondary) text for a zoom value, honouring the ratio / focal-length display mode. */
private fun dialTexts(
    ratio: Float,
    mainCamera: CameraInfo?,
    displayMode: ZoomDisplayMode,
    forStopLabel: Boolean
): Pair<String, String> {
    val ratioText = if (forStopLabel) dialStopNumber(ratio) else dialReadoutRatio(ratio)
    val focalText = zoomRatioToFocalLength(ratio, mainCamera) + "MM"
    return when (displayMode) {
        ZoomDisplayMode.ZOOM_RATIO -> ratioText to focalText
        ZoomDisplayMode.FOCAL_LENGTH -> focalText to ratioText
    }
}

private fun dialStopNumber(ratio: Float): String {
    val rounded = (ratio * 10f).roundToInt() / 10f
    return if (rounded >= 10f || abs(rounded - rounded.roundToInt()) < 0.05f) {
        rounded.roundToInt().toString()
    } else {
        String.format(Locale.getDefault(), "%.1f", rounded)
    }
}

private fun dialReadoutRatio(ratio: Float): String {
    val rounded = (ratio * 10f).roundToInt() / 10f
    return if (rounded < 10f) {
        String.format(Locale.getDefault(), "%.1f", rounded) + "×"
    } else {
        rounded.roundToInt().toString() + "×"
    }
}
