package com.nuvio.app.features.player

import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.details.MetaPerson
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** What is playing. For an episode: the show's own IMDb/TMDB IDs with season and episode. */
internal data class XRayApiTitle(
    val imdb: String?,
    val tmdb: Int?,
    val season: Int?,
    val episode: Int?,
    val lengthSeconds: Double,
) {
    val hasExternalId: Boolean
        get() = !imdb.isNullOrBlank() || (tmdb != null && tmdb > 0)
}

@Serializable
internal data class XRayApiPerson(
    val name: String,
    val role: String = "",
    val photo: String = "",
    /** `false` means uncertain match. */
    val sure: Boolean = true,
    /** Face box: `[left, top, width, height]` in thousandths of the frame. */
    val box: List<Int> = emptyList(),
)

/**
 * Full cast returned by `POST /cast` along with previously spotted timestamps ([spots]).
 * [title] is an opaque token bound to [server].
 */
internal class XRayApiCast(
    val server: String,
    val title: String,
    val people: List<XRayApiPerson>,
    private val spots: List<Pair<Double, List<String>>>,
    val tmdb: Boolean,
    val voices: Boolean = false,
) {
    /**
     * Cast members previously spotted within 5 seconds of [second], closest first.
     * Lets the pause overlay populate immediately without sending a frame.
     */
    fun near(second: Double): List<XRayApiPerson> {
        if (voices || spots.isEmpty() || people.isEmpty()) return emptyList()
        val byName = LinkedHashMap<String, XRayApiPerson>(people.size)
        for (person in people) {
            val clean = person.name.trim()
            if (clean.isNotEmpty()) {
                byName.putIfAbsent(clean.lowercase(), person)
            }
        }
        return spots
            .filter { (at, _) -> abs(at - second) <= 5.0 }
            .sortedBy { (at, _) -> abs(at - second) }
            .flatMap { (_, names) -> names }
            .map { it.trim().lowercase() }
            .distinct()
            .mapNotNull(byName::get)
    }
}

/**
 * Recognition result from `POST /look`.
 * When [more] is true, the server is still building face embeddings for a cold title and
 * the caller may retry with the same JPEG after a short delay.
 */
internal data class XRayApiLook(
    val cast: XRayApiCast,
    val people: List<XRayApiPerson>,
    val faces: Int,
    val more: Boolean,
)

internal typealias XRayApiPost = suspend (url: String, body: String) -> Pair<Int, String>?

/**
 * Client for Slokker's X-Ray recognition API (`POST /cast` + `POST /look`) with primary/backup
 * failover, 60-second unhealthy-host cooldown, and automatic 404 re-cast recovery.
 */
