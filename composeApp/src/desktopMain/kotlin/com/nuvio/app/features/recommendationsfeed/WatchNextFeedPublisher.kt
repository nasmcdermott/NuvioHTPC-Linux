package com.nuvio.app.features.recommendationsfeed

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.recommendationsfeed.WatchNextTitleMeta
import com.nuvio.app.features.recommendationsfeed.toWatchNextNextCards
import com.nuvio.app.features.watchprogress.CachedInProgressItem
import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.ContinueWatchingEnrichmentCache
import com.nuvio.app.features.watchprogress.ContinueWatchingSnapshotRefresher
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Instant
import kotlin.concurrent.thread

/*
 * Watches the app's Continue Watching aggregate and republishes the drop-directory feed when it
 * changes (spec §5: publish promptly after playback ends — a file write, which is why the
 * drop-directory transport needs no server to be fresh).
 *
 * Off by default (§0: local-first, opt-in). Two ways in, following the app's stream-payload-log
 * precedent: the stored toggle (a future Settings row), or `NUVIO_WATCHNEXT_FEED=1` for testing
 * without touching Settings. Linux-only at the call site (Main.kt).
 */

internal object WatchNextFeedPublisher {
    private val log = Logger.withTag("WatchNextFeed")
    private const val STORE_NAME = "nuvio_watchnext_feed"
    private const val ENABLED_KEY = "feed_enabled"

    private val store by lazy { DesktopStorage.store(STORE_NAME) }
    @Volatile private var started = false

    fun isRequested(): Boolean =
        !System.getenv("NUVIO_WATCHNEXT_FEED").isNullOrBlank() ||
            store.getBoolean(ProfileScopedKey.of(ENABLED_KEY)) == true

    fun setRequested(enabled: Boolean) {
        store.putBoolean(ProfileScopedKey.of(ENABLED_KEY), enabled)
    }

    fun startInBackground(directory: Path = WatchNextFeedFile.defaultDirectory()) {
        if (started) return
        started = true
        ContinueWatchingSnapshotRefresher.installExitFlush()
        thread(isDaemon = true, name = "watch-next-feed") {
            runBlocking {
                try {
                    // spec §5 (2026-12-02): the publisher consumes the SAME aggregate the Home
                    // row renders — the row's own snapshot cache (visibleContinueWatchingEntries
                    // + the row's nextUp, saved by HomeScreen's row effects) — not a
                    // re-derivation from raw progress entries with its own gates, which diverged
                    // from the row the user actually sees. The StateFlow's initial emission also
                    // publishes the last persisted rows on cold start, before Home has saved
                    // anything this session.
                    coroutineScope {
                        // The point-of-truth saver: every progress commit recomputes the row's
                        // in-progress aggregate and persists it (hash-gated), so quit-from-player,
                        // deep-link straight-to-playback and crashes never leave the persisted
                        // row stale — and the commit republishes through the version bump below.
                        launch {
                            WatchProgressRepository.uiState.collect { state ->
                                ContinueWatchingSnapshotRefresher.refreshFromProgressState(state.entries)
                            }
                        }
                        launch {
                            ContinueWatchingEnrichmentCache.snapshotVersion.collect {
                                publishRow(directory)
                            }
                        }
                    }
                } catch (failure: Exception) {
                    log.e(failure) { "Watch-Next feed collector stopped" }
                }
            }
        }
    }

    /** Genres/year enrichment per publish cycle (spec §5 publish latency): a few per cycle, the
     *  rest filled in on later republishes as the cache warms. */
    private const val MetaFetchBudgetPerCycle = 3

    internal suspend fun publishRow(directory: Path) {
        val (nextUp, inProgress) = ContinueWatchingEnrichmentCache.getSnapshots()
        publish(
            entries = inProgress.map { it.toProgressEntry() },
            nextUp = nextUp,
            directory = directory,
        )
    }

