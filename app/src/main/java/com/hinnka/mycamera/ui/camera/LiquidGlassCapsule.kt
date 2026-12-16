package com.hinnka.mycamera.ui.camera

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val CapsuleFill = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.34f),
        Color.White.copy(alpha = 0.16f),
        Color.White.copy(alpha = 0.22f)
    )
)
private val CapsuleBorderColor = Color.White.copy(alpha = 0.45f)

/**
 * Frosted glass treatment shared by the camera controls. Keeps the monochrome palette:
 * translucent white fill, low-alpha white rim, soft shadow and an API 31+ blur of the
 * fill layer. Older APIs keep the translucent fill without a blur.
 */
fun Modifier.liquidGlassCapsule(
    shape: Shape,
    blurRadius: Dp = 8.dp,
): Modifier = this
    .shadow(
        elevation = 10.dp,
        shape = shape,
        ambientColor = Color.Black.copy(alpha = 0.30f),
        spotColor = Color.Black.copy(alpha = 0.22f),
    )
    .clip(shape)
    .background(brush = CapsuleFill, shape = shape)
    .then(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Modifier.graphicsLayer {
                renderEffect = RenderEffect.createBlurEffect(
                    blurRadius.toPx(),
                    blurRadius.toPx(),
                    Shader.TileMode.CLAMP,
                ).asComposeRenderEffect()
            }
        } else {
            Modifier
        }
    )
    .border(width = 1.dp, color = CapsuleBorderColor, shape = shape)

/** Glass capsule container with optional overlay content drawn above the frosted fill. */
@Composable
fun LiquidGlassCapsule(
    modifier: Modifier = Modifier,
    shape: Shape,
    blurRadius: Dp = 8.dp,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .liquidGlassCapsule(shape = shape, blurRadius = blurRadius),
        )
        content()
    }
}

// ---------------------------------------------------------------------------------------------
// Liquid-glass track + sliding lens
//
// Used by the mode switcher (Photo / Video / Pro) and the zoom stop pill. The pair works like this:
//  * liquidGlassTrack()      - ONE capsule that holds every option (translucent fill, specular band,
//                              inner glow, rim light, soft shadow).
//  * LiquidIndicatorState    - animates the left and right edge of the active "lens" separately.
//                              The leading edge runs ahead of the trailing edge, so the lens stretches
//                              while it travels and springs back to the option width when it lands.
//  * drawLiquidIndicator()   - paints that lens inside drawBehind {}, so animating it never
//                              recomposes or re-lays out anything.
// ---------------------------------------------------------------------------------------------

private val TrackFill = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.20f),
        Color.White.copy(alpha = 0.07f),
        Color.White.copy(alpha = 0.12f)
    )
)
private val TrackRim = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.55f),
        Color.White.copy(alpha = 0.10f),
        Color.White.copy(alpha = 0.30f)
    )
)

/** Single glass capsule that contains a whole row of options. */
fun Modifier.liquidGlassTrack(shape: Shape = CircleShape): Modifier = this
    .shadow(
        elevation = 8.dp,
        shape = shape,
        ambientColor = Color.Black.copy(alpha = 0.26f),
        spotColor = Color.Black.copy(alpha = 0.18f),
    )
    .clip(shape)
    .background(brush = TrackFill, shape = shape)
    .drawBehind {
        val w = size.width
        val h = size.height
        // Specular band hugging the top edge.
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0f)),
                startY = 0f,
                endY = h * 0.5f
            ),
            topLeft = Offset(h * 0.30f, 1.dp.toPx()),
            size = Size((w - h * 0.60f).coerceAtLeast(0f), h * 0.42f),
            cornerRadius = CornerRadius(h * 0.21f)
        )
        // Soft inner glow along the bottom edge.
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, Color.White.copy(alpha = 0.10f)),
                startY = h * 0.55f,
                endY = h
            )
        )
    }
    .border(width = 1.dp, brush = TrackRim, shape = shape)

