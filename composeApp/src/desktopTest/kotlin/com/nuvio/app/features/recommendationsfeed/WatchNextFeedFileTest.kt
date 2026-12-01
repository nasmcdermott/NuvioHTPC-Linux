package com.nuvio.app.features.recommendationsfeed

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/*
 * The drop-directory writer (spec §1.1): atomic in the way a directory-watching consumer needs —
 * it either sees the old complete file or the new complete file, and never a partial one.
 */
class WatchNextFeedFileTest {

    @Test
    fun `publish writes a complete document and leaves no temp residue`() {
        val directory = Files.createTempDirectory("watch-next-test")
        val document = WatchNextFeedDocument(
            updatedAtMs = 42L,
            cards = listOf(
                WatchNextCard(
                    id = "nuvio:tt0111166",
                    kind = "continue",
                    type = "movie",
                    title = "The Shawshank Redemption",
                    positionMs = 4210000L,
                    durationMs = 8520000L,
                    deepLink = "nuvio://play?type=movie&id=tt0111166",
                ),
            ),
        )

        val written = WatchNextFeedFile.publish(document, directory)

        assertEquals("nuvio.json", written.fileName.toString())
        assertTrue(Files.isRegularFile(written))
        val text = Files.readString(written)
        assertTrue(text.startsWith("{\"spec\":\"watch-next\",\"version\":1"))
        assertTrue(text.trimEnd().endsWith("}"))
        // Dotfiles and *.tmp* are invisible to consumers (§1.1); none may survive.
        assertEquals(
            listOf("nuvio.json"),
            Files.list(directory).use { paths -> paths.map { it.fileName.toString() }.sorted().toList() },
        )
    }

    @Test
    fun `republish replaces in place`() {
        val directory = Files.createTempDirectory("watch-next-test")
        val first = WatchNextFeedDocument(updatedAtMs = 1L)
        val second = WatchNextFeedDocument(updatedAtMs = 2L)

        WatchNextFeedFile.publish(first, directory)
        val written = WatchNextFeedFile.publish(second, directory)

        assertEquals(2L, WatchNextFeedJson.decodeFromString<WatchNextFeedDocument>(Files.readString(written)).updatedAtMs)
        assertFalse(Files.readString(written).contains("\"updatedAtMs\":1"))
    }

    @Test
    fun `default directory is the XDG state dir`() {
        assertEquals(
            "watch-next",
            WatchNextFeedFile.defaultDirectory(userHome = Files.createTempDirectory("home")).fileName.toString(),
        )
    }
}
