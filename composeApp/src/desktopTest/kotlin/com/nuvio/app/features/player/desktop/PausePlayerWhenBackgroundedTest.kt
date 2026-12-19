package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.pausePlayerIfBackgrounded
import kotlin.test.Test
import kotlin.test.assertEquals

class PausePlayerWhenBackgroundedTest {
    @Test
    fun `background transition pauses requested playback before first playing snapshot`() {
        var pauseCalls = 0

        pausePlayerIfBackgrounded(
            enabled = true,
            appForeground = false,
            shouldPlay = true,
            isPlaying = false,
        ) { pauseCalls++ }

        assertEquals(1, pauseCalls)
    }

    @Test
    fun `disabled setting foreground app and already paused playback do not pause`() {
        var pauseCalls = 0

        pausePlayerIfBackgrounded(true, true, true, true) { pauseCalls++ }
        pausePlayerIfBackgrounded(false, false, true, true) { pauseCalls++ }
        pausePlayerIfBackgrounded(true, false, false, false) { pauseCalls++ }

        assertEquals(0, pauseCalls)
    }
}
