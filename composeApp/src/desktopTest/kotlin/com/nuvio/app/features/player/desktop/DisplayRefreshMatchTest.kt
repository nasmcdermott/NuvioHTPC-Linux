package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.DesktopHdrMode
import com.nuvio.app.features.player.isDvTunnelCandidateOrActiveJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisplayRefreshMatchTest {
    private val film = 24000.0 / 1001.0
    private val tvRates = listOf(23, 24, 25, 29, 30, 50, 59, 60)

    @Test
    fun ntscListingsMeanTheFractionalRate() {
        assertEquals(film, effectiveRefreshHz(23), 1e-9)
        assertEquals(60000.0 / 1001.0, effectiveRefreshHz(59), 1e-9)
        assertEquals(120000.0 / 1001.0, effectiveRefreshHz(119), 1e-9)
        assertEquals(60.0, effectiveRefreshHz(60), 0.0)
        assertEquals(144.0, effectiveRefreshHz(144), 0.0)
    }

    @Test
    fun filmOnSixtyHertzMovesToTheExactFilmRate() {
        assertEquals(23, pickDisplayRefreshRate(film, 60, tvRates))
    }

    @Test
    fun filmUsesTwentyFourWhenNoFractionalRateIsListed() {
        assertEquals(24, pickDisplayRefreshRate(film, 60, listOf(24, 50, 60)))
    }

    @Test
    fun aDisplayThatAlreadyFitsIsLeftAlone() {
        assertNull(pickDisplayRefreshRate(film, 120, listOf(60, 120)))
        assertNull(pickDisplayRefreshRate(30.0, 60, listOf(30, 60)))
        assertNull(pickDisplayRefreshRate(film, 144, listOf(60, 144)))
    }

    @Test
    fun theHighestFittingRateWins() {
        assertEquals(120, pickDisplayRefreshRate(24.0, 60, listOf(24, 48, 60, 120)))
        assertEquals(50, pickDisplayRefreshRate(25.0, 60, tvRates))
    }

    @Test
    fun exactBeatsNear() {
        // 23.976 fits 119 (119.88) exactly and 120 only nearly.
        assertEquals(119, pickDisplayRefreshRate(film, 60, listOf(60, 119, 120)))
    }

    @Test
    fun nearlyFittingCurrentRateIsKeptWhenNothingExactExists() {
        assertNull(pickDisplayRefreshRate(film, 24, listOf(24, 60)))
    }

    @Test
    fun unknownOrOddFrameRatesLeaveTheDisplayAlone() {
        assertNull(pickDisplayRefreshRate(0.0, 60, tvRates))
        assertNull(pickDisplayRefreshRate(Double.NaN, 60, tvRates))
        assertNull(pickDisplayRefreshRate(1000.0, 60, tvRates))
        assertNull(pickDisplayRefreshRate(film, 60, listOf(60, 75)))
    }

    @Test
    fun nativeDvRatePicksMovieRateInsteadOf120Hz() {
        val oledRates = listOf(23, 24, 25, 29, 30, 50, 59, 60, 119, 120)
        assertEquals(23, pickDisplayRefreshRate(film, 120, oledRates, preferNativeDvRate = true))
        assertEquals(24, pickDisplayRefreshRate(24.0, 120, oledRates, preferNativeDvRate = true))
        assertEquals(25, pickDisplayRefreshRate(25.0, 120, oledRates, preferNativeDvRate = true))
        assertNull(pickDisplayRefreshRate(film, 23, oledRates, preferNativeDvRate = true))
    }

    @Test
    fun spedUpPlaybackNeverDropsTo23Hz() {
        val oledRates = listOf(23, 24, 25, 29, 30, 50, 59, 60, 119, 120)
        // 23.976 fps at 2.0x = 47.952 fps -> DV prefers 59 Hz (59.94 Hz), never 23 Hz.
        assertEquals(59, pickDisplayRefreshRate(film, 120, oledRates, preferNativeDvRate = true, playbackSpeed = 2.0))
        // 24.0 fps at 2.0x = 48.0 fps -> DV prefers 60 Hz, never 24 Hz.
        assertEquals(60, pickDisplayRefreshRate(24.0, 120, oledRates, preferNativeDvRate = true, playbackSpeed = 2.0))
        // Non-DV at 2.0x on 120 Hz stays on 120 Hz.
        assertNull(pickDisplayRefreshRate(film, 120, oledRates, preferNativeDvRate = false, playbackSpeed = 2.0))
        // Non-DV at 2.0x on 23 Hz moves up to 120 Hz.
        assertEquals(120, pickDisplayRefreshRate(film, 23, oledRates, preferNativeDvRate = false, playbackSpeed = 2.0))
    }

    @Test
    fun refreshMatchDefersToDvTunnelOnlyWhenDvWillOwnDisplay() {
        assertTrue(
            DisplayRefreshSwitcher.shouldDeferToDvTunnel(
                dvOutputEnabled = true,
                hdrMode = DesktopHdrMode.Auto,
                dvDisplaySupported = true,
                isDolbyVision = true,
            ),
        )
        assertTrue(
            DisplayRefreshSwitcher.shouldDeferToDvTunnel(
                dvOutputEnabled = true,
                hdrMode = DesktopHdrMode.AlwaysPassthrough,
                dvDisplaySupported = true,
                isDolbyVision = true,
            ),
        )
        // Always tone map to SDR bypasses TV-led DV -> refresh match should run normally.
        assertFalse(
            DisplayRefreshSwitcher.shouldDeferToDvTunnel(
                dvOutputEnabled = true,
                hdrMode = DesktopHdrMode.AlwaysTonemap,
                dvDisplaySupported = true,
                isDolbyVision = true,
            ),
        )
        // Secondary / DisplayPort monitor without DV support -> refresh match should run normally.
        assertFalse(
            DisplayRefreshSwitcher.shouldDeferToDvTunnel(
                dvOutputEnabled = true,
                hdrMode = DesktopHdrMode.Auto,
                dvDisplaySupported = false,
                isDolbyVision = true,
            ),
        )
        // Non-DV stream -> refresh match should run normally.
        assertFalse(
            DisplayRefreshSwitcher.shouldDeferToDvTunnel(
                dvOutputEnabled = true,
                hdrMode = DesktopHdrMode.Auto,
                dvDisplaySupported = true,
                isDolbyVision = false,
            ),
        )
    }

    @Test
    fun parsesDvTunnelCandidateAndActiveStatusJson() {
        assertTrue(isDvTunnelCandidateOrActiveJson("""{"supported":true,"active":true,"candidate":true}"""))
        assertTrue(isDvTunnelCandidateOrActiveJson("""{"supported":true,"active":false,"candidate":true}"""))
        assertFalse(isDvTunnelCandidateOrActiveJson("""{"supported":true,"active":false,"candidate":false}"""))
        assertFalse(isDvTunnelCandidateOrActiveJson(""))
    }
}
