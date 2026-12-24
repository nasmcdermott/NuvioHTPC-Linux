package com.nuvio.app.features.player.desktop

import co.touchlab.kermit.Logger
import com.nuvio.app.features.home.components.HomeHeroTrailerGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.KeyboardFocusManager
import kotlin.concurrent.thread

/**
 * Tells the Home trailers whether Nuvio is the application in front ([HomeHeroTrailerGate.setAppForeground]).
 *
 * Asked of Windows rather than AWT: AWT's window focus moves to "lost" whenever keyboard focus goes into the
 * trailer's own WebView2 HUD or mpv window (non-AWT children), so clicking a trailer's mute button would read as
 * leaving the app. [NativePlayerBridge.isForegroundProcess] counts any window of this process as in front.
 *
 * fork:linux - the foreground is AWT's own window focus, not the bridge's X11 probe. On KWin Wayland (measured,
 * Dec 2026) that probe cannot work: KWin reparents XWayland clients, so the probe's walk up the active window's
 * tree ends on KWin's frame and reads as another application's even with Nuvio in front, while
 * `_NET_ACTIVE_WINDOW` never moves to a Wayland window at all (it froze on a 1x1 override-redirect helper through
 * both an X11 app and a Wayland app taking focus). AWT focus is instead exact here: every Nuvio toplevel that can
 * take keyboard focus is an AWT window — the player's WebKitGTK HUD is an override-redirect window, which the
 * window manager never gives keyboard focus to, and mpv draws into a child of the player's Canvas, which a window
 * manager cannot focus either. So AWT cannot lose the truth to a non-AWT child the way Windows' WebView2 does.
 * A native Wayland window in front takes X keyboard focus away from XWayland, and the tracker sees it.
 *
 * A poll still drives publication: one cheap read every [PollMillis] of the AWT-tracked state, so losing the
 * foreground needs two polls in a row and a focus flap between two of our own windows (a dialog opening) or a
 * quick alt-tab away and back never publishes.
 */
internal object DesktopForegroundWatcher {
    private const val PollMillis = 400L
    private val log = Logger.withTag("ForegroundWatcher")

    @Volatile
    private var started = false

    private val _inForeground = MutableStateFlow(true)
    /** True while any Nuvio window is the foreground process (immune to stale AWT focus on Windows). */
    val inForeground: StateFlow<Boolean> = _inForeground.asStateFlow()

    /**
     * Linux: whether one of this process's windows holds the keyboard, kept current by an event
     * ([KeyboardFocusManager] fires "activeWindow" on the EDT for every gain and loss, including
     * when a Wayland-native application takes focus away). Null where AWT is not the authority.
     */
    private var awtForeground: AwtForegroundFocus? = if (
        DesktopHostOs.current == DesktopHostOs.LINUX && !java.awt.GraphicsEnvironment.isHeadless()
    ) {
        AwtForegroundFocus()
    } else {
        null
    }

    private class AwtForegroundFocus {
        private val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager()

        @Volatile
        var active = manager.activeWindow != null
            private set

        init {
            manager.addPropertyChangeListener("activeWindow") { event ->
                active = event.newValue != null
            }
        }
    }

    /** The current answer where AWT is the authority (fork:linux), else null for callers with their own fallback. */
    fun awtForegroundOrNull(): Boolean? = awtForeground?.active

    fun start() {
        if (started) return
        started = true
        thread(isDaemon = true, name = "nuvio-foreground-watch", priority = Thread.MIN_PRIORITY) {
            val debounce = ForegroundDebounce(publish = { next ->
                _inForeground.value = next
                log.i { if (next) "Nuvio in front" else "another application in front" }
                HomeHeroTrailerGate.setAppForeground(next)
                DesktopIdleHeapTrim.onAppForegroundChanged(next)
            })
            while (true) {
                val inFront = try {
                    // fork:linux - AWT focus, sampled with the same two-poll debounce the Windows
                    // poll has always had; the bridge's X11 probe cannot tell on KWin Wayland.
                    awtForeground?.active ?: NativePlayerBridge.isForegroundProcess()
                } catch (_: UnsatisfiedLinkError) {
                    // An older bridge: leave the trailers as they were before this existed.
                    log.w { "player bridge has no isForegroundProcess; trailers ignore focus" }
                    HomeHeroTrailerGate.setAppForeground(true)
                    return@thread
                }
                debounce.sample(inFront)
                try {
                    Thread.sleep(PollMillis)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }
}

/**
 * The watcher's publication rule, kept pure for its test: losing the foreground needs two
 * samples in a row away (a focus flap between two of our own windows, or a quick alt-tab away
 * and back, is one sample at most); being in front publishes at once.
 */
internal class ForegroundDebounce(private val publish: (Boolean) -> Unit) {
    private var published = true
    private var awayPolls = 0

    fun sample(inFront: Boolean) {
        awayPolls = if (inFront) 0 else awayPolls + 1
        val next = inFront || awayPolls < 2
        if (next != published) {
            published = next
            publish(next)
        }
    }
}
