package com.nuvio.app.features.recommendationsfeed

import com.nuvio.app.core.deeplink.buildMetaDeepLinkUrl
import com.nuvio.app.core.deeplink.buildPlayDeepLinkUrl
import com.nuvio.app.features.watchprogress.CachedNextUpItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.continueWatchingEntries
import com.nuvio.app.features.watchprogress.isLiveEventEntry
import kotlinx.serialization.json.Json

/*
 * The eligibility policy and card mapping (spec §5: advisory content policy, following Android TV's
 * published rules — the 2-minute engagement floor, one episode per series, completed items pruned,
 * newest first). Pure and testable without storage, network or a window.
 *
 * The input is Nuvio's own Continue Watching aggregate — the same list the Home row renders — so
 * the feed never becomes a fourth row source beside `ContinueWatchingSource`; it re-serializes
 * what the app already decided to show, then applies the feed-specific rules on top.
 *
 * Scope note (stage 1): only in-progress `continue` cards. Next-Up cards need the Next-Up
 * machinery that lives behind HomeScreen's cached rows; duplicating it here would be a second
 * implementation of the same decision, so it is deferred rather than copied.
 */

/** Row cap — a feed is a row, not the whole library. */
internal const val WatchNextFeedCardCap = 20

/** Genre labels attached to a card — the streaming rows show at most a few. */
internal const val WatchNextFeedGenreCap = 3

/**
 * The producer's own desktop icon id, emitted as `provider.icon` (an icon-theme name) so a
 * consumer's source badge can resolve it without guessing from `provider.name` — which is blank
 * on cards whose stream came with no addon hint (the consumer's badge showed nothing there).
 * Cards from the Waydroid bridge will carry their own icon the same way (spec §3, 2026-12-01).
 */
internal const val WatchNextFeedProviderIcon = "com.nuvio.media.desktop"

/** The enrichment a producer attaches to non-episode cards (genres, release year, logo, summary). */
data class WatchNextTitleMeta(
    val genres: List<String> = emptyList(),
    val releaseYear: Int? = null,
    val logo: String? = null,
    val summary: String? = null,
) {
    val isEmpty: Boolean get() = genres.isEmpty() && releaseYear == null && logo == null && summary == null
}

/**
 * The Next-Up half (spec §3 `next`/`new` kinds): mapped from the same enrichment cache the Home
 * row reads (`ContinueWatchingEnrichmentCache`), so the feed never re-derives which episode is
 * next — it re-serializes what the app already computed. One item per series by construction.
 *
 * Deep-link choice (amended 2026-11-30): an episode card emits `nuvio://play` with explicit
 * season/episode coordinates (spec §7 changelog, additive) — the link names the exact episode, so
 * the player starts it directly instead of falling through stored progress to the series' newest
 * session, and the consumer's selection plays immediately rather than opening a title page.
 * Cards without episode coordinates (a season-level release alert with no seed episode) stay on
 * `nuvio://meta`, which fronts the series page.
 */
internal suspend fun List<CachedNextUpItem>.toWatchNextNextCards(
    /** Optional free-read enrichment for the hero's logo/summary; the cache costs no budget. */
    metaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta? = { _, _ -> null },
): List<WatchNextCard> =
    filter { it.hasAired }
        .sortedByDescending { it.sortTimestamp }
        .take(WatchNextFeedCardCap)
        .map { it.toWatchNextNextCard(metaFor) }

