package com.nuvio.app.features.home.components

import androidx.compose.ui.unit.Constraints
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The hero's genre line scales down to fit everything; below the floor the extra tags go first. */
class HeroGenreLineFitTest {
    // Horror, Drama, Mystery, [Dark Comedy, Folk Horror], 2019 July 3, 2h 28m
    private val widths = listOf(70, 60, 80, 110, 110, 120, 70)
    private val sep = 20

    @Test
    fun `everything fits unscaled`() {
        val fit = heroGenreLineFit(widths, sep, firstTag = 3, tagCount = 2, maxWidth = 2000)
        assertEquals(1f, fit.scale)
        assertEquals(2, fit.keptTags)
    }

    @Test
    fun `a long line scales with every tag kept`() {
        // full: 620 + 6 * 20 = 740
        val fit = heroGenreLineFit(widths, sep, firstTag = 3, tagCount = 2, maxWidth = 600)
        assertEquals(600f / 740f, fit.scale, 0.001f)
        assertEquals(2, fit.keptTags)
    }

    @Test
    fun `below the floor the tags drop last first at the floor size`() {
        // needed = 380/740 = 0.514 < floor; at the floor: all 740*0.6 = 444, one tag 610*0.6 = 366
        val fit = heroGenreLineFit(widths, sep, firstTag = 3, tagCount = 2, maxWidth = 380)
        assertEquals(GenreLineFitScaleFloor, fit.scale)
        assertEquals(1, fit.keptTags)
    }

    @Test
    fun `no tags, only scale`() {
        // full: 500 + one separator = 520
        val fit = heroGenreLineFit(listOf(200, 300), sep, firstTag = 2, tagCount = 0, maxWidth = 400)
        assertEquals(400f / 520f, fit.scale, 0.001f)
        assertEquals(0, fit.keptTags)
    }

    @Test
    fun `no genre parts, only scale`() {
        // An episode-only line (Continue Watching): firstTag = 0, tagCount = 0.
        val fit = heroGenreLineFit(listOf(120, 200), sep, firstTag = 0, tagCount = 0, maxWidth = 240)
        assertEquals(240f / 340f, fit.scale, 0.001f)
        assertEquals(0, fit.keptTags)
    }

    @Test
    fun `unconstrained space stays unscaled`() {
        val fit = heroGenreLineFit(widths, sep, firstTag = 3, tagCount = 2, maxWidth = Constraints.Infinity)
        assertEquals(1f, fit.scale)
        assertEquals(2, fit.keptTags)
    }

    @Test
    fun `the scale never dips below the floor`() {
        val fit = heroGenreLineFit(widths, sep, firstTag = 3, tagCount = 2, maxWidth = 50)
        assertTrue(abs(fit.scale - GenreLineFitScaleFloor) < 0.0001f)
    }
}
