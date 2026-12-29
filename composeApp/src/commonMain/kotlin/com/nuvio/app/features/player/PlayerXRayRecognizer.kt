package com.nuvio.app.features.player

import com.nuvio.app.features.details.MetaPerson

/**
 * A cast member recognized in the currently paused video frame.
 *
 * [key] matches [xrayCastKey] for the corresponding [MetaPerson].
 */
internal data class XRayCastMatch(
    val key: String,
    val score: Float,
)

/**
 * Stable identifier for matching cast members across episode credits, embeddings and HUD items.
 */
internal fun xrayCastKey(person: MetaPerson): String {
    val tmdbId = person.tmdbId
    if (tmdbId != null && tmdbId > 0) return "tmdb:$tmdbId"
    return "name:${person.name.trim().lowercase()}"
}

/**
 * Merges title-level cast with episode-specific cast / guest stars into one deduplicated pool,
 * keeping existing entries' richer fields (such as TVDB [MetaPerson.characterImage]) while filling
 * missing roles or photos from the other source.
 */
internal fun mergeXRayCastCandidates(
    titleCast: List<MetaPerson>,
    episodeCast: List<MetaPerson>,
    episodeGuestStars: List<MetaPerson>,
    maxCandidates: Int = 28,
): List<MetaPerson> {
    val merged = LinkedHashMap<String, MetaPerson>()
    fun addOrMerge(person: MetaPerson) {
        val cleanName = person.name.trim()
        if (cleanName.isBlank()) return
        val key = xrayCastKey(person)
        val existing = merged[key]
        if (existing == null) {
            merged[key] = person.copy(name = cleanName)
        } else {
            merged[key] = existing.copy(
                role = existing.role?.takeIf { it.isNotBlank() } ?: person.role?.takeIf { it.isNotBlank() },
                photo = existing.photo?.takeIf { it.isNotBlank() } ?: person.photo?.takeIf { it.isNotBlank() },
                tmdbId = existing.tmdbId ?: person.tmdbId,
                characterImage = existing.characterImage?.takeIf { it.isNotBlank() }
                    ?: person.characterImage?.takeIf { it.isNotBlank() },
            )
        }
    }
    // Episode guest stars + episode cast first so single-episode actors aren't dropped by the cap.
    episodeCast.forEach(::addOrMerge)
    episodeGuestStars.forEach(::addOrMerge)
    titleCast.forEach(::addOrMerge)
    return merged.values.take(maxCandidates)
}

/**
 * Builds the pause-overlay cast list, floating any actors detected in the current scene to the
 * front (marked `inScene = true`) while keeping the rest of the cast in normal billing order.
 */
internal fun buildPauseOverlayCastItems(
    titleCast: List<MetaPerson>,
    candidatePool: List<MetaPerson>,
    sceneMatches: List<XRayCastMatch>,
    limit: Int,
): List<PlayerControlCastItem> {
    val byKey = LinkedHashMap<String, MetaPerson>()
    candidatePool.forEach { person ->
        if (person.name.isNotBlank()) byKey.putIfAbsent(xrayCastKey(person), person)
    }
    titleCast.forEach { person ->
        if (person.name.isNotBlank()) byKey.putIfAbsent(xrayCastKey(person), person)
    }
    if (byKey.isEmpty()) return emptyList()

    val matchedKeys = LinkedHashSet<String>()
    val result = ArrayList<PlayerControlCastItem>(limit)

    for (match in sceneMatches.sortedByDescending { it.score }) {
        val person = byKey[match.key] ?: continue
        if (!matchedKeys.add(match.key)) continue
        result += PlayerControlCastItem(
            name = person.name,
            role = person.role.orEmpty(),
            photo = person.photo.orEmpty(),
            inScene = true,
        )
        if (result.size >= limit) return result
    }

    // Fill remaining slots with normal billed cast (titleCast first, then any episode guest stars).
    val remainingOrder = buildList {
        addAll(titleCast)
        addAll(candidatePool)
    }
    for (person in remainingOrder) {
        if (person.name.isBlank()) continue
        val key = xrayCastKey(person)
        if (!matchedKeys.add(key)) continue
        result += PlayerControlCastItem(
            name = person.name,
            role = person.role.orEmpty(),
            photo = person.photo.orEmpty(),
            inScene = false,
        )
        if (result.size >= limit) break
    }
    return result
}

/**
 * Pure closed-set bipartite matcher between detected face embeddings and cast reference embeddings.
 *
 * Each detected face is matched to at most one cast member and each cast member to at most one
 * face. In multi-face / crowd scenes (`faceEmbeddings.size >= 4`), many detected faces belong to
 * uncredited extras not in the cast gallery, so the matcher applies a stricter floor and margin
 * than on intimate 1–2 person shots to keep false positives out of the "In scene" row.
 */
