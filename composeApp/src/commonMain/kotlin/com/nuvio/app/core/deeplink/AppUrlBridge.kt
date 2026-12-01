package com.nuvio.app.core.deeplink

import com.nuvio.app.features.party.PARTY_CODE_LENGTH
import com.nuvio.app.features.party.normalizePartyCode
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface AppDeepLink {
    data class Meta(
        val type: String,
        val id: String,
    ) : AppDeepLink

    /**
     * `nuvio://play?type=…&id=…[&video=…][&provider=…]` — resume straight into playback (the Home
     * row's Play affordance). `video`/`provider` are hints: a `play` link that does not resolve to
     * a resumable entry degrades to the [Meta] behaviour, opening the title page.
     *
     * fork:watch-next-feed — `season`/`episode`/`title` carry explicit coordinates for a link
     * whose episode has no stored progress yet (spec §3 `next` cards, amended 2026-11-30): with
     * coordinates present the player starts that episode directly instead of degrading, and the
     * title names it in the player HUD until the metadata resolution fills the rest in.
     */
    data class Play(
        val type: String,
        val id: String,
        val videoId: String? = null,
        val providerId: String? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null,
        val title: String? = null,
    ) : AppDeepLink

    data object Downloads : AppDeepLink

    /** A watch-party invite: `nuvio://party/CODE`, or the `https://nuvio.tv/party/CODE` share link. */
    data class Party(
        val code: String,
    ) : AppDeepLink
}

object AppDeepLinkRepository {
    private val _pendingDeepLink = MutableStateFlow<AppDeepLink?>(null)
    val pendingDeepLink: StateFlow<AppDeepLink?> = _pendingDeepLink.asStateFlow()

    fun handleUrl(url: String) {
        parseAppDeepLink(url)?.let { deepLink ->
            _pendingDeepLink.value = deepLink
        }
    }

    fun markConsumed(deepLink: AppDeepLink) {
        if (_pendingDeepLink.value == deepLink) {
            _pendingDeepLink.value = null
        }
    }
}

fun handleAppUrl(url: String) {
    val normalizedUrl = url.trim()
    if (normalizedUrl.isBlank()) return

    AppDeepLinkRepository.handleUrl(normalizedUrl)
}

fun buildMetaDeepLinkUrl(
    type: String,
    id: String,
): String = buildString {
    append("nuvio://meta?type=")
    append(type.trim().encodeURLParameter())
    append("&id=")
    append(id.trim().encodeURLParameter())
}

fun buildPlayDeepLinkUrl(
    type: String,
    id: String,
    videoId: String? = null,
    providerId: String? = null,
    seasonNumber: Int? = null,
    episodeNumber: Int? = null,
    title: String? = null,
): String = buildString {
    append("nuvio://play?type=")
    append(type.trim().encodeURLParameter())
    append("&id=")
    append(id.trim().encodeURLParameter())
    if (!videoId.isNullOrBlank()) {
        append("&video=")
        append(videoId.trim().encodeURLParameter())
    }
    if (!providerId.isNullOrBlank()) {
        append("&provider=")
        append(providerId.trim().encodeURLParameter())
    }
    if (seasonNumber != null) {
        append("&season=")
        append(seasonNumber.toString())
    }
    if (episodeNumber != null) {
        append("&episode=")
        append(episodeNumber.toString())
    }
    if (!title.isNullOrBlank()) {
        append("&title=")
        append(title.trim().encodeURLParameter())
    }
}

fun buildDownloadsDeepLinkUrl(): String = "nuvio://downloads"

internal fun parseAppDeepLink(url: String): AppDeepLink? {
    val parsedUrl = runCatching { Url(url) }.getOrNull() ?: return null
    val pathSegments = parsedUrl.segments.map(String::trim).filter(String::isNotBlank)
    if (parsedUrl.protocol.name.equals("https", ignoreCase = true)) {
        val isInvite = parsedUrl.host.lowercase() == "nuvio.tv" && pathSegments.firstOrNull() == "party"
        return if (isInvite) partyDeepLink(pathSegments.getOrNull(1)) else null
    }
    if (!parsedUrl.protocol.name.equals("nuvio", ignoreCase = true)) return null

    return when (parsedUrl.host.lowercase()) {
        "meta" -> {
            val type = parsedUrl.parameters["type"]?.trim().orEmpty()
            val id = parsedUrl.parameters["id"]?.trim().orEmpty()
            if (type.isBlank() || id.isBlank()) null else AppDeepLink.Meta(type = type, id = id)
        }

        "play" -> {
            val type = parsedUrl.parameters["type"]?.trim().orEmpty()
            val id = parsedUrl.parameters["id"]?.trim().orEmpty()
            if (type.isBlank() || id.isBlank()) {
                null
            } else {
                AppDeepLink.Play(
                    type = type,
                    id = id,
                    videoId = parsedUrl.parameters["video"]?.trim()?.takeIf { it.isNotBlank() },
                    providerId = parsedUrl.parameters["provider"]?.trim()?.takeIf { it.isNotBlank() },
                    // Coordinates are optional and parsed leniently (§4): a malformed value is
                    // simply absent, the link still plays through the stored-progress path.
                    seasonNumber = parsedUrl.parameters["season"]?.trim()?.toIntOrNull(),
                    episodeNumber = parsedUrl.parameters["episode"]?.trim()?.toIntOrNull(),
                    title = parsedUrl.parameters["title"]?.trim()?.takeIf { it.isNotBlank() },
                )
            }
        }

        "downloads" -> AppDeepLink.Downloads

        "party" -> partyDeepLink(pathSegments.firstOrNull() ?: parsedUrl.parameters["code"])

        else -> null
    }
}

private fun partyDeepLink(code: String?): AppDeepLink.Party? =
    code?.let(::normalizePartyCode)?.takeIf { it.length == PARTY_CODE_LENGTH }?.let(AppDeepLink::Party)