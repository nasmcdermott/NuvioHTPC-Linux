package com.nuvio.app.features.player.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The foreground watcher's publication rule. Guards the fork:linux change that makes AWT focus
 * the foreground authority on Linux (the bridge's X11 probe cannot answer on KWin Wayland): the
 * two-sample debounce must still absorb a focus flap, and must still publish backgrounded the
 * moment two real samples agree — else pause-when-backgrounded never fires again.
 */
class ForegroundDebounceTest {

    @Test
    fun aSingleBackgroundedSampleIsAFlapAndDoesNotPublish() {
        val published = mutableListOf<Boolean>()
        val debounce = ForegroundDebounce(published::add)
        debounce.sample(false)
        debounce.sample(true)
        assertEquals(emptyList(), published)
    }

    @Test
    fun twoBackgroundedSamplesInARowPublishBackgroundedOnce() {
        val published = mutableListOf<Boolean>()
        val debounce = ForegroundDebounce(published::add)
        debounce.sample(false)
        debounce.sample(false)
        assertEquals(listOf(false), published)
        debounce.sample(false)
        assertEquals(listOf(false), published)
    }

    @Test
    fun returningToTheForegroundPublishesAtOnce() {
        val published = mutableListOf<Boolean>()
        val debounce = ForegroundDebounce(published::add)
        debounce.sample(false)
        debounce.sample(false)
        debounce.sample(true)
        assertEquals(listOf(false, true), published)
    }

    @Test
    fun anAwayFlapBetweenForegroundSamplesDoesNotResetAnythingVisible() {
        val published = mutableListOf<Boolean>()
        val debounce = ForegroundDebounce(published::add)
        debounce.sample(false)
        debounce.sample(true) // flap absorbed
        debounce.sample(false)
        debounce.sample(false)
        assertEquals(listOf(false), published)
    }
}
