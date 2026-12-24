package com.nuvio.app.features.player

import com.nuvio.app.core.ui.DesktopArtworkCaches
import com.nuvio.app.features.player.desktop.DesktopHostOs
import com.nuvio.app.features.player.desktop.LinuxPlaybackInhibition
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.IntSize
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.collectLatest
import com.nuvio.app.features.player.desktop.DesktopForegroundWatcher
import com.nuvio.app.features.player.desktop.DesktopIdleHeapTrim
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import com.nuvio.app.features.player.desktop.setDesktopPictureInPicture
import com.nuvio.app.features.player.desktop.desktopPictureInPictureState
import kotlinx.coroutines.flow.collect

@Composable
actual fun LockPlayerToLandscape() = Unit

@Composable
actual fun EnterImmersivePlayerMode(keepScreenAwake: Boolean) {
    if (DesktopHostOs.current == DesktopHostOs.LINUX) {
        LinuxPlaybackInhibition(keepScreenAwake)
    }
    // Main-player lifecycle only: hero trailers must keep the browsing cache warm. A brief open
    // and back cancels the delay; pause/resume and screen-awake changes do not restart it.
    LaunchedEffect(Unit) {
        delay(5_000)
        val session = DesktopArtworkCaches.beginPlayback()
        try {
            // Defer the ~150 ms STW full GC until after the first frame renders (capped at 15 s)
            // so opening/seeking a high-bitrate stream never eats a stop-the-world pause mid-open.
            withTimeoutOrNull(15_000L) {
                DesktopIdleHeapTrim.playbackFirstFrameRendered.first { it }
            }
            delay(1_500L)
            DesktopIdleHeapTrim.onPlaybackStarted()
            awaitCancellation()
        } finally {
            DesktopArtworkCaches.endPlayback(session)
        }
    }
    // Keep the display awake while a video plays or is buffering to play; paused, the PC may
    // sleep as usual. Nuvio's own screensaver reads the input idle clock, which this leaves alone.
    LaunchedEffect(keepScreenAwake) {
        setDisplaySleepInhibited(keepScreenAwake)
    }
    DisposableEffect(Unit) {
        onDispose { setDisplaySleepInhibited(false) }
    }
}

private fun setDisplaySleepInhibited(inhibited: Boolean) {
    runCatching { NativePlayerBridge.setWindowsDisplaySleepInhibited(inhibited) }
        .onFailure { PlayerKeepAwakeLog.w(it) { "keep-awake ${if (inhibited) "on" else "off"} failed" } }
}

private val PlayerKeepAwakeLog = Logger.withTag("PlayerKeepAwake")

internal fun pausePlayerIfBackgrounded(
    enabled: Boolean,
    appForeground: Boolean,
    shouldPlay: Boolean,
    isPlaying: Boolean,
    onPause: () -> Unit,
) {
    if (enabled && !appForeground && (shouldPlay || isPlaying)) onPause()
}

/** How long the backgrounded observation must hold before it pauses playback. */
internal const val BackgroundedPauseHoldMs = 2_500L

@Composable
actual fun PausePlayerWhenBackgrounded(
    enabled: Boolean,
    shouldPlay: Boolean,
    isPlaying: Boolean,
    onPause: () -> Unit,
) {
    val latestOnPause = rememberUpdatedState(onPause)
    LaunchedEffect(enabled, shouldPlay, isPlaying) {
        DesktopForegroundWatcher.inForeground.collectLatest { appForeground ->
            var paused = false
            pausePlayerIfBackgrounded(enabled, appForeground, shouldPlay, isPlaying) {
                paused = true
            }
            if (!paused) return@collectLatest
            // A brief flap — KWin sometimes exposes a propertyless active window — must not kill
            // playback the moment it starts. Require the backgrounded state to hold; any
            // foreground emission meanwhile cancels this wait and restarts the collection.
            delay(BackgroundedPauseHoldMs)
            latestOnPause.value()
        }
    }
}

@Composable
actual fun ManagePlayerPictureInPicture(
    isActive: Boolean,
    onActiveChange: (Boolean) -> Unit,
    isPlaying: Boolean,
    playerSize: IntSize,
) {
    DisposableEffect(isActive) {
        setDesktopPictureInPicture(isActive)
        onDispose {
            if (isActive) setDesktopPictureInPicture(false)
        }
    }
    val platformActive = desktopPictureInPictureState.value
    LaunchedEffect(platformActive) {
        if (platformActive != isActive) onActiveChange(platformActive)
    }
}

@Composable
actual fun rememberPlayerGestureController(): PlayerGestureController? = null
