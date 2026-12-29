package com.nuvio.app.features.player

import com.nuvio.app.features.details.MetaPerson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PlayerXRayApiClientTest {

    private val sampleTitle = XRayApiTitle(
        imdb = "tt0460649",
        tmdb = 1100,
        season = 1,
        episode = 2,
        lengthSeconds = 1320.0,
    )

    @Test
    fun parseServerUrlsNormalizesAndDeduplicates() {
        val parsed = parseXRayServerUrls(
            " https://xray.slokker.cc/api/k1/ , , https://xray-backup.slokker.cc/api/k1 , https://xray.slokker.cc/api/k1 , ftp://ignored ",
        )
        assertEquals(
            listOf("https://xray.slokker.cc/api/k1", "https://xray-backup.slokker.cc/api/k1"),
            parsed,
        )
        assertTrue(parseXRayServerUrls("").isEmpty())
    }

    @Test
    fun resolveEffectiveXRayModeFallsBackToLocalWhenUnconfigured() {
        assertEquals(
            DesktopPauseOverlayXRayMode.Local,
            resolveEffectiveXRayMode(DesktopPauseOverlayXRayMode.Online, onlineConfigured = false),
        )
        assertEquals(
            DesktopPauseOverlayXRayMode.Online,
            resolveEffectiveXRayMode(DesktopPauseOverlayXRayMode.Online, onlineConfigured = true),
        )
        assertEquals(
            DesktopPauseOverlayXRayMode.Off,
            resolveEffectiveXRayMode(DesktopPauseOverlayXRayMode.Off, onlineConfigured = true),
        )
    }

    @Test
    fun castAndLookHappyPathSerializesExpectedFieldsAndMatchesNearbySpots() = runBlocking {
        val requests = mutableListOf<Pair<String, String>>()
        val client = XRayApiClient(
            servers = listOf("https://primary.test/api/k"),
            now = { 1_000L },
            postRaw = { url, body ->
                requests += url to body
                when {
                    url.endsWith("/cast") -> 200 to """
                        {
                          "title": "tok-1",
                          "people": [
                            {"name": "Josh Radnor", "role": "Ted Mosby", "photo": "https://img/ted.jpg"},
                            {"name": "Jason Segel", "role": "Marshall Eriksen", "photo": ""}
                          ],
                          "spots": [
                            [1320, 304.0, ["Jason Segel"], 1],
                            [1320, 299.0, ["Josh Radnor", "Jason Segel"], 2],
                            [1320, 320.0, ["Josh Radnor"], 1]
                          ],
                          "tmdb": true,
                          "voices": false
                        }
                    """.trimIndent()
                    url.endsWith("/look") -> 200 to """
                        {
                          "people": [
                            {"name": "Josh Radnor", "role": "Ted Mosby", "photo": "https://img/ted.jpg", "sure": true, "box": [100, 100, 50, 80]},
                            {"name": "Jason Segel", "role": "Marshall Eriksen", "sure": false}
                          ],
                          "faces": 2,
                          "more": false
                        }
                    """.trimIndent()
                    else -> 404 to ""
                }
            },
        )

        val cast = client.cast(sampleTitle)
        assertNotNull(cast)
        assertEquals("tok-1", cast.title)
        assertTrue(cast.tmdb)
        assertFalse(cast.voices)

        // Within +/-5s of 300s: 299s is closest (Josh, Jason), then 304s (Jason already included); 320s excluded.
        assertEquals(listOf("Josh Radnor", "Jason Segel"), cast.near(300.0).map { it.name })
        assertTrue(cast.near(600.0).isEmpty())

        val look = client.look(sampleTitle, cast, byteArrayOf(1, 2, 3, 4), 300.0)
        assertNotNull(look)
        assertEquals(2, look.faces)
        assertFalse(look.more)
        assertEquals(2, look.people.size)

        // Verify outgoing request payloads.
        val castBody = Json.parseToJsonElement(requests[0].second).jsonObject
        assertEquals("tt0460649", castBody["ids"]!!.jsonObject["Imdb"]!!.jsonPrimitive.content)
        assertEquals("1100", castBody["ids"]!!.jsonObject["Tmdb"]!!.jsonPrimitive.content)
        assertEquals(1, castBody["season"]!!.jsonPrimitive.int)
        assertEquals(2, castBody["episode"]!!.jsonPrimitive.int)
        assertEquals(1320.0, castBody["length"]!!.jsonPrimitive.double)

        val lookBody = Json.parseToJsonElement(requests[1].second).jsonObject
        assertEquals("tok-1", lookBody["title"]!!.jsonPrimitive.content)
        assertEquals("AQIDBA==", lookBody["image"]!!.jsonPrimitive.content)
        assertEquals(300.0, lookBody["at"]!!.jsonPrimitive.double)
    }

    @Test
    fun failoverCooldownAnd404RecoveryWorkAcrossPrimaryAndBackup() = runBlocking {
        var clockMs = 10_000L
        var primaryHealthy = false
        var backupEvictedOnce = true
        val calledUrls = mutableListOf<String>()

        val client = XRayApiClient(
            servers = listOf("https://primary.test/api/k", "https://backup.test/api/k"),
            now = { clockMs },
            postRaw = { url, _ ->
                calledUrls += url
                when {
                    url.startsWith("https://primary.test") && !primaryHealthy -> 503 to "busy"
                    url == "https://backup.test/api/k/cast" -> 200 to """{"title":"b-tok","people":[]}"""
                    url == "https://backup.test/api/k/look" -> {
                        if (backupEvictedOnce) {
                            backupEvictedOnce = false
                            404 to "forgotten"
                        } else {
                            200 to """{"people":[{"name":"Actor One","sure":true}],"faces":1,"more":false}"""
                        }
                    }
                    url == "https://primary.test/api/k/cast" -> 200 to """{"title":"p-tok","people":[]}"""
                    else -> 500 to "err"
                }
            },
        )

        // 1) Primary returns 503 -> cools down for 60s -> backup serves /cast.
        val cast = client.cast(sampleTitle)
        assertNotNull(cast)
        assertEquals("https://backup.test/api/k", cast.server)

        // 2) /look hits backup, gets 404 -> re-calls /cast on backup -> retries /look -> succeeds.
        val look = client.look(sampleTitle, cast, byteArrayOf(9, 8, 7), 42.0)
        assertNotNull(look)
        assertEquals(listOf("Actor One"), look.people.map { it.name })

        // 3) While primary is still cooling down (30s later), /cast starts directly at backup.
        calledUrls.clear()
        primaryHealthy = true
        clockMs += 30_000L
        val castDuringCooldown = client.cast(sampleTitle)
        assertNotNull(castDuringCooldown)
        assertEquals(listOf("https://backup.test/api/k/cast"), calledUrls)

        // 4) Once 60s cooldown expires, primary is tried first again.
        calledUrls.clear()
        clockMs += 31_000L
        val castAfterCooldown = client.cast(sampleTitle)
        assertNotNull(castAfterCooldown)
        assertEquals("https://primary.test/api/k", castAfterCooldown.server)
        assertEquals(listOf("https://primary.test/api/k/cast"), calledUrls)
    }

    @Test
    fun rateLimited429ReturnsNullWithoutHammeringBackup() = runBlocking {
        val calledUrls = mutableListOf<String>()
        val client = XRayApiClient(
            servers = listOf("https://primary.test/api/k", "https://backup.test/api/k"),
            postRaw = { url, _ ->
                calledUrls += url
                when {
                    url.endsWith("/cast") -> 200 to """{"title":"tok","people":[]}"""
                    url.endsWith("/look") -> 429 to "rate limited"
                    else -> 500 to ""
                }
            },
        )
        val cast = assertNotNull(client.cast(sampleTitle))
        calledUrls.clear()
        val look = client.look(sampleTitle, cast, byteArrayOf(1, 2), 10.0)
        assertNull(look)
        assertEquals(listOf("https://primary.test/api/k/look"), calledUrls)
    }

    @Test
    fun onlineMatchesDeduplicateAgainstLocalCastAndIncludeDeepServerActors() {
        val localCast = listOf(
            MetaPerson(name = "Josh Radnor", role = "Ted Mosby", photo = "https://local/ted.jpg", tmdbId = 55),
            MetaPerson(name = "Cobie Smulders", role = null, photo = null, tmdbId = 77),
        )
        val apiPeople = listOf(
            // Matches local actor by name; blank server photo should keep high-res local photo + tmdbId.
            XRayApiPerson(name = "Josh Radnor", role = "Ted", photo = "", sure = true),
            // Uncertain match: must be excluded.
            XRayApiPerson(name = "Cobie Smulders", role = "Robin", photo = "https://srv/robin.jpg", sure = false),
            // Deeper cast member absent from local pool: must still surface in scene!
            XRayApiPerson(name = "Lyndsy Fonseca", role = "Daughter", photo = "https://srv/daughter.jpg", sure = true),
        )

        val (matches, extra) = mapOnlineXRayPeopleToSceneMatches(apiPeople, localCast)
        assertEquals(listOf("tmdb:55", "name:lyndsy fonseca"), matches.map { it.key })

        val merged = mergeXRayCastCandidates(
            titleCast = localCast,
            episodeCast = emptyList(),
            episodeGuestStars = extra,
            maxCandidates = 30,
        )
        val items = buildPauseOverlayCastItems(
            titleCast = localCast,
            candidatePool = merged,
            sceneMatches = matches,
            limit = 6,
        )
        assertEquals(3, items.size)
        assertEquals("Josh Radnor", items[0].name)
        assertTrue(items[0].inScene)
        assertEquals("https://local/ted.jpg", items[0].photo)
        assertEquals("Lyndsy Fonseca", items[1].name)
        assertTrue(items[1].inScene)
        assertEquals("https://srv/daughter.jpg", items[1].photo)
        assertEquals("Cobie Smulders", items[2].name)
        assertFalse(items[2].inScene)
    }

    @Test
    fun encodeFrameToJpegProducesValidJpegBytes() {
        val width = 64
        val height = 36
        val rgba = ByteArray(width * height * 4) { idx ->
            when (idx % 4) {
                0 -> 0x90.toByte()
                1 -> 0x60.toByte()
                2 -> 0x40.toByte()
                else -> 0xFF.toByte()
            }
        }
        val jpeg = PlayerXRayRecognizer.encodeFrameToJpeg(CapturedVideoFrame(width, height, rgba))
        assertNotNull(jpeg)
        assertTrue(jpeg.size > 100, "Expected non-trivial JPEG payload, got ${jpeg.size} bytes")
        assertEquals(0xFF.toByte(), jpeg[0])
        assertEquals(0xD8.toByte(), jpeg[1])
    }

    @Test
    fun malformedSpotsAnd200InvalidJsonHandleSafelyAndFailOver() = runBlocking {
        var clockMs = 1_000L
        val calledUrls = mutableListOf<String>()
        val client = XRayApiClient(
            servers = listOf("https://primary.test/api/k", "https://backup.test/api/k"),
            now = { clockMs },
            postRaw = { url, _ ->
                calledUrls += url
                when (url) {
                    "https://primary.test/api/k/cast" -> 200 to """
                        {
                          "title": "p-tok",
                          "people": [{"name": "Actor A"}],
                          "spots": [
                            [1320, {"bad": "object"}, ["Actor A"], 1],
                            [1320, 42.0, ["Actor A"], 1]
                          ]
                        }
                    """.trimIndent()
                    "https://primary.test/api/k/look" -> 200 to "<html>proxy error</html>"
                    "https://backup.test/api/k/cast" -> 200 to """{"title":"b-tok","people":[]}"""
                    "https://backup.test/api/k/look" -> 200 to """{"people":[{"name":"Actor A","sure":true}],"faces":1,"more":false}"""
                    else -> 500 to ""
                }
            },
        )
        val cast = assertNotNull(client.cast(sampleTitle))
        assertEquals(listOf("Actor A"), cast.near(42.0).map { it.name })

        // Primary returns 200 with invalid JSON -> cools down primary and fails over to backup.
        val look = assertNotNull(client.look(sampleTitle, cast, byteArrayOf(1, 2, 3), 42.0))
        assertEquals("https://backup.test/api/k", look.cast.server)
        assertEquals(listOf("Actor A"), look.people.map { it.name })
    }

    @Test
    fun cast429StopsWithoutHammeringBackupAndAllCooledDownSkipsRequests() = runBlocking {
        var clockMs = 1_000L
        val calledUrls = mutableListOf<String>()
        val client429 = XRayApiClient(
            servers = listOf("https://primary.test/api/k", "https://backup.test/api/k"),
            now = { clockMs },
            postRaw = { url, _ ->
                calledUrls += url
                429 to "rate limited"
            },
        )
        assertNull(client429.cast(sampleTitle))
        assertEquals(listOf("https://primary.test/api/k/cast"), calledUrls)

        calledUrls.clear()
        val client503 = XRayApiClient(
            servers = listOf("https://primary.test/api/k", "https://backup.test/api/k"),
            now = { clockMs },
            postRaw = { url, _ ->
                calledUrls += url
                503 to "down"
            },
        )
        assertNull(client503.cast(sampleTitle))
        assertEquals(2, calledUrls.size)
        calledUrls.clear()
        // Both servers are in cooldown -> second call skips network completely.
        clockMs += 5_000L
        assertNull(client503.cast(sampleTitle))
        assertTrue(calledUrls.isEmpty())
    }

    @Test
    fun ensembleEpisodeDoesNotTruncateOnlineExtraCastMatches() {
        val ensembleEpisodeCast = (1..30).map { idx ->
            MetaPerson(name = "Regular $idx", role = "Role $idx", tmdbId = 100 + idx)
        }
        val extraActor = MetaPerson(name = "Guest Cameo", role = "Cameo", photo = "https://srv/cameo.jpg")
        val candidates = mergeXRayCastCandidates(
            titleCast = ensembleEpisodeCast,
            episodeCast = listOf(extraActor) + ensembleEpisodeCast,
            episodeGuestStars = emptyList(),
            maxCandidates = maxOf(28, 28 + 1),
        )
        val items = buildPauseOverlayCastItems(
            titleCast = ensembleEpisodeCast,
            candidatePool = candidates,
            sceneMatches = listOf(XRayCastMatch(key = xrayCastKey(extraActor), score = 1.0f)),
            limit = 6,
        )
        assertEquals("Guest Cameo", items.first().name)
        assertTrue(items.first().inScene)
    }
}
