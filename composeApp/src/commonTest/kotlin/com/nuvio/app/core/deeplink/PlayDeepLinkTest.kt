package com.nuvio.app.core.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/*
 * `nuvio://play` — the Watch-Next feed's launchable link (docs/watch-next-spec.md §3). Parsing is
 * the whole consumer half of the contract: a link the feed emits must survive the round trip.
 */
class PlayDeepLinkTest {

    @Test
    fun `play links carry type, id and the optional hints`() {
        assertEquals(
            AppDeepLink.Play(type = "series", id = "tt0944947"),
            parseAppDeepLink("nuvio://play?type=series&id=tt0944947"),
        )
        assertEquals(
            AppDeepLink.Play(type = "series", id = "tt0944947", videoId = "tt188927-s02e05", providerId = "torrentio"),
            parseAppDeepLink("nuvio://play?type=series&id=tt0944947&video=tt188927-s02e05&provider=torrentio"),
        )
    }

    @Test
    fun `play links without type or id are not links`() {
        assertNull(parseAppDeepLink("nuvio://play"))
        assertNull(parseAppDeepLink("nuvio://play?type=series"))
        assertNull(parseAppDeepLink("nuvio://play?id=tt0944947"))
    }

    @Test
    fun `blanks in an optional hint drop the hint rather than the link`() {
        assertEquals(
            AppDeepLink.Play(type = "movie", id = "tt0111166", videoId = "v", providerId = null),
            parseAppDeepLink("nuvio://play?type=movie&id=tt0111166&video=v&provider="),
        )
    }

    @Test
    fun `episode coordinates and title parse as explicit unstarted-episode hints`() {
        assertEquals(
            AppDeepLink.Play(
                type = "series",
                id = "tt1520181",
                videoId = "tt1520181:3:1",
                seasonNumber = 3,
                episodeNumber = 1,
                title = "Survivors",
            ),
            parseAppDeepLink(
                "nuvio://play?type=series&id=tt1520181&video=tt1520181%3A3%3A1&season=3&episode=1&title=Survivors",
            ),
        )
    }

    @Test
    fun `malformed coordinates are absent rather than fatal, per leniency`() {
        assertEquals(
            AppDeepLink.Play(type = "series", id = "tt1520181", seasonNumber = null, episodeNumber = null),
            parseAppDeepLink("nuvio://play?type=series&id=tt1520181&season=three&episode=1.5"),
        )
    }

    @Test
    fun `coordinates absent in the URL stay null`() {
        assertEquals(
            AppDeepLink.Play(type = "movie", id = "tt0111166"),
            parseAppDeepLink("nuvio://play?type=movie&id=tt0111166"),
        )
    }

    @Test
    fun `builder and parser round trip`() {
        val link = buildPlayDeepLinkUrl(
            type = "series",
            id = "tt0944947",
            videoId = "tt188927-s02e05",
            providerId = "torrentio",
        )
        assertEquals(
            AppDeepLink.Play(type = "series", id = "tt0944947", videoId = "tt188927-s02e05", providerId = "torrentio"),
            parseAppDeepLink(link),
        )
    }

    @Test
    fun `builder and parser round trip with unstarted-episode coordinates`() {
        val link = buildPlayDeepLinkUrl(
            type = "series",
            id = "tt1520181",
            videoId = "tt1520181:3:1",
            providerId = null,
            seasonNumber = 3,
            episodeNumber = 1,
            title = "Survivors",
        )
        assertEquals(
            AppDeepLink.Play(
                type = "series",
                id = "tt1520181",
                videoId = "tt1520181:3:1",
                providerId = null,
                seasonNumber = 3,
                episodeNumber = 1,
                title = "Survivors",
            ),
            parseAppDeepLink(link),
        )
    }

    @Test
    fun `existing links still parse`() {
        assertEquals(AppDeepLink.Meta(type = "series", id = "tt0944947"), parseAppDeepLink("nuvio://meta?type=series&id=tt0944947"))
        assertEquals(AppDeepLink.Downloads, parseAppDeepLink("nuvio://downloads"))
        assertEquals(AppDeepLink.Party("K7Q4MX"), parseAppDeepLink("nuvio://party/K7Q4MX"))
    }
}
