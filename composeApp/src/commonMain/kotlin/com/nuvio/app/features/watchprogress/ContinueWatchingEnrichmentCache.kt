package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.storage.ProfileScopedKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class CachedNextUpItem(
    val contentId: String,
    val contentType: String,
    val name: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val videoId: String,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val episodeThumbnail: String? = null,
    val pauseDescription: String? = null,
    val released: String? = null,
    val hasAired: Boolean = true,
    val lastWatched: Long,
    val sortTimestamp: Long,
    val seedSeason: Int? = null,
    val seedEpisode: Int? = null,
    val isReleaseAlert: Boolean = false,
    val isNewSeasonRelease: Boolean = false,
)

@Serializable
data class CachedInProgressItem(
    val contentId: String,
    val contentType: String,
    val name: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val videoId: String,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val episodeThumbnail: String? = null,
    val pauseDescription: String? = null,
    val position: Long,
    val duration: Long,
    val lastWatched: Long,
    val progressPercent: Float? = null,
)

/** The row aggregate's per-entry capture, shared by the two savers: HomeScreen's row-effects
 *  save (the authority for nextUp resolution and the UI's own filters) and the point-of-truth
 *  refresher that persists on every progress commit (quit-from-player, deep-link playback and
 *  crashes never render Home). */
internal fun WatchProgressEntry.toCachedInProgressItem() = CachedInProgressItem(
    contentId = parentMetaId,
    contentType = contentType,
    name = title,
    poster = poster,
    backdrop = background,
    logo = logo,
    videoId = videoId,
    season = seasonNumber,
    episode = episodeNumber,
    episodeTitle = episodeTitle,
    episodeThumbnail = episodeThumbnail,
    pauseDescription = pauseDescription,
    position = lastPositionMs,
    duration = durationMs,
    lastWatched = lastUpdatedEpochMs,
    progressPercent = progressPercent,
)

@Serializable
private data class CachedEnrichmentPayload(
    val nextUp: List<CachedNextUpItem> = emptyList(),
    val inProgress: List<CachedInProgressItem> = emptyList(),
)

internal object ContinueWatchingEnrichmentCache {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private const val storageKey = "cw_enrichment_cache"
    private const val artworkRefreshAtKey = "cw_artwork_refresh_at"
    internal const val DEFAULT_ARTWORK_REFRESH_COOLDOWN_MS = 6L * 60L * 60L * 1000L
    private var lastPayloadHash: Int? = null
    private val _cacheCleared = MutableStateFlow(0)
    val cacheCleared: StateFlow<Int> = _cacheCleared.asStateFlow()

    private val _artworkRefreshRequests = MutableStateFlow(0)

    /**
     * Bumped by the manual Continue Watching resync (or startup once [DEFAULT_ARTWORK_REFRESH_COOLDOWN_MS]
     * has elapsed). Home watches it to re-resolve Up Next cards whose artwork is still incomplete,
     * bypassing the meta LRU — an episode can gain a thumbnail hours after it airs, and the cached
     * card would otherwise keep the blank one until the seed changes.
     */
    val artworkRefreshRequests: StateFlow<Int> = _artworkRefreshRequests.asStateFlow()

    fun requestArtworkRefresh(nowEpochMs: Long = WatchProgressClock.nowEpochMs()) {
        ContinueWatchingEnrichmentStorage.savePayload(
            ProfileScopedKey.of(artworkRefreshAtKey),
            nowEpochMs.toString(),
        )
        _artworkRefreshRequests.value += 1
    }

    /**
     * Requests a Continue Watching artwork refresh only when at least [cooldownMs] has elapsed
     * since the last refresh for this profile (or if never refreshed). Avoids re-fetching fresh
     * episode thumbnails on every rapid restart while still picking up newly published stills.
     */
    fun requestArtworkRefreshIfDue(
        cooldownMs: Long = DEFAULT_ARTWORK_REFRESH_COOLDOWN_MS,
        nowEpochMs: Long = WatchProgressClock.nowEpochMs(),
    ): Boolean {
        val lastRefresh = ContinueWatchingEnrichmentStorage
            .loadPayload(ProfileScopedKey.of(artworkRefreshAtKey))
            ?.toLongOrNull()
        if (lastRefresh != null && nowEpochMs >= lastRefresh && nowEpochMs - lastRefresh < cooldownMs) {
            return false
        }
        requestArtworkRefresh(nowEpochMs)
        return true
    }

