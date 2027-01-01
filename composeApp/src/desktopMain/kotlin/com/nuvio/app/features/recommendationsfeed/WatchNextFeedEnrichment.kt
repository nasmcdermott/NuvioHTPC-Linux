package com.nuvio.app.features.recommendationsfeed

import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry

/**
 * Network fetches allowed per publish cycle (spec §5 publish latency): a few per cycle, the rest
 * filled in on later retry cycles as addons/manifests and the warm metadata cache become ready.
 */
internal const val MetaFetchBudgetPerCycle = 3

/**
 * How many real network fetches one title may cost across cycles. A miss caused by not-yet-loaded
 * addon manifests never counts (it never reached the network), while a title that answers empty or
 * logo-only is not retried forever — its free warm-cache read still runs on later cycles.
 */
internal const val MetaFetchAttemptsPerTitle = 2

/** Bounded retry schedule for a feed that still has cards without enrichment. */
internal fun watchNextRetryDelayMs(retryIndex: Int): Long {
    val schedule = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
    return schedule[retryIndex.coerceIn(0, schedule.lastIndex)]
}

/**
 * The feed publisher's title-enrichment state, kept free of repository/storage singletons so the
 * startup race and retry budget can be tested with fakes.
 *
 * The live startup race: the publisher's first publish runs before AddonRepository has loaded its
 * manifests (`hasMetaManifestsFor` is false). That is a retry, not a miss, so no fetch is spent and
 * nothing is negative-cached. Later retry cycles — after addons and the warm disk cache are ready —
 * perform the budgeted fetch and republish. Records from the free warm cache only short-circuit
 * once they are complete; a lean (e.g. logo-only) cache record is merged but still allows the
 * budgeted fetch to fill the missing summary/genres/year.
 */
internal class WatchNextFeedEnrichment(
    private val cachedMetaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta?,
    private val hasMetaManifestsFor: (parentMetaType: String, parentMetaId: String) -> Boolean,
    private val fetchMetaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta?,
    private val fetchLogoFor: suspend (parentMetaType: String, parentMetaId: String) -> String?,
    private val budgetPerCycle: Int = MetaFetchBudgetPerCycle,
    private val maxFetchAttemptsPerTitle: Int = MetaFetchAttemptsPerTitle,
) {
    private val bestMetaByKey = HashMap<String, WatchNextTitleMeta>()
    private val fetchAttemptsByKey = HashMap<String, Int>()
    private var remainingFetchBudget = 0
    private var pendingEnrichment = false

    /** True when this cycle left at least one card without complete enrichment. */
    val hasPendingEnrichment: Boolean get() = pendingEnrichment

    fun startCycle() {
        remainingFetchBudget = budgetPerCycle
        pendingEnrichment = false
    }

    /** Enrichment for a Continue Watching card: warm cache first, then a bounded network fetch. */
    suspend fun lookup(parentMetaType: String, parentMetaId: String): WatchNextTitleMeta? {
        val key = key(parentMetaType, parentMetaId)
        val stored = bestMetaByKey[key]
        if (stored != null && stored.isComplete()) return stored

        val cached = readCache(parentMetaType, parentMetaId)
        var merged = mergePreferringFirst(stored, cached)
        if (merged != null && merged.isComplete()) {
            bestMetaByKey[key] = merged
            return merged
        }

        val manifestsReady = runCatching {
            hasMetaManifestsFor(parentMetaType, parentMetaId)
        }.getOrDefault(false)
        if (!manifestsReady) {
            // Startup race: no addon claims meta yet. Remember nothing negative and spend no
            // budget; a later cycle retries once manifests have loaded.
            remember(key, merged)
            pendingEnrichment = true
            return merged
        }

        val attempts = fetchAttemptsByKey[key] ?: 0
        if (attempts < maxFetchAttemptsPerTitle && remainingFetchBudget > 0) {
            remainingFetchBudget--
            fetchAttemptsByKey[key] = attempts + 1
            val fetched = runCatching {
                fetchMetaFor(parentMetaType, parentMetaId)
            }.getOrNull()
            // The fetch wins on what it carried; the existing cache/best fills any gaps.
            merged = mergePreferringFirst(fetched, merged)
            if (merged != null && merged.logo.isNullOrBlank()) {
                val logo = runCatching {
                    fetchLogoFor(parentMetaType, parentMetaId)
                }.getOrNull()?.takeIf { it.isNotBlank() }
                if (logo != null) merged = merged.copy(logo = logo)
            }
            remember(key, merged)
        } else {
            // Budget spent this cycle or network attempts exhausted: keep the free-cache/best
            // result, and a later cycle may still pick up a warmer cache entry.
            remember(key, merged)
        }

        if (merged == null || !merged.isComplete()) pendingEnrichment = true
        return merged
    }

    /** Free warm-cache read for Next-Up hero metadata; never spends network budget. */
    suspend fun peekCached(parentMetaType: String, parentMetaId: String): WatchNextTitleMeta? {
        val key = key(parentMetaType, parentMetaId)
        val stored = bestMetaByKey[key]
        if (stored != null && stored.isComplete()) return stored

        val cached = readCache(parentMetaType, parentMetaId)
        val merged = mergePreferringFirst(stored, cached)
        remember(key, merged)
        // Next-Up enrichment is cache-only and not every title carries every field (genres/year
        // are not shown on Next-Up cards); only a completely cold cache schedules a retry.
        if (merged == null) pendingEnrichment = true
        return merged
    }

    private suspend fun readCache(parentMetaType: String, parentMetaId: String): WatchNextTitleMeta? =
        runCatching {
            cachedMetaFor(parentMetaType, parentMetaId)
        }.getOrNull()?.takeIf { !it.isEmpty }

    private fun remember(key: String, meta: WatchNextTitleMeta?) {
        if (meta != null && !meta.isEmpty) bestMetaByKey[key] = meta
    }

    private fun key(parentMetaType: String, parentMetaId: String): String =
        "$parentMetaType:$parentMetaId"

    private fun mergePreferringFirst(
        first: WatchNextTitleMeta?,
        second: WatchNextTitleMeta?,
    ): WatchNextTitleMeta? {
        if (first == null || first.isEmpty) return second?.takeIf { !it.isEmpty }
        if (second == null || second.isEmpty) return first
        val merged = WatchNextTitleMeta(
            genres = first.genres.ifEmpty { second.genres },
            releaseYear = first.releaseYear ?: second.releaseYear,
            logo = first.logo?.takeIf { it.isNotBlank() } ?: second.logo?.takeIf { it.isNotBlank() },
            summary = first.summary?.takeIf { it.isNotBlank() } ?: second.summary?.takeIf { it.isNotBlank() },
        )
        return merged.takeIf { !it.isEmpty }
    }

    private fun WatchNextTitleMeta.isComplete(): Boolean =
        genres.isNotEmpty() &&
            releaseYear != null &&
            !logo.isNullOrBlank() &&
            !summary.isNullOrBlank()
}

/** One publish cycle: resets the per-cycle network budget, builds the document, reports retry need. */
internal suspend fun buildWatchNextDocumentForCycle(
    entries: List<WatchProgressEntry>,
    updatedAtMs: Long,
    nextUp: List<CachedNextUpItem>,
    enrichment: WatchNextFeedEnrichment,
): WatchNextFeedDocument {
    enrichment.startCycle()
    return buildWatchNextDocument(
        entries = entries,
        updatedAtMs = updatedAtMs,
        metaFor = enrichment::lookup,
        nextUp = nextUp,
        nextMetaFor = enrichment::peekCached,
    )
}
