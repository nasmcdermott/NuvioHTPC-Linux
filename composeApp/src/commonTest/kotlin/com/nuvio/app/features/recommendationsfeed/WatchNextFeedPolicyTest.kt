package com.nuvio.app.features.recommendationsfeed

import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceLocal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * The feed's content policy, mutation-verified per the repo rule: each test names the rule it
 * guards, and removing that rule from WatchNextFeedPolicy.kt fails it.
 */
class WatchNextFeedPolicyTest {

    @Test
    fun `barely-started progress stays a card - the row aggregate is mirrored, not re-filtered`() = kotlinx.coroutines.runBlocking {
        // spec §5 (2026-12-02): the producer MAY keep a minimum-engagement floor, but the
        // reference default mirrors its own continue row, which keeps barely-started progress.
        // Live: a 66-second episode (1.97% of 3367s) sat in Nuvio's row while the feed had no
        // card for the series — the old 120s/2% floor dropped it by a hair and shifted every
        // card below it.
        val cards = listOf(
            entry(
                videoId = "d-girl", lastPositionMs = 66_000L, durationMs = 3_367_000L,
                lastUpdatedEpochMs = 20L,
            ),
            entry(videoId = "no-position", lastPositionMs = 0L, progressPercent = 1.9f, lastUpdatedEpochMs = 10L),
            entry(videoId = "under-two-minutes", lastPositionMs = 119_999L, progressPercent = null, lastUpdatedEpochMs = 5L),
        ).toWatchNextCards()
        assertEquals(
            listOf("nuvio:d-girl", "nuvio:no-position", "nuvio:under-two-minutes"),
            cards.map { it.id },
        )
    }

    @Test
    fun `completed items leave the row`() = kotlinx.coroutines.runBlocking {
        val cards = listOf(
            entry(videoId = "v1", lastPositionMs = 900_000L, durationMs = 1_000_000L), // 90%
            entry(videoId = "v2", lastPositionMs = 500_000L, durationMs = 1_000_000L),
        ).toWatchNextCards()
        assertEquals(listOf("nuvio:v2"), cards.map { it.id })
    }

    @Test
    fun `cards mirror the row aggregate one to one - same entries, same order`() = kotlinx.coroutines.runBlocking {
        // spec §5 (2026-12-02): the row's machinery already collapsed per series and ordered the
        // aggregate; the producer re-collapsing (keeping the max) re-decided what the row shows —
        // live: a finished series' older still-incomplete episode stood in for its next-up seed.
        // The policy now passes the aggregate through unchanged.
        val cards = listOf(
            entry(
                videoId = "s1:e3", parentMetaId = "tt1", seasonNumber = 1, episodeNumber = 3,
                lastUpdatedEpochMs = 100L,
            ),
            entry(
                videoId = "s1:e5", parentMetaId = "tt1", seasonNumber = 1, episodeNumber = 5,
                lastUpdatedEpochMs = 200L,
            ),
            entry(
                videoId = "s2:e1", parentMetaId = "tt2", seasonNumber = 2, episodeNumber = 1,
                lastUpdatedEpochMs = 150L,
            ),
        ).toWatchNextCards()
        assertEquals(listOf("nuvio:tt1:S01E03", "nuvio:tt1:S01E05", "nuvio:tt2:S02E01"), cards.map { it.id })
    }

    @Test
    fun `row order is preserved as given`() = kotlinx.coroutines.runBlocking {
        val cards = listOf(
            entry(videoId = "a", lastUpdatedEpochMs = 100L),
            entry(videoId = "b", lastUpdatedEpochMs = 300L),
            entry(videoId = "c", lastUpdatedEpochMs = 200L),
        ).toWatchNextCards()
        assertEquals(listOf("nuvio:a", "nuvio:b", "nuvio:c"), cards.map { it.id })
    }

    @Test
    fun `live events and non-title types are never cards`() = kotlinx.coroutines.runBlocking {
        val cards = listOf(
            entry(videoId = "live", parentMetaId = "live-1", parentType = "sport"),
            entry(videoId = "iptv", parentMetaId = "ch-1", parentType = "livetv"),
        ).toWatchNextCards()
        assertTrue(cards.isEmpty())
    }

