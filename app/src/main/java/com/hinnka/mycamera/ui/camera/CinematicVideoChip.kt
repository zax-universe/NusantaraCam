package com.hinnka.mycamera.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.cinematic.CinematicBokehStyle
import com.hinnka.mycamera.cinematic.CinematicVideoController
import com.hinnka.mycamera.cinematic.CinematicVideoController.FocusMode
import com.hinnka.mycamera.cinematic.CinematicVideoController.Status
import com.hinnka.mycamera.ml.DepthModelDownloadState
import com.hinnka.mycamera.ml.HfModelSource
import com.hinnka.mycamera.ui.components.DepthModelDownloadDialog
import kotlin.math.roundToInt

/**
 * "Cinematic" pill of the video mode: toggles the bokeh, shows which depth source is active and, when the AI depth
 * model is not installed yet, offers to download it (the model is never bundled in the APK). The aperture itself is
 * adjusted with the existing virtual-aperture dial, which the screen shows while cinematic is on.
 */
@Composable
internal fun CinematicVideoChip(
    controller: CinematicVideoController,
    isRecording: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val enabled = controller.enabled
    val status = controller.status

    Column(modifier = modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(if (enabled) Color.White else Color.Black.copy(alpha = if (isRecording) 0.35f else 0.6f))
                .clickable(enabled = !isRecording && !controller.forcedOn) { controller.updateEnabled(!enabled) }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        when (status) {
                            Status.ACTIVE_AI, Status.ACTIVE_HARDWARE -> Color(0xFF4CD964)
                            Status.OFF -> Color.Gray
                            else -> Color(0xFFFFC107)
                        }
                    )
            )
            Text(
                text = stringResource(R.string.cinematic_video),
                color = if (enabled) Color.Black else Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (enabled) {
            val option = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.45f))
            val style = controller.bokehStyle
            Text(
                text = stringResource(
                    when (style) {
                        CinematicBokehStyle.ROUND -> R.string.cinematic_bokeh_round
                        CinematicBokehStyle.SWIRLY -> R.string.cinematic_bokeh_swirly
                        CinematicBokehStyle.ANAMORPHIC -> R.string.cinematic_bokeh_anamorphic
                        CinematicBokehStyle.POLYGON -> R.string.cinematic_bokeh_polygon
                    }
                ),
                color = Color.White,
                fontSize = 10.sp,
                modifier = option
                    .clickable {
                        val styles = CinematicBokehStyle.entries
                        controller.updateBokehStyle(styles[(style.ordinal + 1) % styles.size])
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
            // Cinematic capture mode offers two stabilizers; video mode picks from its stabilization menu.
            if (controller.forcedOn) {
                Text(
                    text = stringResource(
                        if (controller.gyroStabilizer) R.string.cinematic_stabilizer_gyro
                        else R.string.cinematic_stabilizer_visual
                    ),
                    color = Color.White,
                    fontSize = 10.sp,
                    modifier = option
                        .clickable(enabled = !isRecording) {
                            controller.updateGyroStabilizer(!controller.gyroStabilizer)
                        }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            val line: String? = when (status) {
                Status.NEEDS_MODEL -> stringResource(R.string.cinematic_video_needs_model)
                Status.DOWNLOADING -> {
                    val progress = (controller.modelState as? DepthModelDownloadState.Downloading)?.progress
                    if (progress != null) {
                        stringResource(R.string.cinematic_video_downloading_percent, (progress * 100f).roundToInt())
                    } else {
                        stringResource(R.string.cinematic_video_downloading)
                    }
                }
                Status.WARMING_UP -> stringResource(R.string.cinematic_video_warming_up)
                Status.ACTIVE_AI -> stringResource(R.string.cinematic_video_active_ai)
                Status.ACTIVE_HARDWARE -> stringResource(R.string.cinematic_video_active_hardware)
                Status.OFF -> null
            }
            if (line != null) {
                Text(
                    text = line,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 10.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(enabled = status == Status.NEEDS_MODEL) { controller.showModelDialog = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            if (status == Status.ACTIVE_AI || status == Status.ACTIVE_HARDWARE) {
                val tap = controller.focusMode == FocusMode.TAP
                Text(
                    text = stringResource(if (tap) R.string.cinematic_video_focus_locked else R.string.cinematic_video_focus_auto),
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 10.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(enabled = tap) { controller.autoFocus() }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }

    if (controller.showModelDialog) {
        var source by remember { mutableStateOf(HfModelSource.preferred(context)) }
        LaunchedEffect(controller.modelState) {
            if (controller.modelState is DepthModelDownloadState.Ready) controller.showModelDialog = false
        }
        DepthModelDownloadDialog(
            source = source,
            onSourceChange = { source = it },
            state = controller.modelState,
            onDownload = { controller.startModelDownload(source) },
            onDismiss = { controller.showModelDialog = false },
        )
    }
}
