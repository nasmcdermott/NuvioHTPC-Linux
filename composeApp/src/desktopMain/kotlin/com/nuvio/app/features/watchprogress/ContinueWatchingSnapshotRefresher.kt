package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.tracking.ContinueWatchingSource
import com.nuvio.app.features.tracking.ContinueWatchingSourceRepository
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktConnectionMode
import com.nuvio.app.features.trakt.TraktSettingsRepository
import kotlinx.coroutines.runBlocking

/**
 * Persists the continue row's aggregate at the point of truth — every progress commit — instead
 * of only when Home renders. HomeScreen's row-effects save stays the authority whenever it runs
 * (it resolves nextUp seeds: meta lookups, artwork merge, dismissed keys); this refresher only
 * replaces the in-progress list and carries the persisted nextUp forward unchanged, so a seed
 * survives until Home next renders.
 *
 * Why it exists (live 2026-12-01, Plasma Bigscreen consumer): the user played three series and
 * quit straight from the player — the persisted aggregate still showed the oldest stamps,
 * because nothing had re-saved since the last Home render; a relaunch that landed on a changed
 * aggregate also failed to publish. Progress commits happen inside the player, so recompute +
 * persist + version bump there covers quit-from-player, deep-link straight-to-playback (a Home
 * row may never render at all — the Bigscreen launch path) and crashes. The feed publisher
 * collects the cache's snapshotVersion, so a commit republishes without touching Home.
 *
 * The filters mirror HomeScreen's `effectiveWatchProgressEntries` (trakt dropped shows + day
 * window) so the persisted in-progress list matches what the row renders.
 */
internal object ContinueWatchingSnapshotRefresher {

    // HomeContinueWatchingMaxRecentProgressItems — the row's own aggregate limit.
    private const val RowAggregateLimit = 300

    /** Recomputes the row's in-progress aggregate from a progress-state emission and persists
     *  it (the cache's save is hash-gated: an unchanged aggregate writes nothing). */
    suspend fun refreshFromProgressState(entries: List<WatchProgressEntry>) {
        val isTraktProgressActive = ContinueWatchingSourceRepository.uiState.value ==
            ContinueWatchingSource.TRAKT &&
            TraktAuthRepository.uiState.value.mode == TraktConnectionMode.CONNECTED
        val filtered = if (isTraktProgressActive) {
            com.nuvio.app.features.home.filterEntriesForTraktContinueWatchingWindow(
                entries = entries.filter { !WatchProgressRepository.isDroppedShow(it.parentMetaId) },
                isTraktProgressActive = true,
                daysCap = TraktSettingsRepository.uiState.value.continueWatchingDaysCap,
                nowEpochMs = System.currentTimeMillis(),
            )
        } else {
            entries
        }
        val inProgress = filtered
            .continueWatchingEntries(limit = RowAggregateLimit)
            .map(WatchProgressEntry::toCachedInProgressItem)
        val nextUp = ContinueWatchingEnrichmentCache.getNextUpSnapshot()
        ContinueWatchingEnrichmentCache.saveSnapshots(nextUp = nextUp, inProgress = inProgress)
    }

    /** Belt: the shutdown flush recomputes one final aggregate, so even a commit that raced the
     *  process exit persists (registered from the feed publisher, the refresher's consumer). */
    fun installExitFlush() {
        DesktopStorage.registerFlushListener {
            runBlocking {
                runCatching {
                    refreshFromProgressState(WatchProgressRepository.uiState.value.entries)
                }
            }
        }
    }
}
