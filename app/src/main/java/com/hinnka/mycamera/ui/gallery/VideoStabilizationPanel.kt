package com.hinnka.mycamera.ui.gallery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.hinnka.mycamera.R
import com.hinnka.mycamera.stabilization.post.StabilizationSettings
import com.hinnka.mycamera.stabilization.post.VideoStabilizationController
import com.hinnka.mycamera.stabilization.post.VideoStabilizationController.Phase
import com.hinnka.mycamera.ui.components.CustomSlider
import kotlin.math.roundToInt

/**
 * "Stabilize" tab of the video editor: one strength slider (0 = off) plus status feedback.
 * Styled like [com.hinnka.mycamera.ui.components.LutIntensitySlider], which the video LUT tab uses.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun VideoStabilizationPanel(
    controller: VideoStabilizationController,
    modifier: Modifier = Modifier,
) {
    val strength = controller.strength
    val percent = (strength * 100f).roundToInt()
    val phase = controller.phase

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.video_stabilization_strength),
                color = Color.White,
                fontSize = 12.sp,
                lineHeight = 14.sp
            )
            Text(
                text = if (percent == 0) stringResource(R.string.video_stabilization_off) else "$percent%",
                color = Color.White,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }

        CustomSlider(
            value = strength,
            onValueChange = controller::updateStrength,
            onDoubleTap = {
                controller.updateStrength(if (strength > 0f) 0f else StabilizationSettings.DEFAULT_STRENGTH)
            },
            valueRange = 0f..1f,
            activeTrackColor = Color.White,
            inactiveTrackColor = Color.Gray.copy(alpha = 0.5f),
            thumbColor = Color.White,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        when {
            phase == Phase.ANALYZING -> {
                Text(
                    text = stringResource(
                        R.string.video_stabilization_analyzing,
                        (controller.analysisProgress * 100f).roundToInt()
                    ),
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { controller.analysisProgress },
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.2f),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            phase == Phase.FAILED -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.video_stabilization_failed),
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 12.sp,
                    )
                    TextButton(onClick = controller::retry) {
                        Text(stringResource(R.string.video_stabilization_retry))
                    }
                }
            }

            strength > 0f && phase == Phase.READY -> {
                Text(
                    text = stringResource(R.string.video_stabilization_crop, controller.cropPercent),
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 12.sp,
                )
            }

            strength <= 0f -> {
                Text(
                    text = stringResource(R.string.video_stabilization_hint),
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 12.sp,
                )
            }
        }
    }
}
