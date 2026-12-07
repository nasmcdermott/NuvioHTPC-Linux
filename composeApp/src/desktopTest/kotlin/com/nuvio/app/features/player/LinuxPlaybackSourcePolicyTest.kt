package com.nuvio.app.features.player

import com.nuvio.app.core.ui.isNetworkShareAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * fork:linux - a Linux local file has no drive letter: upstream's Dec 5 checks would otherwise refuse
 * downloads, the local library, cached subtitles and local artwork. Shares and mpv's own protocols
 * stay refused.
 */
class LinuxPlaybackSourcePolicyTest {
    private var saved = false
    private val allowed = PlaybackSourcePolicy.Verdict.Allowed
    private val noRoots = emptyList<String>()

    @BeforeTest
    fun posixHost() {
        saved = PlaybackSourcePolicy.posixLocalPaths
        PlaybackSourcePolicy.posixLocalPaths = true
    }

    @AfterTest
    fun restore() {
        PlaybackSourcePolicy.posixLocalPaths = saved
    }

    @Test
    fun `rooted paths and their file URLs are local files`() {
        for (path in listOf("/home/me/Videos/a.mkv", "/home/me/.local/share/nuviohtpc/external-subtitles/0-en.srt")) {
            assertEquals(allowed, PlaybackSourcePolicy.check(path, noRoots), path)
            assertEquals(allowed, PlaybackSourcePolicy.checkInProcess(path, noRoots), path)
            assertFalse(PlaybackSourcePolicy.isUntrustedNetworkShare(path, noRoots), path)
        }
        for (url in listOf(
            "file:///home/me/a.mkv",
            "file:/home/me/a.mkv",
            "file://localhost/home/me/a.mkv",
            "file:///home/me/My%20Film.mkv",
        )) {
            assertEquals(allowed, PlaybackSourcePolicy.check(url, noRoots), url)
            assertEquals(allowed, PlaybackSourcePolicy.checkInProcess(url, noRoots), url)
            assertFalse(PlaybackSourcePolicy.isUntrustedNetworkShare(url, noRoots), url)
        }
        assertFalse(isNetworkShareAddress("file:///home/me/.cache/nuviohtpc/poster.jpg"))
        assertFalse(isNetworkShareAddress("/home/me/.cache/nuviohtpc/poster.jpg"))
    }

    @Test
    fun `shares, quotes and player protocols stay refused`() {
        for (source in listOf(
            "//host/share/a.mkv",
            "\\\\host\\share\\a.mkv",
            "/\\host\\share\\a.mkv",
            "file://host/share/a.mkv",
            "file:////host/share/a.mkv",
            "file:///%5C%5Chost%5Cshare%5Ca.mkv",
        )) {
            assertNotEquals(allowed, PlaybackSourcePolicy.check(source, noRoots), source)
            assertNotEquals(allowed, PlaybackSourcePolicy.checkInProcess(source, noRoots), source)
            assertTrue(PlaybackSourcePolicy.isUntrustedNetworkShare(source, noRoots), source)
        }
        for (source in listOf("edl://%10%/home/a.mkv", "lavfi://color", "ytdl://abc")) {
            assertNotEquals(allowed, PlaybackSourcePolicy.checkInProcess(source, noRoots), source)
        }
        assertNotEquals(allowed, PlaybackSourcePolicy.check("/home/me/\"a.mkv", noRoots))
    }

    @Test
    fun `a downloaded subtitle reaches the external player`() {
        val cached = SubtitleInput(
            url = "/home/me/.local/share/nuviohtpc/external-subtitles/0-en.srt",
            name = "English",
            lang = "en",
            sourceUrl = "https://subs.example/en.srt",
        )
        assertTrue(isAllowedExternalSubtitle(cached, noRoots))
        assertFalse(isAllowedExternalSubtitle(cached.copy(url = "\\\\host\\share\\en.srt"), noRoots))
    }
}
