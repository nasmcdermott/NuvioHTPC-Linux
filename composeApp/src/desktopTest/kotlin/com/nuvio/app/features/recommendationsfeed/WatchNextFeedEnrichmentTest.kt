package com.nuvio.app.features.recommendationsfeed

import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceLocal
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * The Watch-Next feed's enrichment cycle: the startup race (publish before addon manifests load)
 * must not stick on a lean document, and retry cycles must be bounded when metadata is genuinely
 * unavailable. Each test would fail on the old publisher, which published once per snapshot save,
 * skipped the fetch while manifests were not ready, and never republished in idle state.
 */
class WatchNextFeedEnrichmentTest {

    @Test
    fun `lean startup publish is enriched on the retry after manifests become ready`() = runBlocking {
        var manifestsReady = false
        var fetchCalls = 0
        val enrichment = WatchNextFeedEnrichment(
            cachedMetaFor = { _, _ -> WatchNextTitleMeta(logo = "cached-logo") },
            hasMetaManifestsFor = { _, _ -> manifestsReady },
            fetchMetaFor = { _, _ ->
                fetchCalls++
                WatchNextTitleMeta(
                    genres = listOf("Drama"),
                    releaseYear = 2020,
                    logo = "fetched-logo",
                    summary = "Fetched synopsis",
                )
            },
            fetchLogoFor = { _, _ -> "hero-logo" },
        )
        val entries = listOf(entry(parentMetaId = "tt1", parentType = "movie"))

        val first = buildWatchNextDocumentForCycle(entries, 1L, emptyList(), enrichment)
        assertNull(first.cards.single().summary)
        assertEquals("cached-logo", first.cards.single().artwork?.logo)
        assertEquals(0, fetchCalls)
        assertTrue(enrichment.hasPendingEnrichment, "manifests not ready must schedule a retry")

        manifestsReady = true
        val second = buildWatchNextDocumentForCycle(entries, 2L, emptyList(), enrichment)
        val card = second.cards.single()
        assertEquals("Fetched synopsis", card.summary)
        assertEquals(listOf("Drama"), card.genres)
        assertEquals(2020, card.releaseYear)
        assertEquals("fetched-logo", card.artwork?.logo)
        assertEquals(1, fetchCalls)
        assertFalse(enrichment.hasPendingEnrichment)
    }

    @Test
    fun `a logo-only warm cache record does not poison the later budgeted fetch`() = runBlocking {
        var manifestsReady = false
        var fetchCalls = 0
        val enrichment = WatchNextFeedEnrichment(
            cachedMetaFor = { _, _ -> WatchNextTitleMeta(logo = "cached-logo") },
            hasMetaManifestsFor = { _, _ -> manifestsReady },
            fetchMetaFor = { _, _ ->
                fetchCalls++
                WatchNextTitleMeta(
                    genres = listOf("Comedy"),
                    releaseYear = 2019,
                    logo = "fetched-logo",
                    summary = "A synopsis",
                )
            },
            fetchLogoFor = { _, _ -> null },
        )
        val entries = listOf(entry(parentMetaId = "tt2", parentType = "movie"))

        // Two lean publishes before the addons warm; neither may remember a terminal miss.
        repeat(2) {
            val lean = buildWatchNextDocumentForCycle(entries, 1L, emptyList(), enrichment)
            assertNull(lean.cards.single().summary)
            assertTrue(enrichment.hasPendingEnrichment)
        }
        assertEquals(0, fetchCalls)

        manifestsReady = true
        val enriched = buildWatchNextDocumentForCycle(entries, 2L, emptyList(), enrichment)
        assertEquals("A synopsis", enriched.cards.single().summary)
        assertEquals(listOf("Comedy"), enriched.cards.single().genres)
        assertEquals(1, fetchCalls)
    }

    @Test
    fun `idle retry cycles fill cards within the per-cycle fetch budget`() = runBlocking {
        var fetchCalls = 0
        val enrichment = WatchNextFeedEnrichment(
            cachedMetaFor = { _, _ -> null },
            hasMetaManifestsFor = { _, _ -> true },
            fetchMetaFor = { _, id ->
                fetchCalls++
                WatchNextTitleMeta(
                    genres = listOf("Drama"),
                    releaseYear = 2000,
                    logo = "logo-$id",
                    summary = "summary-$id",
                )
            },
            fetchLogoFor = { _, _ -> null },
        )
        val entries = (1..5).map { entry(parentMetaId = "tt$it", parentType = "movie") }

        val first = buildWatchNextDocumentForCycle(entries, 1L, emptyList(), enrichment)
        assertEquals(MetaFetchBudgetPerCycle, fetchCalls)
        assertEquals(3, first.cards.count { it.summary != null })
        assertTrue(enrichment.hasPendingEnrichment)

        val second = buildWatchNextDocumentForCycle(entries, 2L, emptyList(), enrichment)
        assertEquals(5, fetchCalls)
        assertEquals(5, second.cards.count { it.summary != null })
        assertFalse(enrichment.hasPendingEnrichment)

        // A later snapshot trigger finds everything cached: no more network fetches.
        buildWatchNextDocumentForCycle(entries, 3L, emptyList(), enrichment)
        assertEquals(5, fetchCalls)
    }

    @Test
    fun `network attempts per title are bounded when metadata is genuinely unavailable`() = runBlocking {
        var fetchCalls = 0
        val enrichment = WatchNextFeedEnrichment(
            cachedMetaFor = { _, _ -> null },
            hasMetaManifestsFor = { _, _ -> true },
            fetchMetaFor = { _, _ ->
                fetchCalls++
                null
            },
            fetchLogoFor = { _, _ -> null },
        )
        val entries = listOf(entry(parentMetaId = "tt9", parentType = "movie"))

        repeat(MetaFetchAttemptsPerTitle + 2) {
            val document = buildWatchNextDocumentForCycle(entries, 1L, emptyList(), enrichment)
            assertNull(document.cards.single().summary)
            assertTrue(enrichment.hasPendingEnrichment)
        }
        assertEquals(MetaFetchAttemptsPerTitle, fetchCalls)
    }

    @Test
    fun `retry delay grows and stays capped`() {
        val delays = (0..10).map(::watchNextRetryDelayMs)
        assertEquals(delays.sorted(), delays)
        assertTrue(delays.first() <= 1_000L)
        assertEquals(30_000L, delays.last())
        assertEquals(30_000L, watchNextRetryDelayMs(100))
    }

    private fun entry(
        parentMetaId: String,
        parentType: String,
    ) = WatchProgressEntry(
        contentType = parentType,
        parentMetaId = parentMetaId,
        parentMetaType = parentType,
        videoId = "$parentMetaId:video",
        title = "Title $parentMetaId",
        lastPositionMs = 120_000L,
        durationMs = 1_000_000L,
        lastUpdatedEpochMs = 1L,
        source = WatchProgressSourceLocal,
    )
}
