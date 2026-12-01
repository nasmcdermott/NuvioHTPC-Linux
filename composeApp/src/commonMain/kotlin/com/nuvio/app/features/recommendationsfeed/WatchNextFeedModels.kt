package com.nuvio.app.features.recommendationsfeed

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * The Watch-Next Feed card model — the producer side of docs/watch-next-spec.md (draft v1).
 *
 * Field names are pinned by the spec's JSON Schema (docs/watch-next/schema-v1.json) and shared
 * with a consumer that is not this app (the Plasma Bigscreen "Watch Next" row), so the
 * @SerialName values are contract, not style. Unknown future fields must stay tolerable: the
 * consumer is lenient by spec (§4), and this producer's decoder stays lenient for the same reason.
 */

/** Card kinds, from Android TV's Watch Next taxonomy, lowercased (spec §3). */
object WatchNextCardKind {
    const val CONTINUE = "continue"
    const val NEXT = "next"
    const val NEW = "new"
    const val WATCHLIST = "watchlist"
}

object WatchNextCardType {
    const val MOVIE = "movie"
    const val SERIES = "series"
    const val EPISODE = "episode"
}

@Serializable
data class WatchNextFeedDocument(
    /** Constant "watch-next" — lets a consumer reject unrelated JSON sharing the drop directory. */
    @SerialName("spec") val spec: String = SpecName,
    @SerialName("version") val version: Int = SpecVersion,
    @SerialName("updatedAtMs") val updatedAtMs: Long,
    @SerialName("cards") val cards: List<WatchNextCard> = emptyList(),
) {
    companion object {
        const val SpecName = "watch-next"
        const val SpecVersion = 1
    }
}

@Serializable
data class WatchNextCard(
    /** Stable identity for one title (or one episode); same id = same card across republishes. */
    @SerialName("id") val id: String,
    @SerialName("kind") val kind: String,
    @SerialName("type") val type: String,
    @SerialName("title") val title: String,
    /** Provider-prefixed portable ids; the cross-feed dedup key (spec §3, §5). */
    @SerialName("ids") val ids: WatchNextCardIds? = null,
    @SerialName("series") val series: WatchNextSeries? = null,
    @SerialName("episode") val episode: WatchNextEpisode? = null,
    @SerialName("artwork") val artwork: WatchNextArtwork? = null,
    /** Resume point and total runtime, milliseconds (spec §3). */
    @SerialName("positionMs") val positionMs: Long? = null,
    @SerialName("durationMs") val durationMs: Long? = null,
    @SerialName("lastEngagementAtMs") val lastEngagementAtMs: Long? = null,
    /**
     * Display labels for non-episode cards (movies, series): genre names and release year — the
     * streaming-row labelling. Additive optional fields (v1, no version bump); a consumer composes
     * its own subtitle and falls back per §4.
     */
    @SerialName("genres") val genres: List<String>? = null,
    @SerialName("releaseYear") val releaseYear: Int? = null,
    /**
     * Short synopsis the consumer's hero may show (spec §3, additive optional — Android's short
     * description, Stremio's description). Absent is normal; the consumer falls back to nothing.
     */
    @SerialName("summary") val summary: String? = null,
    /**
     * The selection action: opening this URI must reach the content (spec §3). Any scheme is
     * conformant; Nuvio emits its own nuvio:// links.
     */
    @SerialName("deepLink") val deepLink: String,
    @SerialName("provider") val provider: WatchNextProvider? = null,
    /** After this the card is stale even if the feed stopped updating (spec §3). */
    @SerialName("expiresAtMs") val expiresAtMs: Long? = null,
)

@Serializable
data class WatchNextCardIds(
    @SerialName("imdb") val imdb: String? = null,
    @SerialName("tmdb") val tmdb: String? = null,
    @SerialName("tvdb") val tvdb: String? = null,
)

@Serializable
data class WatchNextSeries(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String? = null,
)

@Serializable
data class WatchNextEpisode(
    @SerialName("season") val season: Int? = null,
    @SerialName("number") val number: Int? = null,
    @SerialName("title") val title: String? = null,
)

@Serializable
data class WatchNextArtwork(
    /** 2:3 portrait (spec §3). */
    @SerialName("poster") val poster: String? = null,
    /** 16:9 landscape still. */
    @SerialName("thumb") val thumb: String? = null,
    /** 16:9 backdrop. */
    @SerialName("background") val background: String? = null,
    /** Transparent wordmark the consumer's hero shows over the backdrop (spec §3, additive). */
    @SerialName("logo") val logo: String? = null,
)

@Serializable
data class WatchNextProvider(
    @SerialName("name") val name: String? = null,
    @SerialName("id") val id: String? = null,
    @SerialName("url") val url: String? = null,
    /** Icon-theme name or https URL for the consumer's source badge (spec §3, additive). */
    @SerialName("icon") val icon: String? = null,
)
