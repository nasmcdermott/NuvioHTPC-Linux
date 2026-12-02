package com.nuvio.app.features.watchprogress

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The point-of-truth saver (live 2026-12-01, Plasma Bigscreen consumer): the user played three
 * series and quit straight from the player — the persisted row aggregate still showed the oldest
 * stamps, because only HomeScreen's render-effects saved it, and a quit-from-player / deep-link
 * straight-to-playback session never renders Home. Every progress commit now recomputes and
 * persists the aggregate; removing that recompute-and-save (or breaking the nextUp carry-over)
 * fails these tests.
 */
class ContinueWatchingSnapshotRefresherTest {

    @Test
    fun `a progress commit persists the row aggregate without any home render`() = runBlocking {
        ContinueWatchingEnrichmentCache.clearAll()
        // Home's authoritative save as the session began: a nextUp seed and a stale in-progress
        // list (yesterday's stamps).
        ContinueWatchingEnrichmentCache.saveSnapshots(
            nextUp = listOf(
                CachedNextUpItem(
                    contentId = "tt1", contentType = "series", name = "Show",
                    videoId = "tt1:2:6", season = 2, episode = 6,
                    hasAired = true, lastWatched = 100L, sortTimestamp = 100L,
                ),
            ),
            inProgress = listOf(
                WatchProgressEntry(
                    contentType = "series", parentMetaId = "tt1", parentMetaType = "series",
                    videoId = "tt1:2:5", title = "Show", seasonNumber = 2, episodeNumber = 5,
                    lastPositionMs = 600_000L, durationMs = 3_367_000L, lastUpdatedEpochMs = 5L,
                ).toCachedInProgressItem(),
            ),
        )
        val versionBefore = ContinueWatchingEnrichmentCache.snapshotVersion.value

        // The user then plays two titles and quits straight from the player: the progress store
        // holds the truth (barely-started included — the D-Girl case), no Home render follows.
        val commits = listOf(
            WatchProgressEntry(
                contentType = "series", parentMetaId = "tt1", parentMetaType = "series",
                videoId = "tt1:2:5", title = "Show", seasonNumber = 2, episodeNumber = 5,
                episodeTitle = "D-Girl",
                lastPositionMs = 66_000L, durationMs = 3_367_000L, lastUpdatedEpochMs = 20L,
            ),
            WatchProgressEntry(
                contentType = "movie", parentMetaId = "tt2", parentMetaType = "movie",
                videoId = "tt2", title = "Film",
                lastPositionMs = 1_800_000L, durationMs = 7_200_000L, lastUpdatedEpochMs = 10L,
            ),
        )
        ContinueWatchingSnapshotRefresher.refreshFromProgressState(commits)

        val inProgress = ContinueWatchingEnrichmentCache.getInProgressSnapshot()
        // Row order, newest first, barely-started progress included (spec §5: the row aggregate
        // is mirrored, not re-filtered).
        assertEquals(listOf("tt1", "tt2"), inProgress.map { it.contentId })
        assertEquals(66_000L, inProgress.first().position)
        // The refresher carries nextUp forward untouched — seed resolution stays Home's job.
        assertEquals(1, ContinueWatchingEnrichmentCache.getNextUpSnapshot().size)
        // And the version bump is what republishes the feed without touching Home.
        assertTrue(ContinueWatchingEnrichmentCache.snapshotVersion.value > versionBefore)
    }

    @Test
    fun `an unchanged aggregate does not bump the version`() = runBlocking {
        ContinueWatchingEnrichmentCache.clearAll()
        val entries = listOf(
            WatchProgressEntry(
                contentType = "movie", parentMetaId = "tt2", parentMetaType = "movie",
                videoId = "tt2", title = "Film",
                lastPositionMs = 1_800_000L, durationMs = 7_200_000L, lastUpdatedEpochMs = 10L,
            ),
        )
        ContinueWatchingSnapshotRefresher.refreshFromProgressState(entries)
        val versionAfterFirst = ContinueWatchingEnrichmentCache.snapshotVersion.value
        ContinueWatchingSnapshotRefresher.refreshFromProgressState(entries)
        assertEquals(versionAfterFirst, ContinueWatchingEnrichmentCache.snapshotVersion.value)
    }
}
