package com.nuvio.app.features.recommendationsfeed

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.recommendationsfeed.WatchNextTitleMeta
import com.nuvio.app.features.recommendationsfeed.toWatchNextNextCards
import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.ContinueWatchingEnrichmentCache
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.continueWatchingEntries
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
        thread(isDaemon = true, name = "watch-next-feed") {
            runBlocking {
                try {
                    WatchProgressRepository.uiState.collect { state ->
                        publish(state.entries, directory)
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

    internal suspend fun publish(entries: List<WatchProgressEntry>, directory: Path) {
        runCatching {
            fetchBudget = MetaFetchBudgetPerCycle
            // Next-Up cards come from the same enrichment cache the Home row reads (spec §3):
            // `next`/`new` kinds, already one-per-series. The consumer's kind-split row populates
            // from them unchanged.
            val nextUp = runCatching {
                ContinueWatchingEnrichmentCache.getNextUpSnapshot()
            }.getOrDefault(emptyList())
            val document = buildWatchNextDocument(
                entries = entries.continueWatchingEntries(),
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
        if (fromCache != null && fromCache.logo != null) return fromCache
        // The first publish races the addon load: no enabled addon claims meta yet, so a fetch
        // here would answer null without ever reaching the network — and remembering that miss
        // poisoned every later cycle (live 2026-12-01: hours of publishes, zero enrichment, no
        // fetch ever logged). Not ready is a retry, not a miss: no budget, no negative cache.
        if (!MetaDetailsRepository.hasMetaManifestsFor(parentMetaType, parentMetaId)) return fromCache
        if (fetchBudget <= 0) return fromCache
        fetchBudget--
        if (fromCache == null) {
            val meta = runCatching {
                MetaDetailsRepository.fetch(type = parentMetaType, id = parentMetaId, enrichTmdb = true, background = true)
            }.getOrNull()
            if (meta != null) {
                val titleMeta = WatchNextTitleMeta(
                    genres = meta.genres,
                    releaseYear = meta.releaseInfo?.let(RELEASE_YEAR::find)?.value?.toIntOrNull(),
                    logo = meta.logo,
                    summary = meta.description?.trim()?.takeIf { it.isNotBlank() },
                )
                if (!titleMeta.isEmpty) {
                    // The row's hero shows the wordmark, so a full meta without one gets the
                    // TMDB images endpoint's pick (the same source the app's own hero uses;
                    // the service caches per item) before the title is remembered complete.
                    val merged = if (titleMeta.logo == null) {
                        titleMeta.copy(logo = heroLogo(parentMetaType, parentMetaId))
                    } else {
                        titleMeta
                    }
                    if (!merged.isEmpty) {
                        titleMetaByKey[key] = merged
                        return merged
                    }
                }
                emptyTitleMetaKeys.add(key)
                return null
            }
        }
        // The cache had something without a wordmark (or the fetch failed): fill just the logo
        // from the hero service; the cached genres/year/summary stand.
        val heroLogo = heroLogo(parentMetaType, parentMetaId)
        if (fromCache != null) {
            val merged = if (heroLogo == null) fromCache else fromCache.copy(logo = heroLogo)
            titleMetaByKey[key] = merged
            return merged
        }
        emptyTitleMetaKeys.add(key)
        return null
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
