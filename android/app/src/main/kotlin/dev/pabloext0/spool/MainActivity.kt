package dev.pabloext0.spool

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pabloext0.spool.ui.SpoolNavHost
import dev.pabloext0.spool.ui.SpoolViewModel
import dev.pabloext0.spool.ui.theme.CinemaSheetTheme

class MainActivity : ComponentActivity() {
    private val viewModel: SpoolViewModel by viewModels()
    private var isInPipMode by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            CinemaSheetTheme {
                SpoolNavHost(
                    actions = viewModel,
                    isInPipMode = isInPipMode,
                    onEnterPip = ::enterVideoPip,
                )
            }
        }
    }

    fun enterVideoPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val playback = viewModel.uiState.value.playback
        if (playback.video == null) return

        val rawW = if (playback.videoWidth > 0) playback.videoWidth else (playback.video.width ?: 16)
        val rawH = if (playback.videoHeight > 0) playback.videoHeight else (playback.video.height ?: 9)
        val ratio = if (rawW > 0 && rawH > 0) {
            val f = rawW.toFloat() / rawH.toFloat()
            when {
                f < 0.42f -> Rational(42, 100)
                f > 2.38f -> Rational(238, 100)
                else -> Rational(rawW, rawH)
            }
        } else {
            Rational(16, 9)
        }

        val params = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .build()
        runCatching { enterPictureInPictureMode(params) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val playback = viewModel.uiState.value.playback
        if (playback.video != null && playback.isPlaying) {
            enterVideoPip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
        if (!isInPictureInPictureMode && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED) {
            viewModel.pausePlayback()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        viewModel.recordUserActivity()
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            viewModel.onAppBackgrounded()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && !isChangingConfigurations) {
            viewModel.lockApp()
        }
    }
}
