package com.nuvio.app.features.home

import kotlin.test.Test
import kotlin.test.assertEquals

class HomeTvSelectTargetTest {
    private fun target(
        resumePromptOpen: Boolean = false,
        continueWatchingHeroFocused: Boolean = false,
        heroFocusable: Boolean = true,
        onHeroSection: Boolean = true,
    ) = homeTvSelectTarget(resumePromptOpen, continueWatchingHeroFocused, heroFocusable, onHeroSection)

    @Test
    fun resumePromptWinsOverEverything() {
        assertEquals(
            HomeTvSelectTarget.ResumePrompt,
            target(resumePromptOpen = true, continueWatchingHeroFocused = true),
        )
    }

    @Test
    fun continueWatchingHeroIsSelectedWhenItIsShowing() {
        // The regression: the CW hero is on screen, so Select must not fall through to a catalog item.
        assertEquals(HomeTvSelectTarget.ContinueWatchingHero, target(continueWatchingHeroFocused = true))
        assertEquals(
            HomeTvSelectTarget.ContinueWatchingHero,
            target(continueWatchingHeroFocused = true, heroFocusable = false, onHeroSection = false),
        )
        // 2026-12-08: at launch the hero section is still the focused section while the hero shows
        // the focused CW card (the keyboard Enter funnel used to open the catalog hero's pager item
        // there — a stale hero-catalog title — instead of the displayed card).
        assertEquals(
            HomeTvSelectTarget.ContinueWatchingHero,
            target(continueWatchingHeroFocused = true, heroFocusable = true, onHeroSection = true),
        )
    }

    @Test
    fun catalogHeroNeedsAFocusableHeroOnTheHeroSection() {
        assertEquals(HomeTvSelectTarget.CatalogHero, target())
        assertEquals(HomeTvSelectTarget.Row, target(heroFocusable = false))
        assertEquals(HomeTvSelectTarget.Row, target(onHeroSection = false))
    }
}
