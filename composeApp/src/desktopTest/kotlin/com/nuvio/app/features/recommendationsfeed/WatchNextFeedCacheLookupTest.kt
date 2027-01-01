package com.nuvio.app.features.recommendationsfeed

import com.nuvio.app.features.details.LightweightMetaDiskCache
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/*
 * The feed's free warm-cache path. The app's hero/artwork prewarm files lightweight records under
 * `type:id:tmdb`; addon-mode callers file under `type:id:addon`. The old reader only tried
 * `:addon`, so live feeds missed every warm `:tmdb` record even though it held the summary. The
 * settings fingerprint must still gate hits (a stale-context record is not a hit).
 */
class WatchNextFeedCacheLookupTest {

    @Test
    fun `request keys cover both cache families in preference order`() {
        assertEquals(
            listOf("series:tt1:tmdb", "series:tt1:addon"),
            MetaDetailsRepository.lightweightFeedRequestKeys("series", "tt1", preferTmdbImages = true),
        )
        assertEquals(
            listOf("series:tt1:addon", "series:tt1:tmdb"),
            MetaDetailsRepository.lightweightFeedRequestKeys("series", "tt1", preferTmdbImages = false),
        )
    }

    @Test
    fun `warm tmdb entry answers the feed lookup and a stale context is rejected`() = runBlocking {
        val id = "tt90000001"
        val context = MetaDetailsRepository.lightweightDiskContext()
        val warm = MetaDetails(
            id = id,
            type = "series",
            name = "Warm Show",
            description = "Warm synopsis",
            genres = listOf("Drama"),
            releaseInfo = "2022–",
            logo = "warm-logo",
        )
        LightweightMetaDiskCache.put("series:$id:tmdb", context, warm)
        try {
            val hit = MetaDetailsRepository.cachedLightweightMetaForFeed(type = "series", id = id)
            assertEquals("Warm synopsis", hit?.description)
            assertEquals(listOf("Drama"), hit?.genres)
            assertEquals("2022–", hit?.releaseInfo)

            val staleId = "tt90000002"
            val stale = warm.copy(id = staleId, description = "Stale synopsis")
            LightweightMetaDiskCache.put("series:$staleId:addon", "stale-context", stale)
            assertNull(
                MetaDetailsRepository.cachedLightweightMetaForFeed(type = "series", id = staleId),
                "a record from another settings context must still be a miss",
            )
        } finally {
            LightweightMetaDiskCache.clear()
        }
    }

    @Test
    fun `a logo-only preferred entry does not hide a richer fallback entry`() = runBlocking {
        val id = "tt90000003"
        val context = MetaDetailsRepository.lightweightDiskContext()
        LightweightMetaDiskCache.put(
            "series:$id:tmdb",
            context,
            MetaDetails(id = id, type = "series", name = "Show", logo = "only-logo"),
        )
        LightweightMetaDiskCache.put(
            "series:$id:addon",
            context,
            MetaDetails(
                id = id,
                type = "series",
                name = "Show",
                description = "Addon synopsis",
                genres = listOf("Drama"),
                releaseInfo = "2021",
            ),
        )
        try {
            val hit = MetaDetailsRepository.cachedLightweightMetaForFeed(type = "series", id = id)
            assertEquals("Addon synopsis", hit?.description)
            assertEquals(listOf("Drama"), hit?.genres)
        } finally {
            LightweightMetaDiskCache.clear()
        }
    }
}
