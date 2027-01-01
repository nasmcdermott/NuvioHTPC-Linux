package com.nuvio.app.features.recommendationsfeed

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.watchprogress.CachedInProgressItem
import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.ContinueWatchingEnrichmentCache
import com.nuvio.app.features.watchprogress.ContinueWatchingSnapshotRefresher
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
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
                        // Snapshot saves are the immediate publish trigger; a pending cycle also
                        // retries on a bounded timer, because the initial publish races addon
                        // manifest loading and metadata-cache warming and must not stick on a lean
                        // startup document while the app sits idle.
                        val wakeups = Channel<Unit>(Channel.CONFLATED)
                        launch {
                            ContinueWatchingEnrichmentCache.snapshotVersion.collect {
                                wakeups.send(Unit)
                            }
                        }
                        var retryIndex = 0
                        var waitForRetry = false
                        while (true) {
                            val triggered = if (waitForRetry) {
                                withTimeoutOrNull(watchNextRetryDelayMs(retryIndex)) {
                                    wakeups.receive()
                                    true
                                } ?: false
                            } else {
                                wakeups.receive()
                                true
                            }
                            if (triggered) retryIndex = 0 else retryIndex++
                            waitForRetry = publishRow(directory)
                        }
                    }
                } catch (failure: Exception) {
                    log.e(failure) { "Watch-Next feed collector stopped" }
                }
            }
        }
    }

    internal suspend fun publishRow(directory: Path): Boolean {
        val (nextUp, inProgress) = ContinueWatchingEnrichmentCache.getSnapshots()
        return publish(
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
        pauseDescription = pauseDescription,
        lastPositionMs = position,
        durationMs = duration,
        lastUpdatedEpochMs = lastWatched,
        progressPercent = progressPercent,
    )

    internal suspend fun publish(
        entries: List<WatchProgressEntry>,
        nextUp: List<CachedNextUpItem>,
        directory: Path,
    ): Boolean {
        var pending = false
        runCatching {
            // The entries ARE the row aggregate (snapshot order); the policy no longer
            // re-aggregates (spec §5, 2026-12-02). The next cards' hero enrichment (logo/summary)
            // reads the warm cache only — never the network budget.
            val document = buildWatchNextDocumentForCycle(
                entries = entries,
                updatedAtMs = Instant.now().toEpochMilli(),
                nextUp = nextUp,
                enrichment = enrichment,
            )
            pending = enrichment.hasPendingEnrichment
            val encoded = WatchNextFeedJson.encodeToString(document)
            // The HTTP transport (spec §1.2) serves the latest document even when it matches what
            // the drop directory already holds.
            WatchNextFeedServer.currentJson = encoded
            // Retry cycles and metadata warming can produce the same cards with a new timestamp;
            // don't rewrite the drop file for an unchanged card list.
            if (document.cards == lastPublishedCards) return@runCatching
            lastPublishedCards = document.cards
            val written = WatchNextFeedFile.publish(document, directory)
            log.d { "Watch-Next feed published: ${document.cards.size} cards -> $written" }
        }.onFailure { failure ->
            log.w(failure) { "Watch-Next feed publish failed" }
        }
        return pending
    }

    /**
     * The enrichment store, keyed `type:id`. Warm cache entries answer free; misses cost one
     * `MetaDetailsRepository.fetch` under its background permits (the repository single-flights
     * and caches, so a title the user just opened is already there). Only touched on the
     * publisher's single collector thread.
     */
    private val enrichment = WatchNextFeedEnrichment(
        cachedMetaFor = { type, id ->
            runCatching {
                MetaDetailsRepository.cachedLightweightMetaForFeed(type = type, id = id)
            }.getOrNull()?.toWatchNextTitleMeta()
        },
        hasMetaManifestsFor = { type, id ->
            MetaDetailsRepository.hasMetaManifestsFor(type = type, id = id)
        },
        fetchMetaFor = { type, id ->
            runCatching {
                MetaDetailsRepository.fetch(type = type, id = id, enrichTmdb = true, background = true)
            }.getOrNull()?.toWatchNextTitleMeta()
        },
        fetchLogoFor = { type, id -> heroLogo(type, id) },
    )

    private fun com.nuvio.app.features.details.MetaDetails.toWatchNextTitleMeta() =
        WatchNextTitleMeta(
            genres = genres,
            releaseYear = releaseInfo?.let(RELEASE_YEAR::find)?.value?.toIntOrNull(),
            logo = logo,
            summary = description?.trim()?.takeIf { it.isNotBlank() },
        )

    /** The TMDB images endpoint's logo pick — null without a TMDB key or a resolvable id; the
     *  service caches per item, so a repeat title costs nothing. */
    private suspend fun heroLogo(parentMetaType: String, parentMetaId: String): String? =
        runCatching {
            com.nuvio.app.features.tmdb.TmdbHeroImageService.fetch(type = parentMetaType, id = parentMetaId)?.logo
        }.getOrNull()?.takeIf { it.isNotBlank() }

    /** `releaseInfo` is free text — bare year for some addons, a range or date for others. */
    private val RELEASE_YEAR = Regex("(19|20)\\d{2}")

    @Volatile private var lastPublishedCards: List<WatchNextCard>? = null
}
