package com.nuvio.app.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import com.nuvio.app.core.perf.PerfTelemetry
import com.nuvio.app.core.perf.UiStallSampler
import com.nuvio.app.features.screensaver.DesktopScreensaver
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent

/** fork:linux - re-arms [UiStallSampler] during playback before its 1.5 s window runs out. */
private const val PLAYBACK_REARM_MS = 1_000L

/**
 * Feeds [UiStallSampler] (perf logging only): arms it on key presses, clicks and wheel ticks, and
 * keeps the frame clock running while it is armed so that a gap between frames is a stall rather
 * than an idle window. Renders every vsync for ~1.5 s after input, which is why it stays behind the
 * perf-logging switch.
 */
@Composable
internal fun UiStallProbe() {
    // Observe Compose snapshot state (FrameBenchMode.probesEnabled) so toggling Settings -> Advanced
    // -> Performance logging ON/OFF live attaches or detaches the AWT listener and watchdog immediately.
    if (!FrameBenchMode.probesEnabled && !PerfTelemetry.enabled) return
    if (!PerfTelemetry.enabled) return
    DisposableEffect(Unit) {
        UiFreezeWatchdog.start()
        val listener = AWTEventListener { event ->
            val reason = when (event.id) {
                KeyEvent.KEY_PRESSED -> "key"
                MouseEvent.MOUSE_PRESSED -> "click"
                MouseEvent.MOUSE_WHEEL -> "wheel"
                else -> null
            }
            // mpv presents the video itself; forcing Compose frames under it would only cost GPU.
            if (reason != null && !DesktopScreensaver.playerActive) UiStallSampler.arm(reason)
        }
        Toolkit.getDefaultToolkit().addAWTEventListener(
            listener,
            AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK,
        )
        onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
    }
    // fork:linux - while a video plays, keep the sampler armed too. Input arming stays off under the
    // player (see above), but that left playback-only stalls unexplained: a Linux report
    // (2026-12-07) had the UI thread at 67% with ~620ms gaps every second during torrent playback
    // only, and a GraalVM native image has no jstack. Perf logging is opt-in, and the forced frames
    // are what Performance logging's FrameCadenceTelemetry already draws under the player.
    LaunchedEffect(Unit) {
        while (true) {
            if (DesktopScreensaver.playerActive) UiStallSampler.arm("playback")
            delay(PLAYBACK_REARM_MS)
        }
    }
    LaunchedEffect(Unit) {
        UiStallSampler.armedUntil.collectLatest { until ->
            while (System.currentTimeMillis() < until) {
                withFrameNanos { UiStallSampler.markFrame() }
            }
            // One more beat so the sampler sees the last frame and closes the gap it was in.
            delay(50)
        }
    }
}