    /** The row aggregate's snapshot IS a progress entry for card purposes: same fields the row
     *  rendered. It never carries the stream provider (the consumer badge resolves from the
     *  producer icon, spec §3) and carries no completion flag — the row already dropped
     *  completed entries before saving. */
    private fun CachedInProgressItem.toProgressEntry() = WatchProgressEntry(
        contentType = contentType,
        parentMetaId = contentId,
        parentMetaType = contentType,
        videoId = videoId,
        title = name,
        logo = logo,
        poster = poster,
        background = backdrop,
        seasonNumber = season,
        episodeNumber = episode,
        episodeTitle = episodeTitle,
        episodeThumbnail = episodeThumbnail,
        lastPositionMs = position,
        durationMs = duration,
        lastUpdatedEpochMs = lastWatched,
        progressPercent = progressPercent,
    )

    internal suspend fun publish(
        entries: List<WatchProgressEntry>,
        nextUp: List<CachedNextUpItem>,
        directory: Path,
    ) {
        runCatching {
            fetchBudget = MetaFetchBudgetPerCycle
            // The entries ARE the row aggregate (snapshot order); the policy no longer
            // re-aggregates (spec §5, 2026-12-02).
            val document = buildWatchNextDocument(
                entries = entries,
                updatedAtMs = Instant.now().toEpochMilli(),
                metaFor = ::lookupTitleMeta,
                nextUp = nextUp,
                // The next cards' hero enrichment (logo/summary) reads the warm cache only —
                // never the network budget, so the Next-Up row costs nothing extra to publish.
                nextMetaFor = ::peekCachedTitleMeta,
            )
            val encoded = WatchNextFeedJson.encodeToString(document)
            // The HTTP transport (spec §1.2) serves the latest document even when it matches what
            // the drop directory already holds.
            WatchNextFeedServer.currentJson = encoded
            if (encoded == lastPublished) return
            lastPublished = encoded
            val written = WatchNextFeedFile.publish(document, directory)
            log.d { "Watch-Next feed published: ${document.cards.size} cards -> $written" }
        }.onFailure { failure ->
            log.w(failure) { "Watch-Next feed publish failed" }
        }
    }

    /**
     * The enrichment store, keyed `type:id`. Warm entries answer free; misses cost one
     * `MetaDetailsRepository.fetch` under its background permits (the repository single-flights
     * and caches, so a title the user just opened is already there). Titles with nothing to
     * contribute are negative-cached so a movie without genres doesn't cost a fetch every cycle.
     * Only touched on the publisher's single collector thread.
     *
     * Cache reads are free (amended 2026-11-30 after the consumer's subtitle finding): the
     * lightweight disk cache the app already warms — thousands of entries loaded at startup —
     * answers first at no budget cost, so a movie the user has ever opened enriches on the first
     * publish instead of waiting for cycles. The budget gates network fetches only; a warm record
     * that carries no genres/year falls through to the same budgeted fetch as a miss (never
     * negative-cached on the cache read, so a later fetch can still fill it).
     */
    private val titleMetaByKey = HashMap<String, WatchNextTitleMeta>()
    private val emptyTitleMetaKeys = HashSet<String>()
    private var fetchBudget = 0

