package com.hinnka.mycamera.ui.camera

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.matchParentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val CapsuleFill = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.20f),
        Color.White.copy(alpha = 0.07f),
        Color.White.copy(alpha = 0.11f)
    )
)
private val CapsuleBorderColor = Color.White.copy(alpha = 0.26f)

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