/** Paints one glass lens (the active-option highlight). Coordinates are in the current DrawScope. */
internal fun DrawScope.drawLiquidGlassLens(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    alpha: Float = 1f,
) {
    if (width <= 0f || height <= 0f || alpha <= 0.01f) return
    val corner = CornerRadius(height / 2f)
    val origin = Offset(left, top)
    val lensSize = Size(width, height)

    // Body: bright glass that fades toward the middle and picks up light again at the bottom.
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.40f),
                Color.White.copy(alpha = 0.16f),
                Color.White.copy(alpha = 0.26f)
            ),
            startY = top,
            endY = top + height
        ),
        topLeft = origin,
        size = lensSize,
        cornerRadius = corner,
        alpha = alpha
    )
    // Specular highlight on the upper half.
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color.White.copy(alpha = 0.50f), Color.White.copy(alpha = 0f)),
            startY = top,
            endY = top + height * 0.55f
        ),
        topLeft = Offset(left + height * 0.28f, top + 1.dp.toPx()),
        size = Size((width - height * 0.56f).coerceAtLeast(0f), height * 0.40f),
        cornerRadius = CornerRadius(height * 0.20f),
        alpha = alpha
    )
    // Rim light: strong on top, faint on the sides, medium on the bottom.
    val rimInset = 0.5.dp.toPx()
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.85f),
                Color.White.copy(alpha = 0.20f),
                Color.White.copy(alpha = 0.50f)
            ),
            startY = top,
            endY = top + height
        ),
        topLeft = Offset(left + rimInset, top + rimInset),
        size = Size((width - 2 * rimInset).coerceAtLeast(0f), (height - 2 * rimInset).coerceAtLeast(0f)),
        cornerRadius = CornerRadius((height / 2f - rimInset).coerceAtLeast(0f)),
        style = Stroke(width = 1.dp.toPx()),
        alpha = alpha
    )
}

/**
 * Drives a sliding glass lens. Call [moveTo] with the target option's left/right edges (in the
 * coordinates of the container that draws the lens) and [hide] when nothing is selected.
 */
@Stable
class LiquidIndicatorState {
    internal val left = Animatable(0f)
    internal val right = Animatable(0f)
    internal val alpha = Animatable(0f)
    internal var targetWidth = 0f

    suspend fun moveTo(newLeft: Float, newRight: Float) {
        targetWidth = newRight - newLeft
        if (alpha.value < 0.05f) {
            // Nothing visible yet: appear in place instead of flying in from wherever it last was.
            left.snapTo(newLeft)
            right.snapTo(newRight)
            alpha.animateTo(1f, tween(durationMillis = 160))
        } else {
            coroutineScope {
                val movingRight = newRight >= right.value
                launch { alpha.animateTo(1f, tween(durationMillis = 120)) }
                launch { left.animateTo(newLeft, if (movingRight) TrailingEdgeSpec else LeadingEdgeSpec) }
                launch { right.animateTo(newRight, if (movingRight) LeadingEdgeSpec else TrailingEdgeSpec) }
            }
        }
    }

    suspend fun hide() {
        alpha.animateTo(0f, tween(durationMillis = 140))
    }
}

private val LeadingEdgeSpec = spring<Float>(dampingRatio = 0.74f, stiffness = 560f)
private val TrailingEdgeSpec = spring<Float>(dampingRatio = 0.90f, stiffness = 190f)

/** Draws the lens of [state] vertically centred in the current DrawScope, squashing slightly while stretched. */
internal fun DrawScope.drawLiquidIndicator(state: LiquidIndicatorState) {
    val l = state.left.value
    val w = state.right.value - l
    if (w <= 0f) return
    val base = state.targetWidth.coerceAtLeast(1f)
    val stretch = ((w - base) / base).coerceIn(-0.25f, 0.8f)
    val squash = (1f - 0.10f * stretch).coerceIn(0.88f, 1.05f)
    val h = size.height * squash
    drawLiquidGlassLens(
        left = l,
        top = (size.height - h) / 2f,
        width = w,
        height = h,
        alpha = state.alpha.value
    )
}
