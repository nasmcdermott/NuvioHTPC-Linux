package com.nuvio.app.features.recommendationsfeed

import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * The HTTP transport (spec §1.2): one GET, open CORS, the exact pinned path, and per-feed error
 * isolation handled consumer-side (a non-200 is a skipped feed, so the server only has to be
 * honest about its own).
 */
class WatchNextFeedServerTest {

    @AfterTest
    fun tearDown() {
        WatchNextFeedServer.stop()
        WatchNextFeedServer.currentJson = null
    }

    @Test
    fun `serves the pinned path with open CORS and conformant json`() {
        WatchNextFeedServer.currentJson =
            """{"spec":"watch-next","version":1,"updatedAtMs":1,"cards":[]}"""
        val port = WatchNextFeedServer.start(portRangeStart = 11570)

        assertTrue(port > 0)
        val connection = URI.create("http://127.0.0.1:$port/v1/watch-next.json")
            .toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        assertEquals(200, connection.responseCode)
        assertEquals("*", connection.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue(connection.getHeaderField("Content-Type").startsWith("application/json"))
        val body = connection.inputStream.readBytes().toString(Charsets.UTF_8)
        val document = WatchNextFeedJson.decodeFromString<WatchNextFeedDocument>(body)
        assertEquals(0, document.cards.size)
    }

    @Test
    fun `serves an empty conformant feed before the first publish`() {
        val port = WatchNextFeedServer.start(portRangeStart = 11580)
        val body = URI.create("http://127.0.0.1:$port/v1/watch-next.json")
            .toURL().openStream().readBytes().toString(Charsets.UTF_8)
        val document = WatchNextFeedJson.decodeFromString<WatchNextFeedDocument>(body)
        assertEquals(0, document.cards.size)
    }

    @Test
    fun `other paths answer 404 with CORS intact`() {
        val port = WatchNextFeedServer.start(portRangeStart = 11590)
        val connection = URI.create("http://127.0.0.1:$port/something-else")
            .toURL().openConnection() as HttpURLConnection
        assertEquals(404, connection.responseCode)
        assertEquals("*", connection.getHeaderField("Access-Control-Allow-Origin"))
        assertNull(connection.errorStream?.readBytes()?.takeIf { it.isNotEmpty() })
    }

    @Test
    fun `a busy port walks to the next candidate`() {
        val first = WatchNextFeedServer.start(portRangeStart = 11600)
        val second = WatchNextFeedServer.start(portRangeStart = 11600)
        assertTrue(first > 0)
        assertTrue(second > first)
        WatchNextFeedServer.stop()
    }
}