    fun getNextUpSnapshot(): List<CachedNextUpItem> =
        loadPayload()?.nextUp ?: emptyList()

    fun getInProgressSnapshot(): List<CachedInProgressItem> =
        loadPayload()?.inProgress ?: emptyList()

    fun getSnapshots(): Pair<List<CachedNextUpItem>, List<CachedInProgressItem>> {
        val payload = loadPayload()
        val nextUp = payload?.nextUp ?: emptyList()
        val inProgress = payload?.inProgress ?: emptyList()
        return nextUp to inProgress
    }

    fun saveSnapshots(
        nextUp: List<CachedNextUpItem>,
        inProgress: List<CachedInProgressItem>,
        force: Boolean = false,
    ) = synchronized(saveLock) {
        val payload = CachedEnrichmentPayload(nextUp = nextUp, inProgress = inProgress)
        val payloadHash = payload.hashCode()
        if (!force && lastPayloadHash == payloadHash) {
            return
        }

        val encoded = runCatching {
            json.encodeToString(payload)
        }.getOrNull() ?: return
        val key = ProfileScopedKey.of(storageKey)
        ContinueWatchingEnrichmentStorage.savePayload(key, encoded)
        lastPayloadHash = payloadHash
        warmed = key to payload
        snapshotVersionFlow.value += 1
    }

    // HomeScreen saves from the UI thread, the point-of-truth refresher from its own background
    // thread; the hash check and write must not interleave.
    private val saveLock = Any()

    private val snapshotVersionFlow = MutableStateFlow(0L)

    /** Bumped on every actually-changed snapshot save. The Watch-Next feed publisher collects
     *  this so its publishes follow exactly the saves the Home row performs — consuming the same
     *  aggregate the row renders instead of re-deriving one from raw progress entries. */
    val snapshotVersion: StateFlow<Long> = snapshotVersionFlow.asStateFlow()

    fun clearAll() = synchronized(saveLock) {
        NextUpNoCardCache.clear()
        ContinueWatchingEnrichmentStorage.removePayload(ProfileScopedKey.of(storageKey))
        ContinueWatchingEnrichmentStorage.removePayload(ProfileScopedKey.of(artworkRefreshAtKey))
        lastPayloadHash = null
        warmed = null
        _cacheCleared.value += 1
    }

    /**
     * The payload decoded ahead of Home, keyed by the profile-scoped key it was read under. Home
     * reads the snapshots during its first composition; reading cold there meant loading the
     * store's file and decoding the JSON on the UI thread (it showed up in a startup profile of
     * Home's first-composition freeze). [warm] does that during the profile warm-up instead; a
     * save or clear keeps it current.
     */
    @Volatile
    private var warmed: Pair<String, CachedEnrichmentPayload?>? = null

    /** Off the UI thread, before Home: see [warmed]. */
    fun warm() {
        val key = ProfileScopedKey.of(storageKey)
        warmed = key to decodeStored(key)
    }

    private fun loadPayload(): CachedEnrichmentPayload? {
        val key = ProfileScopedKey.of(storageKey)
        warmed?.let { (warmedKey, payload) -> if (warmedKey == key) return payload }
        return decodeStored(key)
    }

    private fun decodeStored(key: String): CachedEnrichmentPayload? {
        val raw = ContinueWatchingEnrichmentStorage.loadPayload(key)
            ?: return null
        return runCatching {
            json.decodeFromString<CachedEnrichmentPayload>(raw)
        }.getOrNull()?.also { payload ->
            lastPayloadHash = payload.hashCode()
        }
    }
}