private suspend fun CachedNextUpItem.toWatchNextNextCard(
    metaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta?,
): WatchNextCard {
    // Episodes keep the season/episode line and skip genres/year enrichment (spec §3); they still
    // consult the series' own record for the hero wordmark and the series-synopsis fallback.
    val isEpisode = contentType.equals("series", true) && season != null && episode != null
    val titleMeta = if (isEpisode) {
        null
    } else {
        runCatching { metaFor(contentType, contentId) }.getOrNull()
    }
    // Episode cards still carry the hero's wordmark — the series' logo (spec §3, 2026-12-01).
    val seriesMeta = if (isEpisode) {
        runCatching { metaFor("series", contentId) }.getOrNull()
    } else {
        null
    }
    val episodeSummary = pauseDescription?.trim()?.takeIf { it.isNotBlank() }
    return WatchNextCard(
    id = nextFeedCardId(),
    kind = if (isReleaseAlert || isNewSeasonRelease) WatchNextCardKind.NEW else WatchNextCardKind.NEXT,
    type = if (contentType.equals("series", true) && season != null && episode != null) {
        WatchNextCardType.EPISODE
    } else if (contentType.equals("series", true)) {
        WatchNextCardType.SERIES
    } else {
        WatchNextCardType.MOVIE
    },
    title = episodeTitle?.takeIf { it.isNotBlank() } ?: name,
    ids = if (contentId.startsWith("tt") && contentId.drop(2).all { it.isDigit() }) {
        WatchNextCardIds(imdb = contentId)
    } else {
        null
    },
    series = if (contentType.equals("series", true)) WatchNextSeries(id = contentId, title = name) else null,
    episode = if (season != null && episode != null) {
        WatchNextEpisode(season = season, number = episode, title = episodeTitle)
    } else {
        null
    },
    artwork = WatchNextArtwork(
        poster = poster,
        thumb = episodeThumbnail ?: backdrop,
        background = backdrop,
        logo = logo ?: titleMeta?.logo ?: seriesMeta?.logo,
    ),
    summary = episodeSummary ?: titleMeta?.summary ?: seriesMeta?.summary?.takeIf { it.isNotBlank() },
    // Unstarted by definition: no position, unknown runtime until the title is opened.
    durationMs = null,
    // spec §3: "when the user last engaged" — the stamp the consumer sorts rows by. Nuvio's own
    // next-up machinery orders by sortTimestamp (the seed's lastUpdatedEpochMs), so that is what
    // a next card carries; lastWatched is the seed episode's watched-at stamp (a sync event can
    // stamp several series at once), which ordered the row by the wrong event (live 2026-12-01).
        // spec §3: "when the user last engaged" — the stamp the consumer sorts rows by. Nuvio's own
    // next-up machinery orders by sortTimestamp (the seed's lastUpdatedEpochMs), so that is what
    // a next card carries; lastWatched is the seed episode's watched-at stamp (a sync event can
    // stamp several series at once), which ordered the row by the wrong event (live 2026-12-01).
    lastEngagementAtMs = sortTimestamp.takeIf { it > 0L } ?: lastWatched.takeIf { it > 0L },
    deepLink = if (contentType.equals("series", true) && season != null && episode != null) {
        buildPlayDeepLinkUrl(
            type = "series",
            id = contentId,
            videoId = videoId,
            seasonNumber = season,
            episodeNumber = episode,
            title = episodeTitle?.takeIf { it.isNotBlank() } ?: name,
        )
    } else if (contentType.equals("movie", true)) {
        buildPlayDeepLinkUrl(type = "movie", id = contentId, videoId = videoId, title = name)
    } else {
        buildMetaDeepLinkUrl(type = contentType, id = contentId)
    },
    provider = WatchNextProvider(icon = WatchNextFeedProviderIcon),
    )
}

private fun CachedNextUpItem.nextFeedCardId(): String {
    val suffix = if (season != null && episode != null) {
        ":S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
    } else {
        ""
    }
    return "nuvio:$contentId$suffix"
}

/**
 * Serialization shared by the publisher and the tests. Defaults are encoded — `spec` and `version`
 * are schema-required (§2) — and explicit nulls are dropped, which is what keeps optional fields
 * absent rather than null (spec §3, §4).
 */
internal val WatchNextFeedJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

internal suspend fun buildWatchNextDocument(
    entries: List<WatchProgressEntry>,
    updatedAtMs: Long,
    metaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta? = { _, _ -> null },
    nextUp: List<CachedNextUpItem> = emptyList(),
    /** The next cards' own enrichment; the publisher passes a cache-only free reader. */
    nextMetaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta? = { _, _ -> null },
): WatchNextFeedDocument = WatchNextFeedDocument(
    updatedAtMs = updatedAtMs,
    cards = nextUp.toWatchNextNextCards(nextMetaFor) + entries.toWatchNextCards(metaFor),
)

internal suspend fun List<WatchProgressEntry>.toWatchNextCards(
    metaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta? = { _, _ -> null },
): List<WatchNextCard> {
    // spec §5 (2026-12-02): the cards mirror the producer's own continue row's aggregate 1:1 —
    // the same entries in the same order. The row's machinery already decided what belongs
    // (barely-started progress stays, a completed series' newest state is its next-up seed, the
    // day cap applied); re-filtering that aggregate here diverged from the row the user actually
    // sees — live: a 66-second episode (1.97%) sat in Nuvio's row while the feed had no card for
    // the series, and a finished series' older still-incomplete episode stood in for its next-up
    // seed. A producer MAY still apply its own minimum-engagement policy (§5), but the reference
    // default mirrors the row. Only structure is checked: live events and types Nuvio serves as
    // title content have no conformant card, and completed items are re-checked because the
    // policy may be handed raw entries (tests).
    return filter { it.isFeedEligible() }
        .take(WatchNextFeedCardCap)
        .map { it.toWatchNextCard(metaFor) }
}

private fun WatchProgressEntry.isFeedEligible(): Boolean {
    if (isLiveEventEntry()) return false
    // Only titles Nuvio itself serves as movie/series; everything else (live channels, events)
    // has no conformant `type` and no resumable content (spec §3).
    if (!parentMetaType.isFeedTitleType()) return false
    if (parentMetaType.equals("series", true) && !isEpisode) return false
    // Completed items leave the row (§5); the row aggregate already dropped them, this re-check
    // keeps the policy true even when handed raw entries in tests.
    if (isEffectivelyCompleted) return false
    if (title.isBlank() || parentMetaId.isBlank()) return false
    return true
}