internal class XRayApiClient(
    private val servers: List<String>,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val postRaw: XRayApiPost = defaultPostRaw,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cooldownMutex = Mutex()
    private val restsUntil = mutableMapOf<String, Long>()

    @Serializable
    private class CastAnswer(
        val title: String = "",
        val people: List<XRayApiPerson> = emptyList(),
        val spots: List<JsonArray> = emptyList(),
        val tmdb: Boolean = false,
        val voices: Boolean = false,
    )

    @Serializable
    private class LookAnswer(
        val people: List<XRayApiPerson> = emptyList(),
        val faces: Int = 0,
        val more: Boolean = false,
    )

    private sealed interface CastResult {
        data class Ok(val cast: XRayApiCast) : CastResult
        data object RateLimited : CastResult
        data object Failed : CastResult
    }

    /** Asks the server for cast + cached spots when playback starts so it can warm up. */
    suspend fun cast(title: XRayApiTitle): XRayApiCast? {
        if (servers.isEmpty() || !title.hasExternalId) return null
        for (server in inOrder()) {
            when (val res = castFrom(server, title)) {
                is CastResult.Ok -> return res.cast
                CastResult.RateLimited -> return null
                CastResult.Failed -> continue
            }
        }
        return null
    }

    /** Identifies actors in [jpeg] captured at [second]. Only call on explicit user action. */
    suspend fun look(
        title: XRayApiTitle,
        cast: XRayApiCast,
        jpeg: ByteArray,
        second: Double,
    ): XRayApiLook? {
        if (servers.isEmpty() || jpeg.isEmpty() || !title.hasExternalId) return null
        for (server in inOrder(cast.server)) {
            var known = if (server == cast.server) {
                cast
            } else {
                when (val res = castFrom(server, title)) {
                    is CastResult.Ok -> res.cast
                    CastResult.RateLimited -> return null
                    CastResult.Failed -> continue
                }
            }
            var answer = lookAt(known, jpeg, second, title) ?: continue
            if (answer.first == 404) {
                // Server evicted the title token (e.g. after restart): re-register cast once.
                known = when (val res = castFrom(server, title)) {
                    is CastResult.Ok -> res.cast
                    CastResult.RateLimited -> return null
                    CastResult.Failed -> continue
                }
                answer = lookAt(known, jpeg, second, title) ?: continue
            }
            if (answer.first != 200) return null
            val told = runCatching { json.decodeFromString<LookAnswer>(answer.second) }.getOrNull()
            if (told == null) {
                coolDown(server)
                continue
            }
            return XRayApiLook(known, told.people, told.faces, told.more)
        }
        return null
    }

    private suspend fun castFrom(server: String, title: XRayApiTitle): CastResult {
        val body = buildJsonObject {
            putJsonObject("ids") {
                title.imdb?.takeIf { it.isNotBlank() }?.let { put("Imdb", it) }
                title.tmdb?.takeIf { it > 0 }?.let { put("Tmdb", it.toString()) }
            }
            if (title.episode != null) {
                put("season", title.season ?: 1)
                put("episode", title.episode)
            }
            put("length", title.lengthSeconds)
        }
        val (status, text) = post(server, "/cast", body) ?: return CastResult.Failed
        if (status == 429) return CastResult.RateLimited
        if (status != 200) return CastResult.Failed
        val told = runCatching { json.decodeFromString<CastAnswer>(text) }.getOrNull()
        if (told == null || told.title.isBlank()) {
            coolDown(server)
            return CastResult.Failed
        }
        val spots = told.spots.mapNotNull { entry ->
            if (entry.size < 3) return@mapNotNull null
            val at = runCatching { entry[1].jsonPrimitive.doubleOrNull }.getOrNull() ?: return@mapNotNull null
            val names = runCatching {
                entry[2].jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
            }.getOrNull().orEmpty()
            if (names.isEmpty()) null else at to names
        }
        return CastResult.Ok(
            XRayApiCast(
                server = server,
                title = told.title,
                people = told.people,
                spots = spots,
                tmdb = told.tmdb,
                voices = told.voices,
            ),
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun lookAt(
        cast: XRayApiCast,
        jpeg: ByteArray,
        second: Double,
        title: XRayApiTitle,
    ): Pair<Int, String>? = post(
        server = cast.server,
        path = "/look",
        body = buildJsonObject {
            put("title", cast.title)
            put("image", Base64.encode(jpeg))
            put("at", second)
            put("length", title.lengthSeconds)
        },
    )

    private suspend fun post(server: String, path: String, body: JsonObject): Pair<Int, String>? {
        val result = try {
            postRaw(server.trimEnd('/') + path, body.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (result != null && result.first in HANDLED_HTTP_STATUSES) {
            return result
        }
        coolDown(server)
        return null
    }

    private suspend fun coolDown(server: String) {
        cooldownMutex.withLock {
            restsUntil[server] = now() + SERVER_COOLDOWN_MS
        }
    }

    private suspend fun inOrder(first: String? = null): List<String> {
        val currentMs = now()
        val healthy = cooldownMutex.withLock {
            servers.filter { (restsUntil[it] ?: 0L) <= currentMs }
        }
        return healthy.sortedBy { it != first }
    }

    companion object {
        private val HANDLED_HTTP_STATUSES = setOf(200, 400, 404, 429)
        private const val SERVER_COOLDOWN_MS = 60_000L

        private val defaultPostRaw: XRayApiPost = { url, body ->
            val response = httpRequestRaw(
                method = "POST",
                url = url,
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                body = body,
                callTimeoutMs = 20_000L,
                connectTimeoutMs = 4_000L,
            )
            response.status to response.body
        }
    }
}

/** Shared runtime entry point backed by [XRayConfig.SERVERS] from `local.properties`. */
internal object OnlineXRayService {
    val servers: List<String> by lazy {
        parseXRayServerUrls(XRayConfig.SERVERS)
    }

    val isConfigured: Boolean
        get() = servers.isNotEmpty()

    val client: XRayApiClient by lazy {
        XRayApiClient(servers = servers)
    }
}

internal fun parseXRayServerUrls(raw: String): List<String> =
    raw.split(",")
        .map { it.trim().trimEnd('/') }
        .filter { it.startsWith("https://") || it.startsWith("http://") }
        .distinct()

/**
 * Converts recognized [XRayApiPerson] entries into [XRayCastMatch] scores and any extra
 * [MetaPerson] entries not already present in [localCandidates].
 *
 * Matching existing [localCandidates] by normalized name keeps their `tmdb:` cast key and
 * high-resolution local portraits (preventing duplicate cards in the pause overlay), while still
 * allowing deeper server-only cast members to surface under "In scene".
 */
internal fun mapOnlineXRayPeopleToSceneMatches(
    apiPeople: List<XRayApiPerson>,
    localCandidates: List<MetaPerson>,
    apiCastPeople: List<XRayApiPerson> = emptyList(),
): Pair<List<XRayCastMatch>, List<MetaPerson>> {
    val localByName = LinkedHashMap<String, MetaPerson>(localCandidates.size)
    for (person in localCandidates) {
        val norm = person.name.trim().lowercase()
        if (norm.isNotEmpty()) localByName.putIfAbsent(norm, person)
    }
    val castPhotoByName = HashMap<String, XRayApiPerson>(apiCastPeople.size)
    for (person in apiCastPeople) {
        val norm = person.name.trim().lowercase()
        if (norm.isNotEmpty()) castPhotoByName.putIfAbsent(norm, person)
    }

    val seenKeys = HashSet<String>()
    val matches = ArrayList<XRayCastMatch>(apiPeople.size)
    val extraCandidates = ArrayList<MetaPerson>()

    apiPeople.forEachIndexed { index, person ->
        if (!person.sure) return@forEachIndexed
        val cleanName = person.name.trim()
        if (cleanName.isEmpty()) return@forEachIndexed
        val norm = cleanName.lowercase()
        val local = localByName[norm]
        val castFallback = castPhotoByName[norm]
        val resolvedRole = person.role.trim().takeIf { it.isNotEmpty() }
            ?: castFallback?.role?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedPhoto = person.photo.trim().takeIf { it.isNotEmpty() }
            ?: castFallback?.photo?.trim()?.takeIf { it.isNotEmpty() }

        val targetPerson = if (local != null) {
            local.copy(
                role = local.role?.takeIf { it.isNotBlank() } ?: resolvedRole,
                photo = local.photo?.takeIf { it.isNotBlank() } ?: resolvedPhoto,
            )
        } else {
            MetaPerson(
                name = cleanName,
                role = resolvedRole,
                photo = resolvedPhoto,
            )
        }
        val key = xrayCastKey(targetPerson)
        if (!seenKeys.add(key)) return@forEachIndexed
        extraCandidates += targetPerson
        matches += XRayCastMatch(
            key = key,
            score = (1.0f - index * 0.001f).coerceAtLeast(0.5f),
        )
    }

    return matches to extraCandidates
}