    @Test
    fun `episode cards carry the series linkage and both id families`() = kotlinx.coroutines.runBlocking {
        val card = listOf(
            entry(
                videoId = "v", parentMetaId = "tt0944947", parentType = "series",
                seasonNumber = 2, episodeNumber = 5,
                lastUpdatedEpochMs = 5L,
            ),
        ).toWatchNextCards().single()

        assertEquals("episode", card.type)
        assertEquals("continue", card.kind)
        assertEquals("tt0944947", card.series?.id)
        assertEquals(2, card.episode?.season)
        assertEquals(5, card.episode?.number)
        assertEquals("tt0944947", card.ids?.imdb)
        assertTrue(card.deepLink.startsWith("nuvio://play?type=series&id=tt0944947&video=v"))
    }

    @Test
    fun `non-imdb ids are simply omitted rather than guessed`() = kotlinx.coroutines.runBlocking {
        val card = listOf(entry(videoId = "v", parentMetaId = "tmdb-188927", parentType = "movie"))
            .toWatchNextCards().single()
        assertNull(card.ids)
    }

    @Test
    fun `document encodes as spec-v1 json and reads back`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = listOf(
                entry(
                    videoId = "v", parentMetaId = "tt0944947", parentType = "series",
                    seasonNumber = 2, episodeNumber = 5, episodeTitle = "The Red Dragon and the Gold",
                    lastUpdatedEpochMs = 5L,
                ),
            ),
            updatedAtMs = 42L,
        )
        val encoded = WatchNextFeedJson.encodeToString(document)
        assertTrue("\"spec\":\"watch-next\"" in encoded)
        assertTrue("\"version\":1" in encoded)
        assertTrue("\"updatedAtMs\":42" in encoded)
        assertTrue("\"deepLink\":\"nuvio://play?" in encoded)
        assertTrue("\"expiresAtMs\"" !in encoded) // absent optionals stay absent (spec §3)

        val decoded = WatchNextFeedJson.decodeFromString<WatchNextFeedDocument>(encoded)
        assertEquals(document, decoded)
    }

    @Test
    fun `enrichment labels movie cards with genres and release year`() = kotlinx.coroutines.runBlocking {
        val card = listOf(entry(videoId = "v", parentMetaId = "tt0111166", parentType = "movie"))
            .toWatchNextCards { _, _ -> WatchNextTitleMeta(genres = listOf("Drama", "Romance", "Crime"), releaseYear = 1994) }
            .single()
        assertEquals(listOf("Drama", "Romance", "Crime"), card.genres)
        assertEquals(1994, card.releaseYear)
    }

    @Test
    fun `enrichment caps genres at the row's label budget`() = kotlinx.coroutines.runBlocking {
        val card = listOf(entry(videoId = "v", parentMetaId = "tt0111166", parentType = "movie"))
            .toWatchNextCards { _, _ -> WatchNextTitleMeta(genres = List(6) { "Genre $it" }, releaseYear = 1994) }
            .single()
        assertEquals(WatchNextFeedGenreCap, card.genres?.size)
    }

    @Test
    fun `episode cards are not labelled - their label is the season and episode`() = kotlinx.coroutines.runBlocking {
        // The series-logo lookup (spec §3, 2026-12-01) consults the enrichment for the SERIES the
        // episode belongs to — the same cached/budgeted lookup the series' own card uses — but
        // only the logo may reach the card: genres/year/summary would break the S/E subtitle.
        var lookedUpKeys = mutableListOf<String>()
        val card = listOf(
            entry(
                videoId = "v", parentMetaId = "tt0944947", parentType = "series",
                seasonNumber = 2, episodeNumber = 5,
            ),
        ).toWatchNextCards { type, id ->
            lookedUpKeys.add("$type:$id")
            WatchNextTitleMeta(genres = listOf("Drama"), logo = "series-logo")
        }.single()
        assertEquals(listOf("series:tt0944947"), lookedUpKeys)
        assertEquals("series-logo", card.artwork?.logo)
        assertNull(card.genres)
        assertNull(card.releaseYear)
        assertNull(card.summary)
    }

    @Test
    fun `absent enrichment leaves the fields absent, not null`() = kotlinx.coroutines.runBlocking {
        val encoded = WatchNextFeedJson.encodeToString(
            buildWatchNextDocument(
                entries = listOf(entry(videoId = "v", parentMetaId = "tt0111166", parentType = "movie")),
                updatedAtMs = 1L,
                metaFor = { _, _ -> null },
            ),
        )
        assertTrue("\"genres\"" !in encoded)
        assertTrue("\"releaseYear\"" !in encoded)
    }

    @Test
    fun `next cards carry the cached hero logo and summary`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt0111166", contentType = "movie", name = "The Shawshank Redemption",
                    videoId = "tt0111166",
                    poster = "poster-url", backdrop = "backdrop-url",
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
            nextMetaFor = { _, _ -> WatchNextTitleMeta(logo = "cached-logo", summary = "cached summary") },
        )
        val card = document.cards.single()
        // spec §3 artwork.logo and summary (amended 2026-12-01): the consumer's hero shows the
        // wordmark and synopsis the way the reference producer's own hero does; blanking either
        // breaks the row's hero display.
        assertEquals("cached-logo", card.artwork?.logo)
        assertEquals("poster-url", card.artwork?.poster)
        assertEquals("backdrop-url", card.artwork?.background)
        assertEquals("cached summary", card.summary)
    }

    @Test
    fun `episode next cards carry the episode synopsis`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-s29e07", season = 29, episode = 7, episodeTitle = "City Endings",
                    pauseDescription = "City Endings episode synopsis",
                    logo = "snapshot-logo",
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
            nextMetaFor = { _, _ -> WatchNextTitleMeta(summary = "Series synopsis") },
        )
        val card = document.cards.single()
        assertEquals("snapshot-logo", card.artwork?.logo)
        assertEquals("City Endings episode synopsis", card.summary)
    }

    @Test
    fun `episode next cards fall back to the series synopsis when the episode has none`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-s29e07", season = 29, episode = 7, episodeTitle = "City Endings",
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
            nextMetaFor = { _, _ -> WatchNextTitleMeta(summary = "Series synopsis") },
        )
        assertEquals("Series synopsis", document.cards.single().summary)
    }

    @Test
    fun `next cards carry next-up linkage and an unstarted-episode play deep link`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-s29e07", season = 29, episode = 7, episodeTitle = "City Endings",
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
        )
        val card = document.cards.single()
        assertEquals("next", card.kind)
        assertEquals("episode", card.type)
        assertEquals("tt1375666", card.series?.id)
        assertEquals(29, card.episode?.season)
        // The link names the exact unstarted episode: coordinates in the URL mean the player
        // starts it directly instead of degrading to the title page (spec §7, 2026-11-30).
        assertEquals(
            "nuvio://play?type=series&id=tt1375666&video=sp-s29e07&season=29&episode=7&title=City%20Endings",
            card.deepLink,
        )
        assertEquals("nuvio:tt1375666:S29E07", card.id)
    }

    @Test
    fun `next cards without episode coordinates keep the meta deep link`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-season-30",
                    hasAired = true, isReleaseAlert = true, isNewSeasonRelease = true,
                    lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
        )
        val card = document.cards.single()
        assertEquals("new", card.kind)
        assertEquals("series", card.type)
        assertEquals("nuvio://meta?type=series&id=tt1375666", card.deepLink)
    }

    @Test
    fun `movie next cards deep link straight to playback`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt0111166", contentType = "movie", name = "The Shawshank Redemption",
                    videoId = "tt0111166", hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
        )
        val card = document.cards.single()
        assertEquals("next", card.kind)
        assertEquals("movie", card.type)
        assertEquals("nuvio://play?type=movie&id=tt0111166&video=tt0111166&title=The%20Shawshank%20Redemption", card.deepLink)
    }

    @Test
    fun `unaired next-up items are not cards and release alerts publish as new`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1", contentType = "series", name = "A",
                    videoId = "a2", season = 2, episode = 1,
                    hasAired = false, lastWatched = 3L, sortTimestamp = 3L,
                ),
                CachedNextUpItem(
                    contentId = "tt2", contentType = "series", name = "B",
                    videoId = "b5", season = 1, episode = 5,
                    hasAired = true, isReleaseAlert = true, lastWatched = 2L, sortTimestamp = 2L,
                ),
            ),
        )
        assertEquals(listOf("new"), document.cards.map { it.kind })
    }

    @Test
    fun `next cards sit beside continue cards without displacing them`() = kotlinx.coroutines.runBlocking {
        val document = buildWatchNextDocument(
            entries = listOf(entry(videoId = "v1", parentMetaId = "tt1375666", parentType = "series", seasonNumber = 29, episodeNumber = 6)),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-s29e07", season = 29, episode = 7,
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
        )
        // Same series, both kinds — one card per series PER KIND (spec §5, amended).
        assertEquals(listOf("next", "continue"), document.cards.map { it.kind })
        assertEquals(listOf("S29E07", "S29E06"), document.cards.map { it.id.takeLast(6) })
    }

    @Test
    fun `card cap keeps the head of the row aggregate`() = kotlinx.coroutines.runBlocking {
        // The aggregate arrives row-ordered (newest first); the cap truncates the tail, keeping
        // the row's head — it no longer re-sorts (spec §5, 2026-12-02).
        val entries = (1..30).map { index ->
            entry(videoId = "m$index", parentMetaId = "tt$index", lastUpdatedEpochMs = index.toLong())
        }
        val cards = entries.toWatchNextCards()
        assertEquals(WatchNextFeedCardCap, cards.size)
        assertEquals("nuvio:tt1", cards.first().id)
        assertEquals("nuvio:tt20", cards.last().id)
    }

    private fun entry(
        videoId: String,
        parentMetaId: String = videoId.substringBefore(':'),
        parentType: String = if (parentMetaId.startsWith("tt") && videoId.contains(':')) "series" else "movie",
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        episodeTitle: String? = null,
        lastUpdatedEpochMs: Long = 1L,
        lastPositionMs: Long = 300_000L,
        durationMs: Long = 1_000_000L,
        isCompleted: Boolean = false,
        progressPercent: Float? = null,
        source: String = WatchProgressSourceLocal,
        logo: String? = null,
        pauseDescription: String? = null,
    ): WatchProgressEntry = WatchProgressEntry(
        logo = logo,
        contentType = parentType,
        parentMetaId = parentMetaId,
        parentMetaType = parentType,
        videoId = videoId,
        title = if (parentType == "series") "Show" else "Movie",
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        episodeTitle = episodeTitle,
        pauseDescription = pauseDescription,
        lastPositionMs = lastPositionMs,
        durationMs = durationMs,
        lastUpdatedEpochMs = lastUpdatedEpochMs,
        isCompleted = isCompleted,
        progressPercent = progressPercent,
        source = source,
    )

    @Test
    fun `continue cards carry the entry logo, and title enrichment fills a missing one`() = kotlinx.coroutines.runBlocking {
        val entryLogo = listOf(entry(videoId = "movie-1", logo = "entry-logo-url")).toWatchNextCards().single()
        // spec §3 artwork.logo (amended 2026-12-01): a hero shows the wordmark; dropping it from
        // the entry or refusing the enrichment fallback breaks the consumer's hero display.
        assertEquals("entry-logo-url", entryLogo.artwork?.logo)
        val enriched = listOf(entry(videoId = "movie-2")).toWatchNextCards(
            metaFor = { _, _ ->
                WatchNextTitleMeta(genres = listOf("Drama"), logo = "enriched-logo-url", summary = "enriched summary")
            },
        ).single()
        assertEquals("enriched-logo-url", enriched.artwork?.logo)
        assertEquals("enriched summary", enriched.summary)
    }

    @Test
    fun `episode cards carry the series logo and fall back to series summary without episode text`() = kotlinx.coroutines.runBlocking {
        val card = listOf(
            entry(
                videoId = "tt1520181:2:5",
                parentMetaId = "tt1520181",
                parentType = "series",
                seasonNumber = 2,
                episodeNumber = 5,
                episodeTitle = "The Red Dragon and the Gold",
            ),
        ).toWatchNextCards(
            metaFor = { _, _ ->
                WatchNextTitleMeta(genres = listOf("Drama"), releaseYear = 2022, logo = "series-logo", summary = "series summary")
            },
        ).single()
        // spec §3 artwork.logo (2026-12-01): an episode card's logo is the series' title treatment.
        assertEquals("series-logo", card.artwork?.logo)
        assertNull(card.genres)
        assertNull(card.releaseYear)
        assertEquals("series summary", card.summary)
    }

    @Test
    fun `episode cards carry the episode synopsis instead of the series overview`() = kotlinx.coroutines.runBlocking {
        val card = listOf(
            entry(
                videoId = "tt1520181:2:5",
                parentMetaId = "tt1520181",
                parentType = "series",
                seasonNumber = 2,
                episodeNumber = 5,
                episodeTitle = "The Red Dragon and the Gold",
                pauseDescription = "Episode-specific synopsis",
            ),
        ).toWatchNextCards(
            metaFor = { _, _ ->
                WatchNextTitleMeta(genres = listOf("Drama"), releaseYear = 2022, logo = "series-logo", summary = "series summary")
            },
        ).single()
        assertEquals("series-logo", card.artwork?.logo)
        assertNull(card.genres)
        assertNull(card.releaseYear)
        assertEquals("Episode-specific synopsis", card.summary)
    }

    @Test
    fun `next episode cards carry the series logo from the free reader`() = kotlinx.coroutines.runBlocking {
        val card = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1375666", contentType = "series", name = "South Park",
                    videoId = "sp-s29e07", season = 29, episode = 7, episodeTitle = "City Endings",
                    pauseDescription = "Episode synopsis",
                    hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
            nextMetaFor = { type, id ->
                if (type == "series" && id == "tt1375666") WatchNextTitleMeta(logo = "series-logo") else null
            },
        ).cards.single()
        assertEquals("series-logo", card.artwork?.logo)
        assertEquals("Episode synopsis", card.summary)
    }

    @Test
    fun `next cards order by the snapshot's sort timestamp, not the seed's watched-at stamp`() = kotlinx.coroutines.runBlocking {
        // spec §3: lastEngagementAtMs is "when the user last engaged" and consumers sort rows by
        // it. Nuvio's own next-up row orders by the snapshot's sortTimestamp; lastWatched is the
        // seed episode's watched-at stamp — a sync event stamps several series at once, so rows
        // sorted by it diverge from the app's own order (live 2026-12-01). The differing stamps
        // make the mutation (falling back to lastWatched) fail the assertion.
        val card = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt0111166", contentType = "movie", name = "Shawshank",
                    videoId = "tt0111166", hasAired = true, lastWatched = 111L, sortTimestamp = 222L,
                ),
            ),
        ).cards.single()
        assertEquals(222L, card.lastEngagementAtMs)
    }

    @Test
    fun `every card names its producer with a resolvable provider icon`() = kotlinx.coroutines.runBlocking {
        val continueCard = listOf(entry(videoId = "movie-1")).toWatchNextCards().single()
        // spec §3 provider.icon (2026-12-01): the badge resolves from the icon, not from guessing
        // the name — which is blank when the stream carried no addon hint (live feed showed
        // provider:{} on such cards and the badge had nothing to draw).
        assertEquals(WatchNextFeedProviderIcon, continueCard.provider?.icon)
        val nextCard = buildWatchNextDocument(
            entries = emptyList(),
            updatedAtMs = 1L,
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt0111166", contentType = "movie", name = "Shawshank",
                    videoId = "tt0111166", hasAired = true, lastWatched = 50L, sortTimestamp = 50L,
                ),
            ),
        ).cards.single()
        assertEquals(WatchNextFeedProviderIcon, nextCard.provider?.icon)
    }
}