    private suspend fun lookupTitleMeta(parentMetaType: String, parentMetaId: String): WatchNextTitleMeta? {
        val key = "$parentMetaType:$parentMetaId"
        titleMetaByKey[key]?.let { return it }
        if (key in emptyTitleMetaKeys) return null
        val fromCache = runCatching {
            MetaDetailsRepository.cachedLightweightMetaForFeed(type = parentMetaType, id = parentMetaId)
        }.getOrNull()?.let { cached -> cachedTitleMeta(key, cached) }
        // The cache answers free, but only a COMPLETE record ends the lookup: the budgeted full
        // fetch is where genres/year/summary come from, and short-circuiting on a wordmark alone
        // starved them (live 2026-12-01: every card logoed, zero genres — the consumer caught it).
        val cacheComplete = fromCache != null &&
            fromCache.logo != null &&
            fromCache.genres.isNotEmpty() &&
            fromCache.releaseYear != null
        if (cacheComplete) return fromCache
        // The first publish races the addon load: no enabled addon claims meta yet, so a fetch
        // here would answer null without ever reaching the network — and remembering that miss
        // poisoned every later cycle (live 2026-12-01: hours of publishes, zero enrichment, no
        // fetch ever logged). Not ready is a retry, not a miss: no budget, no negative cache.
        if (!MetaDetailsRepository.hasMetaManifestsFor(parentMetaType, parentMetaId)) return fromCache
        if (fetchBudget <= 0) return fromCache
        fetchBudget--
        val fetched = runCatching {
            MetaDetailsRepository.fetch(type = parentMetaType, id = parentMetaId, enrichTmdb = true, background = true)
        }.getOrNull()?.let { meta ->
            WatchNextTitleMeta(
                genres = meta.genres,
                releaseYear = meta.releaseInfo?.let(RELEASE_YEAR::find)?.value?.toIntOrNull(),
                logo = meta.logo,
                summary = meta.description?.trim()?.takeIf { it.isNotBlank() },
            )
        }
        // Merge the two reads: the fetch's record wins on what it carried, the cache fills the
        // gaps (a logo the full pass dropped to a timeout, genres an addon record already had).
        var merged = when {
            fetched == null -> fromCache
            fromCache == null -> fetched
            else -> WatchNextTitleMeta(
                genres = fetched.genres.ifEmpty { fromCache.genres },
                releaseYear = fetched.releaseYear ?: fromCache.releaseYear,
                logo = fetched.logo ?: fromCache.logo,
                summary = fetched.summary ?: fromCache.summary,
            )
        }
        // The row's hero shows the wordmark, so a record without one gets the TMDB images
        // endpoint's pick (the same source the app's own hero uses; the service caches per item).
        if (merged != null && merged.logo == null) {
            merged = merged.copy(logo = heroLogo(parentMetaType, parentMetaId))
        }
        if (merged == null || merged.isEmpty) {
            emptyTitleMetaKeys.add(key)
            return null
        }
        // A wordmark-only record (live 2026-12-02: every card logoed, zero summaries — the
        // running account's warm metadata cache is empty and the first full fetches returned
        // archive lean records) must not settle the lookup either: cachedTitleMeta's completeness
        // rule sees nothing of this map, and storing it here meant the summary/genres/year the
        // hero actually shows were fetched-paying nothing — a re-read forever answers the same
        // lean record. Only a record that contributes more than a logo is terminal; keep a lean
        // one out of the store (and don't negative-cache it) so a later cycle's budget retries
        // the full fetch. The logo still enriches this cycle's publish.
        val heroUseful = merged.genres.isNotEmpty() || merged.releaseYear != null || merged.summary != null
        if (!heroUseful) {
            return merged
        }
        titleMetaByKey[key] = merged
        return merged
    }

    /** The TMDB images endpoint's logo pick — null without a TMDB key or a resolvable id; the
     *  service caches per item, so a repeat title costs nothing. */
    private suspend fun heroLogo(parentMetaType: String, parentMetaId: String): String? =
        runCatching {
            com.nuvio.app.features.tmdb.TmdbHeroImageService.fetch(type = parentMetaType, id = parentMetaId)?.logo
        }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The enrichment a free warm-cache read contributes; network fetches stay under the budget. */
    private suspend fun peekCachedTitleMeta(parentMetaType: String, parentMetaId: String): WatchNextTitleMeta? {
        val key = "$parentMetaType:$parentMetaId"
        titleMetaByKey[key]?.let { return it }
        if (key in emptyTitleMetaKeys) return null
        return runCatching {
            MetaDetailsRepository.cachedLightweightMetaForFeed(type = parentMetaType, id = parentMetaId)
        }.getOrNull()?.let { cached -> cachedTitleMeta(key, cached) }
    }

    private fun cachedTitleMeta(key: String, cached: com.nuvio.app.features.details.MetaDetails): WatchNextTitleMeta? {
        val titleMeta = WatchNextTitleMeta(
            genres = cached.genres,
            releaseYear = cached.releaseInfo?.let(RELEASE_YEAR::find)?.value?.toIntOrNull(),
            logo = cached.logo,
            summary = cached.description?.trim()?.takeIf { it.isNotBlank() },
        )
        if (titleMeta.isEmpty) return null
        titleMetaByKey[key] = titleMeta
        return titleMeta
    }

    /** `releaseInfo` is free text — bare year for some addons, a range or date for others. */
    private val RELEASE_YEAR = Regex("(19|20)\\d{2}")

    @Volatile private var lastPublished: String? = null
}