internal fun matchFaceEmbeddingsToCast(
    faceEmbeddings: List<FloatArray>,
    castGallery: Map<String, List<FloatArray>>,
    minThreshold: Float = 0.38f,
    confidentThreshold: Float = 0.45f,
    borderlineMargin: Float = 0.065f,
    intimateMinThreshold: Float = 0.34f,
    intimateMargin: Float = 0.075f,
): List<XRayCastMatch> = matchFaceViewsToCast(
    faceEmbeddingSets = faceEmbeddings.map(::listOf),
    castGallery = castGallery,
    minThreshold = minThreshold,
    confidentThreshold = confidentThreshold,
    borderlineMargin = borderlineMargin,
    intimateMinThreshold = intimateMinThreshold,
    intimateMargin = intimateMargin,
)

/**
 * Multi-view closed-set bipartite matcher where each detected face may carry multiple normalized
 * embeddings (e.g. raw + shadow-lifted exposures), taking the strongest cosine similarity across
 * views and actor reference portraits.
 */
internal fun matchFaceViewsToCast(
    faceEmbeddingSets: List<List<FloatArray>>,
    castGallery: Map<String, List<FloatArray>>,
    minThreshold: Float = 0.38f,
    confidentThreshold: Float = 0.45f,
    borderlineMargin: Float = 0.065f,
    intimateMinThreshold: Float = 0.34f,
    intimateMargin: Float = 0.075f,
): List<XRayCastMatch> {
    if (faceEmbeddingSets.isEmpty() || castGallery.isEmpty()) return emptyList()

    data class PairScore(val faceIndex: Int, val castKey: String, val score: Float)

    val isIntimateShot = faceEmbeddingSets.size <= 2
    val effectiveFloor = if (isIntimateShot) minOf(minThreshold, intimateMinThreshold) else minThreshold
    val marginEps = 1e-4f
    val candidates = ArrayList<PairScore>()
    for ((faceIndex, faceViews) in faceEmbeddingSets.withIndex()) {
        if (faceViews.isEmpty()) continue
        var bestKey: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var secondBestScore = Float.NEGATIVE_INFINITY
        val perFace = ArrayList<PairScore>(castGallery.size)

        for ((castKey, refs) in castGallery) {
            var maxSim = Float.NEGATIVE_INFINITY
            for (faceVec in faceViews) {
                for (refVec in refs) {
                    val sim = cosineSimilarityUnit(faceVec, refVec)
                    if (sim > maxSim) maxSim = sim
                }
            }
            if (maxSim >= effectiveFloor) {
                perFace += PairScore(faceIndex, castKey, maxSim)
            }
            if (maxSim > bestScore) {
                secondBestScore = bestScore
                bestScore = maxSim
                bestKey = castKey
            } else if (maxSim > secondBestScore) {
                secondBestScore = maxSim
            }
        }

        if (bestKey == null || bestScore < effectiveFloor) continue
        val margin = if (secondBestScore == Float.NEGATIVE_INFINITY) Float.POSITIVE_INFINITY else bestScore - secondBestScore
        val accepted = when {
            bestScore >= confidentThreshold -> true
            bestScore >= minThreshold -> margin + marginEps >= borderlineMargin
            isIntimateShot && bestScore >= intimateMinThreshold -> margin + marginEps >= intimateMargin
            else -> false
        }
        if (!accepted) continue

        for (pair in perFace) {
            if (pair.score >= confidentThreshold || pair.castKey == bestKey) {
                candidates += pair
            }
        }
    }

    candidates.sortByDescending { it.score }
    val usedFaces = HashSet<Int>()
    val usedCast = HashSet<String>()
    val matches = ArrayList<XRayCastMatch>()
    for (candidate in candidates) {
        if (candidate.faceIndex in usedFaces || candidate.castKey in usedCast) continue
        usedFaces += candidate.faceIndex
        usedCast += candidate.castKey
        matches += XRayCastMatch(key = candidate.castKey, score = candidate.score)
    }
    return matches
}

internal fun cosineSimilarityUnit(a: FloatArray, b: FloatArray): Float {
    val len = minOf(a.size, b.size)
    var dot = 0f
    for (i in 0 until len) dot += a[i] * b[i]
    return dot
}

/**
 * On-demand pause-frame face recognition (Amazon X-Ray style "In Scene" cast matching).
 *
 * Desktop implements this with the bundled YuNet face detector (5-point landmarks) and SFace
 * recognition model on ONNX Runtime; non-desktop platforms no-op.
 */
internal expect object PlayerXRayRecognizer {
    val isSupported: Boolean

    /** Clears per-playback-session self-enrolled embeddings when switching titles/episodes. */
    fun resetSession(sessionKey: String)

    /**
     * Detects faces in [frame] and matches them against [cast] portraits.
     * Runs off the main thread; returns an empty list when models are unavailable or no cast
     * faces match above threshold.
     */
    suspend fun identifyCastInFrame(
        sessionKey: String,
        frame: CapturedVideoFrame,
        cast: List<MetaPerson>,
    ): List<XRayCastMatch>

    /** Encodes a captured RGBA video frame to JPEG bytes for online X-Ray recognition. */
    fun encodeFrameToJpeg(
        frame: CapturedVideoFrame,
        quality: Int = 85,
    ): ByteArray?
}
