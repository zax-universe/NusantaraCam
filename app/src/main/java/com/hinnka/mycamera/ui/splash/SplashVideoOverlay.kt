package com.hinnka.mycamera.ui.splash

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import android.widget.VideoView
import com.hinnka.mycamera.R
import kotlinx.coroutines.delay

/**
 * Launch animation overlay: plays the bundled NSC splash video fullscreen.
 * Dismissed by tap, video completion, or a hard timeout, whichever first.
 * The camera pipeline initializes underneath; this never blocks it.
 */
@Composable
fun SplashVideoOverlay(onDone: () -> Unit) {
    val context = LocalContext.current
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoURI("android.resource://${ctx.packageName}/${R.raw.nsc_splash}".toUri())
                    setOnCompletionListener { onDone() }
                    setOnClickListener { onDone() }
                    setMediaController(null)
                    start()
                }
            },
            update = { view -> view.contentScaleNow() }
        )
    }
    LaunchedEffect(Unit) {
        delay(4_000L)
        onDone()
    }
}