private fun String.isFeedTitleType(): Boolean =
    equals("movie", true) || equals("series", true)

internal suspend fun WatchProgressEntry.toWatchNextCard(
    metaFor: suspend (parentMetaType: String, parentMetaId: String) -> WatchNextTitleMeta? = { _, _ -> null },
): WatchNextCard {
    val isSeriesEpisode = parentMetaType.equals("series", true) && isEpisode
    val cardType = when {
        isSeriesEpisode -> WatchNextCardType.EPISODE
        parentMetaType.equals("series", true) -> WatchNextCardType.SERIES
        else -> WatchNextCardType.MOVIE
    }
    val cardTitle = if (isSeriesEpisode) episodeTitle?.takeIf { it.isNotBlank() } ?: title else title
    // Non-episode cards carry the streaming-row labels; episodes keep their season/episode line
    // and are not enriched (it would only cost fetches for data the consumer does not show).
    val titleMeta = if (cardType == WatchNextCardType.EPISODE) {
        null
    } else {
        metaFor(parentMetaType, parentMetaId)
    }
    // Episode cards still carry the hero's wordmark — the SERIES' logo (spec §3, 2026-12-01):
    // the hero shows the show's title treatment over the still, and the lookup rides the same
    // enrichment the series' own card would use. Genres/year stay off episodes (the consumers'
    // S/E subtitle owns that band). The hero's synopsis is the EPISODE's own overview (carried
    // from the row aggregate's pauseDescription); the series overview remains only the fallback
    // for episodes whose synopsis is unavailable.
    val seriesMeta = if (cardType == WatchNextCardType.EPISODE) {
        metaFor(parentMetaType, parentMetaId)
    } else {
        null
    }
    val seriesLogo = seriesMeta?.logo
    val episodeSummary = if (cardType == WatchNextCardType.EPISODE) {
        pauseDescription?.trim()?.takeIf { it.isNotBlank() }
            ?: seriesMeta?.summary?.takeIf { it.isNotBlank() }
    } else {
        null
    }
    return WatchNextCard(
        id = feedCardId(),
        kind = WatchNextCardKind.CONTINUE,
        type = cardType,
        title = cardTitle,
        genres = titleMeta?.genres?.take(WatchNextFeedGenreCap)?.takeIf { it.isNotEmpty() },
        releaseYear = titleMeta?.releaseYear,
        ids = feedIds(),
        series = if (isSeriesEpisode) {
            WatchNextSeries(id = parentMetaId, title = title)
        } else {
            null
        },
        episode = if (isSeriesEpisode) {
            WatchNextEpisode(
                season = seasonNumber,
                number = episodeNumber,
                title = episodeTitle,
            )
        } else {
            null
        },
        artwork = WatchNextArtwork(
            poster = poster,
            thumb = episodeThumbnail ?: background,
            background = background,
            // The entry's logo when the Continue Watching enrichment carried one; otherwise the
            // title enrichment's (the warm lightweight cache keeps the hero's wordmark, free);
            // episode cards take the series' logo from the series' own enrichment.
            logo = logo?.takeIf { it.isNotBlank() } ?: titleMeta?.logo ?: seriesLogo,
        ),
        summary = titleMeta?.summary ?: episodeSummary,
        positionMs = lastPositionMs.coerceAtLeast(0L).takeIf { it > 0L },
        durationMs = durationMs.takeIf { it > 0L },
        lastEngagementAtMs = lastUpdatedEpochMs.takeIf { it > 0L },
        deepLink = feedDeepLink(),
        provider = WatchNextProvider(
            name = providerName,
            id = providerAddonId,
            // The badge's source: an icon-theme name beats name-guessing, and the name is blank
            // on cards whose stream carried no addon hint.
            icon = WatchNextFeedProviderIcon,
        ),
    )
}

/** `nuvio:<imdb-or-id>:S02E05` — stable per title+episode so republishes update in place (spec §3). */
private fun WatchProgressEntry.feedCardId(): String {
    val suffix = if (isEpisode) {
        ":S" + (seasonNumber ?: 0).toString().padStart(2, '0') +
            "E" + (episodeNumber ?: 0).toString().padStart(2, '0')
    } else {
        ""
    }
    return "nuvio:$parentMetaId$suffix"
}

private fun WatchProgressEntry.feedIds(): WatchNextCardIds? =
    if (parentMetaId.length > 2 && parentMetaId.startsWith("tt") && parentMetaId.drop(2).all { it.isDigit() }) {
        WatchNextCardIds(imdb = parentMetaId)
    } else {
        null
    }

/**
 * The launchable half (spec §3). Built by the same `buildPlayDeepLinkUrl` the deep-link parser
 * answers, so producer and consumer cannot drift apart.
 */
private fun WatchProgressEntry.feedDeepLink(): String = buildPlayDeepLinkUrl(
    type = parentMetaType,
    id = parentMetaId,
    videoId = videoId.takeIf { it.isNotBlank() },
    providerId = providerAddonId,
)
