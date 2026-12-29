package com.nuvio.app.features.player

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import co.touchlab.kermit.Logger
import com.nuvio.app.core.build.PackagedResources
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.details.MetaPerson
import com.nuvio.app.features.home.components.OnnxRuntimeNatives
import com.nuvio.app.features.home.components.areaResample
import com.nuvio.app.features.tmdb.TmdbMetadataService
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

private val xrayLog = Logger.withTag("PlayerXRay")

/** A face detected by YuNet in source-image pixel coordinates, with 5 facial landmarks. */
internal data class DetectedFace(
    val score: Float,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    /** Five (x, y) pairs in source-image pixels: left eye, right eye, nose, left mouth, right mouth. */
    val landmarks: FloatArray,
)

/**
 * Desktop X-Ray face recognition: reuses `backdrop-framing/yunet.onnx` (with 5-point landmark
 * decoding) and `face-recognition/sface.onnx` (OpenCV Zoo SFace, Apache-2.0) on ONNX Runtime.
 *
 * Models load lazily on first pause and unload via [releaseIdleModels] so uninterrupted playback
 * pays zero CPU or RAM cost.
 */
internal actual object PlayerXRayRecognizer {
    actual val isSupported: Boolean = true

    /** Serialises ONNX inference so pause scans never pile up or compete for cores. */
    private val inferenceDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val portraitFetchSemaphore = Semaphore(PortraitFetchConcurrency)

    private val sessionLock = Any()
    private var activeSessionKey: String = ""
    private val sessionSelfEnrolled = HashMap<String, MutableList<FloatArray>>()

    private val embeddingMemory = object : LinkedHashMap<String, FloatArray?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray?>?) =
            size > MemoryEmbeddingEntries
    }

    private val personExtraPhotosMemory = object : LinkedHashMap<Int, List<String>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<String>>?) =
            size > 256
    }

    /** Loads ONNX Runtime, YuNet and SFace once (result cached). Useful for tests / self-checks. */
    fun modelsAvailable(): Boolean = XRayModels.modelsAvailable()

    internal fun areModelsLoaded(): Boolean = XRayModels.isLoaded()

    fun releaseIdleModels(
        nowMs: Long = XRayModels.clockMs(),
        idleMs: Long = DefaultModelIdleMs,
    ): Boolean = XRayModels.releaseIfIdle(nowMs = nowMs, idleMs = idleMs)

    actual fun resetSession(sessionKey: String) {
        synchronized(sessionLock) {
            if (activeSessionKey == sessionKey) return
            activeSessionKey = sessionKey
            sessionSelfEnrolled.clear()
        }
    }

    actual suspend fun identifyCastInFrame(
        sessionKey: String,
        frame: CapturedVideoFrame,
        cast: List<MetaPerson>,
    ): List<XRayCastMatch> {
        if (cast.isEmpty() || frame.width <= 0 || frame.height <= 0) return emptyList()
        resetSession(sessionKey)

        val startedNs = System.nanoTime()
        // 1) Detect & embed faces in the paused frame first (wide-shot tiled detection, 2-stage
        //    crop landmark refinement, adaptive low-light dual exposure, and tilted-head fallback).
        //    If there are no visible faces, skip portrait network work.
        val frameFaceViews = withContext(inferenceDispatcher) {
            val ctx = currentCoroutineContext()
            extractPausedFrameFaceViews(
                rgba = frame.rgba,
                width = frame.width,
                height = frame.height,
                maxFaces = MaxFrameFaces,
                checkCancelled = { ctx.ensureActive() },
            )
        }
        if (frameFaceViews.isEmpty()) {
            xrayLog.d { "No faces detected in ${frame.width}x${frame.height} paused frame" }
            return emptyList()
        }

        // 2) Resolve reference embeddings for the cast gallery (memory -> disk -> network + ONNX).
        val castGallery = buildCastGallery(sessionKey, cast)
        if (castGallery.isEmpty()) return emptyList()

        // 3) Closed-set 1-to-1 multi-view matching between detected faces and cast gallery.
        val matches = matchFaceViewsToCast(
            faceEmbeddingSets = frameFaceViews.map { it.second },
            castGallery = castGallery,
        )

        // 4) In-session self-enrollment: when a face matches strongly, remember its in-episode
        //    appearance (lighting, costume, beard, angle) for later pauses in the same session.
        if (matches.isNotEmpty()) {
            val bestByCast = matches.associateBy { it.key }
            for ((_, views) in frameFaceViews) {
                var topKey: String? = null
                var topEmb: FloatArray? = null
                var topScore = Float.NEGATIVE_INFINITY
                var secondScore = Float.NEGATIVE_INFINITY
                for ((key, refs) in castGallery) {
                    var best = Float.NEGATIVE_INFINITY
                    var bestVec: FloatArray? = null
                    for (vec in views) {
                        for (ref in refs) {
                            val s = cosineSimilarityUnit(vec, ref)
                            if (s > best) {
                                best = s
                                bestVec = vec
                            }
                        }
                    }
                    if (best > topScore) {
                        secondScore = topScore
                        topScore = best
                        topKey = key
                        topEmb = bestVec
                    } else if (best > secondScore) {
                        secondScore = best
                    }
                }
                if (
                    topKey != null &&
                    topEmb != null &&
                    topKey in bestByCast &&
                    topScore >= SelfEnrollMinScore &&
                    (secondScore == Float.NEGATIVE_INFINITY || topScore - secondScore >= SelfEnrollMinMargin)
                ) {
                    enrollInSession(sessionKey, topKey, topEmb)
                }
            }
        }

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        xrayLog.d {
            val nameByKey = cast.associate { xrayCastKey(it) to it.name }
            val topSummary = frameFaceViews
                .map { (_, views) ->
                    castGallery.entries
                        .map { (k, refs) ->
                            val best = views.maxOf { v -> refs.maxOf { cosineSimilarityUnit(v, it) } }
                            (nameByKey[k] ?: k) to best
                        }
                        .sortedByDescending { it.second }
                        .take(2)
                }
                .sortedByDescending { it.firstOrNull()?.second ?: Float.NEGATIVE_INFINITY }
                .take(8)
                .joinToString("; ") { top ->
                    top.joinToString(", ") { (n, s) -> "$n:${"%.2f".format(java.util.Locale.ROOT, s)}" }
                }
            "X-Ray scan: ${frameFaceViews.size} face(s) in ${frame.width}x${frame.height}, " +
                "${castGallery.size} cast in gallery -> ${matches.size} match(es) in ${elapsedMs}ms [$topSummary]"
        }
        return matches
    }

    actual fun encodeFrameToJpeg(
        frame: CapturedVideoFrame,
        quality: Int,
    ): ByteArray? {
        if (frame.width <= 0 || frame.height <= 0) return null
        val rowBytes = frame.width * 4
        if (frame.rgba.size < rowBytes * frame.height) return null
        return runCatching {
            val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
            val image = Image.makeRaster(info, frame.rgba, rowBytes)
            try {
                val data = image.encodeToData(EncodedImageFormat.JPEG, quality.coerceIn(40, 95))
                    ?: return@runCatching null
                try {
                    data.bytes
                } finally {
                    runCatching { data.close() }
                }
            } finally {
                runCatching { image.close() }
            }
        }.getOrNull()
    }

    /**
     * Paused movie-frame face extractor: handles wide multi-person shots (horizontal tiling +
     * 2-stage crop landmark refinement), dim/shadowed lighting (adaptive gamma lift + dual-exposure
     * embeddings), and tilted/lying-down heads (rotated-frame retry & upright re-alignment).
     */
    internal fun extractPausedFrameEmbeddings(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int = MaxFrameFaces,
    ): List<Pair<DetectedFace, FloatArray>> =
        extractPausedFrameFaceViews(rgba, width, height, maxFaces)
            .mapNotNull { (face, views) -> views.firstOrNull()?.let { face to it } }

    internal fun extractPausedFrameFaceViews(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int = MaxFrameFaces,
        checkCancelled: () -> Unit = {},
    ): List<Pair<DetectedFace, List<FloatArray>>> {
        checkCancelled()
        val frameLuma = meanLuma(rgba, width, height)
        val isDarkFrame = frameLuma < DarkFrameLumaThreshold
        var liftedCache: ByteArray? = null
        fun lifted(): ByteArray = liftedCache ?: liftGammaRgba(rgba, DarkFrameGamma).also { liftedCache = it }

        // Pass 1: upright raw frame (with horizontal 2-tile pass on wide HD/1080p frames so small
        // wide-shot faces get ~2x detector resolution), plus gamma-lifted pass when dark or empty.
        val rawFaces = detectFacesWideAware(rgba, width, height, maxFaces, PausedFrameScoreThreshold)
        checkCancelled()
        var sourceRgba = rgba
        var uprightFaces = rawFaces
        if (isDarkFrame || rawFaces.isEmpty()) {
            val liftedRgba = lifted()
            checkCancelled()
            val liftedFaces = detectFacesWideAware(liftedRgba, width, height, maxFaces, PausedFrameScoreThreshold)
            checkCancelled()
            if (liftedFaces.size > rawFaces.size ||
                (liftedFaces.isNotEmpty() && isDarkFrame &&
                    (rawFaces.isEmpty() || liftedFaces.maxOf { it.score } >= rawFaces.maxOf { it.score } - 0.05f))
            ) {
                sourceRgba = liftedRgba
                uprightFaces = liftedFaces
            }
        }

        // Pass 2a: if upright found faces, check if the best face is low-confidence (< 0.80) or
        // tilted (> 18°). YuNet can barely trigger on a 30–45° tilted head with skewed landmarks
        // that ruin SFace alignment; checking rotated copies finds the crisp upright orientation.
        if (uprightFaces.isNotEmpty()) {
            val primary = uprightFaces.maxByOrNull { it.width * it.height * it.score }!!
            val rollDeg = faceRollDegrees(primary.landmarks)
            if (uprightFaces.size <= 3 && (primary.score < ConfidentUprightFaceScore || abs(rollDeg) > TiltedFaceRealignDeg)) {
                val angles = buildList {
                    if (abs(rollDeg) > TiltedFaceRealignDeg) add((-rollDeg).coerceIn(-45.0, 45.0))
                    TiltedFallbackAnglesDeg.forEach { angle ->
                        if (none { abs(it - angle) < 10.0 }) add(angle)
                    }
                }
                var bestRotRgba: ByteArray? = null
                var bestRotFaces: List<DetectedFace> = emptyList()
                var bestRotScore = primary.score + 0.08f
                for (angle in angles) {
                    checkCancelled()
                    val rotated = rotateRgbaBilinear(sourceRgba, width, height, angle)
                    checkCancelled()
                    val rotFaces = XRayModels.detectFaces(rotated, width, height, maxFaces, PausedFrameScoreThreshold)
                    val topScore = rotFaces.maxOfOrNull { it.score } ?: 0f
                    if (topScore > bestRotScore) {
                        bestRotScore = topScore
                        bestRotRgba = rotated
                        bestRotFaces = rotFaces
                    }
                }
                if (bestRotRgba != null && bestRotFaces.isNotEmpty()) {
                    checkCancelled()
                    val refinedRot = bestRotFaces.map { refineFaceLandmarks(bestRotRgba, width, height, it) }
                    val rotEmbs = XRayModels.embedDetectedFaces(bestRotRgba, width, height, refinedRot)
                    if (rotEmbs.isNotEmpty()) return rotEmbs.map { (f, e) -> f to listOf(e) }
                }
            }

            // Refine 5-point landmarks on small/medium faces from full-res crops before alignment,
            // and embed shadowed faces with both raw and gamma-lifted exposures.
            val results = ArrayList<Pair<DetectedFace, List<FloatArray>>>(uprightFaces.size)
            for (rawFace in uprightFaces) {
                checkCancelled()
                val face = refineFaceLandmarks(sourceRgba, width, height, rawFace)
                val views = ArrayList<FloatArray>(2)
                val primaryEmb = XRayModels.embedDetectedFaces(sourceRgba, width, height, listOf(face))
                    .firstOrNull()?.second
                if (primaryEmb != null) views += primaryEmb

                if (sourceRgba === rgba && boxMeanLuma(rgba, width, height, face) < DarkFaceLumaThreshold) {
                    checkCancelled()
                    val liftedSource = lifted()
                    val liftedFace = refineFaceLandmarks(liftedSource, width, height, face)
                    val liftedEmb = XRayModels.embedDetectedFaces(liftedSource, width, height, listOf(liftedFace))
                        .firstOrNull()?.second
                    if (liftedEmb != null) views += liftedEmb
                }
                if (views.isNotEmpty()) results += face to views
            }
            if (results.isNotEmpty()) return results
        }

        // Pass 2b: tilted-head fallback when upright passes found zero faces (e.g. lying in bed).
        val fallbackBase = if (isDarkFrame) lifted() else rgba
        for (deg in TiltedFallbackAnglesDeg) {
            checkCancelled()
            val rotated = rotateRgbaBilinear(fallbackBase, width, height, deg)
            checkCancelled()
            val rotFaces = XRayModels.detectFaces(rotated, width, height, maxFaces, PausedFrameScoreThreshold)
            if (rotFaces.isNotEmpty()) {
                checkCancelled()
                val refined = rotFaces.map { refineFaceLandmarks(rotated, width, height, it) }
                val embs = XRayModels.embedDetectedFaces(rotated, width, height, refined)
                if (embs.isNotEmpty()) return embs.map { (f, e) -> f to listOf(e) }
            }
        }
        // If frame wasn't globally dark, try lifted + tilted once (e.g. dark tilted face on bright wall).
        if (!isDarkFrame) {
            checkCancelled()
            val liftedRgba = lifted()
            for (deg in TiltedFallbackAnglesDeg) {
                checkCancelled()
                val rotated = rotateRgbaBilinear(liftedRgba, width, height, deg)
                checkCancelled()
                val rotFaces = XRayModels.detectFaces(rotated, width, height, maxFaces, PausedFrameScoreThreshold)
                if (rotFaces.isNotEmpty()) {
                    checkCancelled()
                    val refined = rotFaces.map { refineFaceLandmarks(rotated, width, height, it) }
                    val embs = XRayModels.embedDetectedFaces(rotated, width, height, refined)
                    if (embs.isNotEmpty()) return embs.map { (f, e) -> f to listOf(e) }
                }
            }
        }
        return emptyList()
    }

    /**
     * Runs YuNet on the full frame and, on wide HD+ frames (`width >= 1200`, aspect >= 1.5),
     * adds two overlapping horizontal tiles (left 55% + right 55%) merged with NMS so small
     * group-shot faces receive ~2x effective detector resolution.
     */
    private fun detectFacesWideAware(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int,
        scoreThreshold: Float,
    ): List<DetectedFace> {
        val full = XRayModels.detectFaces(rgba, width, height, maxFaces, scoreThreshold)
        if (width < WideTileMinWidth || height <= 0 || width.toFloat() / height < 1.5f) {
            return full
        }
        val tileW = ((width * 0.55f).roundToInt()).coerceIn(64, width)
        val merged = ArrayList<DetectedFace>(full.size + maxFaces)
        merged.addAll(full)
        val tileOffsets = intArrayOf(0, (width - tileW).coerceAtLeast(0))
        for (offsetX in tileOffsets) {
            val tileRgba = cropRgbaRegion(rgba, width, height, offsetX, 0, tileW, height) ?: continue
            val tileFaces = XRayModels.detectFaces(tileRgba, tileW, height, maxFaces, scoreThreshold)
            for (face in tileFaces) {
                merged += offsetDetectedFace(face, offsetX.toFloat(), 0f)
            }
        }
        return nmsFaces(merged, maxFaces)
    }

    /**
     * Two-stage landmark refinement: crops a padded region around a small/medium face from the
     * full-resolution frame and re-runs YuNet on that crop so 5-point landmarks are localized at
     * ~3-6x higher pixel resolution before SFace similarity alignment.
     */
    private fun refineFaceLandmarks(
        rgba: ByteArray,
        width: Int,
        height: Int,
        face: DetectedFace,
    ): DetectedFace {
        val faceMaxDim = max(face.width, face.height)
        if (faceMaxDim >= SmallFaceRefinePx || faceMaxDim <= 1f) return face

        val pad = max(faceMaxDim * 1.15f, 48f)
        val x0 = floor(face.x - pad).toInt().coerceIn(0, width - 1)
        val y0 = floor(face.y - pad).toInt().coerceIn(0, height - 1)
        val x1 = (floor(face.x + face.width + pad).toInt() + 1).coerceIn(x0 + 1, width)
        val y1 = (floor(face.y + face.height + pad).toInt() + 1).coerceIn(y0 + 1, height)
        val cropW = x1 - x0
        val cropH = y1 - y0
        if (cropW < 32 || cropH < 32 || (cropW >= width * 0.85f && cropH >= height * 0.85f)) return face

        val cropRgba = cropRgbaRegion(rgba, width, height, x0, y0, cropW, cropH) ?: return face
        val cropFaces = XRayModels.detectFaces(cropRgba, cropW, cropH, maxFaces = 3, scoreThreshold = 0.35f)
        var best: DetectedFace? = null
        var bestIou = 0.35f
        for (candidate in cropFaces) {
            val mapped = offsetDetectedFace(candidate, x0.toFloat(), y0.toFloat())
            val iou = faceIou(face, mapped)
            if (iou > bestIou) {
                bestIou = iou
                best = mapped
            }
        }
        return best ?: face
    }

    /**
     * Runs YuNet + 5-point alignment + SFace on raw RGBA_8888 pixels. Exposed internally for tests.
     */
    internal fun extractFaceEmbeddings(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int = MaxFrameFaces,
    ): List<Pair<DetectedFace, FloatArray>> = XRayModels.extractEmbeddings(rgba, width, height, maxFaces)

    /**
     * Detects faces with 5-point landmarks on raw RGBA_8888 pixels. Exposed internally for tests.
     */
    internal fun detectFacesWithLandmarks(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int = MaxFrameFaces,
    ): List<DetectedFace> = XRayModels.detectFaces(rgba, width, height, maxFaces)

    private fun enrollInSession(sessionKey: String, castKey: String, embedding: FloatArray) {
        synchronized(sessionLock) {
            if (activeSessionKey != sessionKey) return
            val list = sessionSelfEnrolled.getOrPut(castKey) { ArrayList(MaxSelfEnrolledPerActor) }
            // Don't add near-identical duplicates from re-pausing on the same shot.
            if (list.any { cosineSimilarityUnit(it, embedding) > 0.88f }) return
            if (list.size >= MaxSelfEnrolledPerActor) list.removeAt(0)
            list += embedding
        }
    }

    private suspend fun buildCastGallery(
        sessionKey: String,
        cast: List<MetaPerson>,
    ): Map<String, List<FloatArray>> {
        // Resolve up to 3 TMDB profile portraits for top billed cast members (memory -> disk -> TMDB)
        // so actors with beards/profiles/expression shifts have multiple reference angles.
        val extraPhotosByPersonId = resolveExtraTmdbPortraits(cast)

        // Collect candidate reference image URLs per cast member (actor photo + extra TMDB portraits + TVDB character portrait).
        val urlsByCast = LinkedHashMap<String, List<String>>()
        for (person in cast) {
            val urls = buildList(MultiPortraitMaxPerActor + 2) {
                val seenPaths = HashSet<String>()
                fun addIfDistinct(raw: String?) {
                    val clean = raw?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return
                    val pathKey = portraitIdentityKey(clean)
                    if (seenPaths.add(pathKey)) add(clean)
                }
                addIfDistinct(person.photo)
                addIfDistinct(person.characterImage)
                val personId = person.tmdbId
                if (personId != null && personId > 0) {
                    extraPhotosByPersonId[personId]?.forEach { url ->
                        if (size < MultiPortraitMaxPerActor + 1) addIfDistinct(url)
                    }
                }
            }
            if (urls.isNotEmpty()) {
                urlsByCast[xrayCastKey(person)] = urls
            }
        }
        if (urlsByCast.isEmpty()) return emptyMap()

        val allUrls = urlsByCast.values.flatten().distinct()
        val resolvedByUrl = HashMap<String, FloatArray?>(allUrls.size)
        val uncachedUrls = ArrayList<String>()

        for (url in allUrls) {
            val hit = synchronized(embeddingMemory) {
                if (embeddingMemory.containsKey(url)) true to embeddingMemory[url] else false to null
            }
            if (hit.first) {
                resolvedByUrl[url] = hit.second
            } else {
                uncachedUrls += url
            }
        }

        // Check disk cache before touching the network.
        val missingUrls = ArrayList<String>()
        if (uncachedUrls.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for (url in uncachedUrls) {
                    val diskEntry = XRayEmbeddingDiskCache.read(url)
                    if (diskEntry != null) {
                        resolvedByUrl[url] = diskEntry.embedding
                        synchronized(embeddingMemory) { embeddingMemory[url] = diskEntry.embedding }
                    } else {
                        missingUrls += url
                    }
                }
            }
        }

        // Fetch and embed any portraits not yet cached on disk.
        if (missingUrls.isNotEmpty()) {
            val fetched = coroutineScope {
                missingUrls.map { url ->
                    async(Dispatchers.IO) {
                        portraitFetchSemaphore.withPermit {
                            url to downloadImageBytes(url)
                        }
                    }
                }.awaitAll()
            }
            for ((url, bytes) in fetched) {
                if (bytes == null) continue
                val embedding = withContext(inferenceDispatcher) {
                    embedPortraitBytes(bytes)
                }
                resolvedByUrl[url] = embedding
                synchronized(embeddingMemory) { embeddingMemory[url] = embedding }
                withContext(Dispatchers.IO) {
                    XRayEmbeddingDiskCache.write(url, embedding)
                }
            }
        }

        val gallery = LinkedHashMap<String, List<FloatArray>>(urlsByCast.size)
        val enrolledSnapshot = synchronized(sessionLock) {
            if (activeSessionKey == sessionKey) {
                sessionSelfEnrolled.mapValues { it.value.toList() }
            } else {
                emptyMap()
            }
        }
        for ((castKey, urls) in urlsByCast) {
            val refs = ArrayList<FloatArray>(urls.size + MaxSelfEnrolledPerActor)
            for (url in urls) {
                resolvedByUrl[url]?.let { refs += it }
            }
            enrolledSnapshot[castKey]?.let { refs.addAll(it) }
            if (refs.isNotEmpty()) {
                gallery[castKey] = refs
            }
        }
        return gallery
    }

    private suspend fun resolveExtraTmdbPortraits(cast: List<MetaPerson>): Map<Int, List<String>> {
        val personIds = cast
            .asSequence()
            .mapNotNull { it.tmdbId?.takeIf { id -> id > 0 } }
            .distinct()
            .take(MultiPortraitCastLimit)
            .toList()
        if (personIds.isEmpty()) return emptyMap()

        val resolved = HashMap<Int, List<String>>(personIds.size)
        val uncached = ArrayList<Int>()
        for (id in personIds) {
            val hit = synchronized(personExtraPhotosMemory) {
                if (personExtraPhotosMemory.containsKey(id)) true to personExtraPhotosMemory[id].orEmpty() else false to emptyList()
            }
            if (hit.first) {
                resolved[id] = hit.second
            } else {
                uncached += id
            }
        }
        val missing = ArrayList<Int>()
        if (uncached.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for (id in uncached) {
                    val disk = XRayPersonPhotosDiskCache.read(id)
                    if (disk != null) {
                        resolved[id] = disk
                        synchronized(personExtraPhotosMemory) { personExtraPhotosMemory[id] = disk }
                    } else {
                        missing += id
                    }
                }
            }
        }
        if (missing.isNotEmpty()) {
            val fetched = coroutineScope {
                missing.map { id ->
                    async(Dispatchers.IO) {
                        portraitFetchSemaphore.withPermit {
                            id to runCatching {
                                TmdbMetadataService.fetchPersonProfileImages(id, limit = MultiPortraitMaxPerActor)
                            }.getOrNull()
                        }
                    }
                }.awaitAll()
            }
            withContext(Dispatchers.IO) {
                for ((id, urls) in fetched) {
                    if (urls == null) continue
                    resolved[id] = urls
                    synchronized(personExtraPhotosMemory) { personExtraPhotosMemory[id] = urls }
                    XRayPersonPhotosDiskCache.write(id, urls)
                }
            }
        }
        return resolved
    }

    internal fun embedPortraitBytes(encodedBytes: ByteArray): FloatArray? {
        val skiaImage = runCatching { Image.makeFromEncoded(encodedBytes) }.getOrNull() ?: return null
        val bitmap = Bitmap()
        try {
            val w = skiaImage.width
            val h = skiaImage.height
            if (w <= 0 || h <= 0 || w > MaxPortraitDimension || h > MaxPortraitDimension ||
                w.toLong() * h.toLong() > MaxPortraitPixels
            ) {
                return null
            }
            val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
            if (!bitmap.allocPixels(info)) return null
            if (!skiaImage.readPixels(bitmap)) return null
            val rgba = bitmap.readPixels(info, w * 4, 0, 0) ?: return null
            // Portraits have one primary face; pick the largest/highest-confidence detected face.
            val faces = extractFaceEmbeddings(rgba, w, h, maxFaces = 3)
            if (faces.isEmpty()) return null
            return faces.maxByOrNull { (face, _) -> face.width * face.height * face.score }?.second
        } finally {
            runCatching { bitmap.close() }
            runCatching { skiaImage.close() }
        }
    }

    private const val MaxPortraitDimension = 4096
    private const val MaxPortraitPixels = 12_000_000L

    private fun downloadImageBytes(url: String): ByteArray? = runCatching {
        val connection = (URI.create(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = PortraitConnectTimeoutMs
            readTimeout = PortraitReadTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NuvioDesktop/1.0")
        }
        try {
            if (connection.responseCode !in 200..299) return@runCatching null
            connection.inputStream.use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MaxPortraitBytes) return@runCatching null
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    internal const val DefaultModelIdleMs = 20_000L
    private const val MemoryEmbeddingEntries = 512
    private const val MaxFrameFaces = 16
    private const val MaxSelfEnrolledPerActor = 3
    private const val SelfEnrollMinScore = 0.52f
    private const val SelfEnrollMinMargin = 0.12f
    private const val MultiPortraitCastLimit = 14
    private const val MultiPortraitMaxPerActor = 3
    private const val PortraitFetchConcurrency = 4
    private const val PortraitConnectTimeoutMs = 5_000
    private const val PortraitReadTimeoutMs = 5_000
    private const val MaxPortraitBytes = 4 * 1024 * 1024
}

/**
 * Lazily loaded YuNet + SFace ONNX sessions, independent of U2-Netp saliency so pausing playback
 * never allocates saliency tensors.
 */
private class XRayModels private constructor(
    private val environment: OrtEnvironment,
    private val detector: OrtSession,
    private val recognizer: OrtSession,
) {
    fun detectFaces(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int,
        scoreThreshold: Float = FaceScoreThreshold,
    ): List<DetectedFace> {
        val side = YuNetInputSize
        val scale = side.toFloat() / max(width, height)
        val scaledWidth = (width * scale).roundToInt().coerceIn(1, side)
        val scaledHeight = (height * scale).roundToInt().coerceIn(1, side)
        val rgb = areaResample(rgba, width, height, scaledWidth, scaledHeight)
        val plane = side * side
        val input = FloatArray(3 * plane)
        // YuNet expects BGR 0..255 padded bottom/right to 640x640.
        for (y in 0 until scaledHeight) {
            for (x in 0 until scaledWidth) {
                val source = (y * scaledWidth + x) * 3
                val target = y * side + x
                input[target] = rgb[source + 2]
                input[plane + target] = rgb[source + 1]
                input[2 * plane + target] = rgb[source]
            }
        }

        val candidates = ArrayList<DetectedFace>()
        OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, side.toLong(), side.toLong()),
        ).use { tensor ->
            detector.run(mapOf(detector.inputNames.first() to tensor)).use { result ->
                fun output(name: String): FloatBuffer = (result.get(name).get() as OnnxTensor).floatBuffer
                for (stride in YuNetStrides) {
                    val columns = side / stride
                    val cls = output("cls_$stride")
                    val obj = output("obj_$stride")
                    val box = output("bbox_$stride")
                    val kps = output("kps_$stride")
                    val anchors = cls.remaining()
                    for (index in 0 until anchors) {
                        val score = sqrt(cls.get(index).coerceIn(0f, 1f) * obj.get(index).coerceIn(0f, 1f))
                        if (score < scoreThreshold) continue
                        val row = index / columns
                        val column = index % columns
                        val cx = (column + box.get(index * 4)) * stride
                        val cy = (row + box.get(index * 4 + 1)) * stride
                        val bw = exp(box.get(index * 4 + 2)) * stride
                        val bh = exp(box.get(index * 4 + 3)) * stride
                        if (bw < MinFaceSizeInDetector || bh < MinFaceSizeInDetector) continue

                        val landmarks = FloatArray(10)
                        val kpsBase = index * 10
                        for (k in 0 until 5) {
                            val kx = (column + kps.get(kpsBase + k * 2)) * stride
                            val ky = (row + kps.get(kpsBase + k * 2 + 1)) * stride
                            landmarks[k * 2] = kx / scale
                            landmarks[k * 2 + 1] = ky / scale
                        }
                        candidates += DetectedFace(
                            score = score,
                            x = (cx - bw / 2f) / scale,
                            y = (cy - bh / 2f) / scale,
                            width = bw / scale,
                            height = bh / scale,
                            landmarks = landmarks,
                        )
                    }
                }
            }
        }

        candidates.sortByDescending { it.score }
        val kept = ArrayList<DetectedFace>(min(candidates.size, maxFaces))
        for (candidate in candidates) {
            if (kept.all { faceIou(it, candidate) <= FaceNmsThreshold }) {
                kept += candidate
                if (kept.size >= maxFaces) break
            }
        }
        return kept
    }

    fun embedDetectedFaces(
        rgba: ByteArray,
        width: Int,
        height: Int,
        faces: List<DetectedFace>,
    ): List<Pair<DetectedFace, FloatArray>> {
        if (faces.isEmpty()) return emptyList()
        val inputName = recognizer.inputNames.first()
        val shape = longArrayOf(1, 3, SFaceInputSize.toLong(), SFaceInputSize.toLong())
        fun runSingle(tensorData: FloatArray): FloatArray? {
            val raw = OnnxTensor.createTensor(environment, FloatBuffer.wrap(tensorData), shape).use { tensor ->
                recognizer.run(mapOf(inputName to tensor)).use { result ->
                    val buffer = (result.get(0) as OnnxTensor).floatBuffer
                    FloatArray(buffer.remaining()).also { buffer.get(it) }
                }
            }
            return l2Normalize(raw)
        }
        val results = ArrayList<Pair<DetectedFace, FloatArray>>(faces.size)
        for (face in faces) {
            val alignedInput = alignFaceToSFaceTensor(rgba, width, height, face.landmarks) ?: continue
            val orig = runSingle(alignedInput) ?: continue
            // Horizontal-flip test-time augmentation: averaging the original and mirrored aligned
            // face embeddings improves off-angle and 3/4-profile matching against frontal headshots.
            val flipped = runSingle(flipSFaceTensorHorizontal(alignedInput))
            val unit = if (flipped != null && flipped.size == orig.size) {
                val avg = FloatArray(orig.size) { orig[it] + flipped[it] }
                l2Normalize(avg) ?: orig
            } else {
                orig
            }
            results += face to unit
        }
        return results
    }

    fun extractEmbeddings(
        rgba: ByteArray,
        width: Int,
        height: Int,
        maxFaces: Int,
        scoreThreshold: Float = FaceScoreThreshold,
    ): List<Pair<DetectedFace, FloatArray>> {
        val faces = detectFaces(rgba, width, height, maxFaces, scoreThreshold)
        return embedDetectedFaces(rgba, width, height, faces)
    }

    fun close() {
        runCatching { detector.close() }
        runCatching { recognizer.close() }
    }

    companion object {
        private val sessionLock = ReentrantLock()
        @Volatile private var loaded: XRayModels? = null
        @Volatile private var failed = false
        @Volatile private var lastUsedAtMs = 0L
        @Volatile internal var clockMs: () -> Long = System::currentTimeMillis

        fun isLoaded(): Boolean = loaded != null

        fun modelsAvailable(): Boolean {
            sessionLock.lock()
            try {
                getLocked() ?: return false
                lastUsedAtMs = clockMs()
                return true
            } finally {
                sessionLock.unlock()
            }
        }

        fun detectFaces(
            rgba: ByteArray,
            width: Int,
            height: Int,
            maxFaces: Int,
            scoreThreshold: Float = FaceScoreThreshold,
        ): List<DetectedFace> {
            sessionLock.lock()
            try {
                val models = getLocked() ?: return emptyList()
                return try {
                    models.detectFaces(rgba, width, height, maxFaces, scoreThreshold)
                } finally {
                    lastUsedAtMs = clockMs()
                }
            } finally {
                sessionLock.unlock()
            }
        }

        fun embedDetectedFaces(
            rgba: ByteArray,
            width: Int,
            height: Int,
            faces: List<DetectedFace>,
        ): List<Pair<DetectedFace, FloatArray>> {
            sessionLock.lock()
            try {
                val models = getLocked() ?: return emptyList()
                return try {
                    models.embedDetectedFaces(rgba, width, height, faces)
                } finally {
                    lastUsedAtMs = clockMs()
                }
            } finally {
                sessionLock.unlock()
            }
        }

        fun extractEmbeddings(
            rgba: ByteArray,
            width: Int,
            height: Int,
            maxFaces: Int,
            scoreThreshold: Float = FaceScoreThreshold,
        ): List<Pair<DetectedFace, FloatArray>> {
            sessionLock.lock()
            try {
                val models = getLocked() ?: return emptyList()
                return try {
                    models.extractEmbeddings(rgba, width, height, maxFaces, scoreThreshold)
                } finally {
                    lastUsedAtMs = clockMs()
                }
            } finally {
                sessionLock.unlock()
            }
        }

        fun releaseIfIdle(nowMs: Long, idleMs: Long): Boolean {
            if (loaded == null) return false
            if (idleMs > 0L && nowMs - lastUsedAtMs < idleMs) return false
            if (!sessionLock.tryLock()) return false
            val toClose = try {
                val current = loaded ?: return false
                if (idleMs > 0L && nowMs - lastUsedAtMs < idleMs) return false
                loaded = null
                current
            } finally {
                sessionLock.unlock()
            }
            toClose.close()
            xrayLog.i { "Released idle X-Ray face recognition ONNX sessions" }
            return true
        }

        private fun getLocked(): XRayModels? {
            loaded?.let { return it }
            if (failed) return null
            return runCatching { load() }
                .onFailure {
                    failed = true
                    xrayLog.w(it) { "X-Ray face recognition models unavailable" }
                }
                .getOrNull()
                ?.also {
                    loaded = it
                    lastUsedAtMs = clockMs()
                }
        }

        private fun load(): XRayModels {
            OnnxRuntimeNatives.install()
            val environment = OrtEnvironment.getEnvironment()
            fun session(resourcePath: String): OrtSession {
                val bytes = checkNotNull(PackagedResources.open(resourcePath)) {
                    "Missing model resource $resourcePath"
                }.use { it.readBytes() }
                return OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(2)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // Suppress harmless initializer-in-graph-inputs warnings from SFace's ONNX export.
                    options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                    // Match HeroBackdropFramer: keep ONNX Runtime from retaining huge CPU arena slabs.
                    options.setCPUArenaAllocator(false)
                    options.setMemoryPatternOptimization(false)
                    environment.createSession(bytes, options)
                }
            }
            val detector = session("backdrop-framing/yunet.onnx")
            val recognizer = try {
                session("face-recognition/sface.onnx")
            } catch (error: Throwable) {
                runCatching { detector.close() }
                throw error
            }
            return XRayModels(environment, detector, recognizer)
        }
    }
}

/**
 * Estimates a proper 2D similarity transform (uniform scale, rotation, translation) mapping
 * [srcLandmarks] (5 `(x, y)` pairs) onto OpenCV `FaceRecognizerSF`'s canonical 112x112 coordinates,
 * then bilinearly warps [rgba] into an NCHW `[1, 3, 112, 112]` float32 RGB (0..255) tensor.
 *
 * Matches `cv::FaceRecognizerSF::alignCrop` + `blobFromImage(aligned, 1.0, (112,112), (0,0,0), swapRB=true)`.
 */
internal fun alignFaceToSFaceTensor(
    rgba: ByteArray,
    width: Int,
    height: Int,
    srcLandmarks: FloatArray,
): FloatArray? {
    if (srcLandmarks.size < 10 || width <= 0 || height <= 0) return null

    var mx = 0.0
    var my = 0.0
    var mu = 0.0
    var mv = 0.0
    for (i in 0 until 5) {
        mx += srcLandmarks[i * 2]
        my += srcLandmarks[i * 2 + 1]
        mu += SFaceTemplate[i * 2]
        mv += SFaceTemplate[i * 2 + 1]
    }
    mx /= 5.0
    my /= 5.0
    mu /= 5.0
    mv /= 5.0

    var denom = 0.0
    var numA = 0.0
    var numB = 0.0
    for (i in 0 until 5) {
        val dx = srcLandmarks[i * 2] - mx
        val dy = srcLandmarks[i * 2 + 1] - my
        val du = SFaceTemplate[i * 2] - mu
        val dv = SFaceTemplate[i * 2 + 1] - mv
        denom += dx * dx + dy * dy
        numA += dx * du + dy * dv
        numB += dx * dv - dy * du
    }
    if (denom < 1e-6) return null

    val a = numA / denom
    val b = numB / denom
    val det = a * a + b * b
    if (det < 1e-10) return null
    val tx = mu - (a * mx - b * my)
    val ty = mv - (b * mx + a * my)

    val invA = a / det
    val invB = b / det
    val side = SFaceInputSize
    val plane = side * side
    val out = FloatArray(3 * plane)
    val maxX = width - 1
    val maxY = height - 1

    for (v in 0 until side) {
        val dv = v - ty
        val rowOffset = v * side
        for (u in 0 until side) {
            val du = u - tx
            val sx = invA * du + invB * dv
            val sy = -invB * du + invA * dv
            val ix = floor(sx).toInt()
            val iy = floor(sy).toInt()
            val fx = (sx - ix).toFloat()
            val fy = (sy - iy).toFloat()
            val x0 = ix.coerceIn(0, maxX)
            val y0 = iy.coerceIn(0, maxY)
            val x1 = (ix + 1).coerceIn(0, maxX)
            val y1 = (iy + 1).coerceIn(0, maxY)

            val w00 = (1f - fx) * (1f - fy)
            val w10 = fx * (1f - fy)
            val w01 = (1f - fx) * fy
            val w11 = fx * fy

            val p00 = (y0 * width + x0) * 4
            val p10 = (y0 * width + x1) * 4
            val p01 = (y1 * width + x0) * 4
            val p11 = (y1 * width + x1) * 4

            val r = (rgba[p00].toInt() and 0xFF) * w00 +
                (rgba[p10].toInt() and 0xFF) * w10 +
                (rgba[p01].toInt() and 0xFF) * w01 +
                (rgba[p11].toInt() and 0xFF) * w11
            val g = (rgba[p00 + 1].toInt() and 0xFF) * w00 +
                (rgba[p10 + 1].toInt() and 0xFF) * w10 +
                (rgba[p01 + 1].toInt() and 0xFF) * w01 +
                (rgba[p11 + 1].toInt() and 0xFF) * w11
            val bl = (rgba[p00 + 2].toInt() and 0xFF) * w00 +
                (rgba[p10 + 2].toInt() and 0xFF) * w10 +
                (rgba[p01 + 2].toInt() and 0xFF) * w01 +
                (rgba[p11 + 2].toInt() and 0xFF) * w11

            val dst = rowOffset + u
            out[dst] = r
            out[plane + dst] = g
            out[2 * plane + dst] = bl
        }
    }
    return out
}

internal fun flipSFaceTensorHorizontal(tensor: FloatArray): FloatArray {
    val side = SFaceInputSize
    val plane = side * side
    val out = FloatArray(tensor.size)
    for (c in 0 until 3) {
        val base = c * plane
        for (y in 0 until side) {
            val row = base + y * side
            for (x in 0 until side) {
                out[row + x] = tensor[row + (side - 1 - x)]
            }
        }
    }
    return out
}

internal fun l2Normalize(vector: FloatArray): FloatArray? {
    var sumSq = 0.0
    for (v in vector) sumSq += v.toDouble() * v.toDouble()
    val norm = sqrt(sumSq)
    if (norm < 1e-8 || !norm.isFinite()) return null
    val inv = (1.0 / norm).toFloat()
    return FloatArray(vector.size) { vector[it] * inv }
}

private fun faceIou(a: DetectedFace, b: DetectedFace): Float {
    val overlapW = (min(a.x + a.width, b.x + b.width) - max(a.x, b.x)).coerceAtLeast(0f)
    val overlapH = (min(a.y + a.height, b.y + b.height) - max(a.y, b.y)).coerceAtLeast(0f)
    val overlap = overlapW * overlapH
    val union = a.width * a.height + b.width * b.height - overlap
    return if (union > 0f) overlap / union else 0f
}

private fun offsetDetectedFace(face: DetectedFace, dx: Float, dy: Float): DetectedFace {
    val landmarks = FloatArray(face.landmarks.size) { idx ->
        face.landmarks[idx] + if (idx % 2 == 0) dx else dy
    }
    return face.copy(x = face.x + dx, y = face.y + dy, landmarks = landmarks)
}

private fun nmsFaces(candidates: List<DetectedFace>, maxFaces: Int): List<DetectedFace> {
    if (candidates.size <= 1) return candidates
    val sorted = candidates.sortedByDescending { it.score }
    val kept = ArrayList<DetectedFace>(min(sorted.size, maxFaces))
    for (candidate in sorted) {
        if (kept.all { faceIou(it, candidate) <= FaceNmsThreshold }) {
            kept += candidate
            if (kept.size >= maxFaces) break
        }
    }
    return kept
}

internal fun cropRgbaRegion(
    rgba: ByteArray,
    width: Int,
    height: Int,
    x0: Int,
    y0: Int,
    cropW: Int,
    cropH: Int,
): ByteArray? {
    if (cropW <= 0 || cropH <= 0 || x0 < 0 || y0 < 0 || x0 + cropW > width || y0 + cropH > height) {
        return null
    }
    val out = ByteArray(cropW * cropH * 4)
    val srcStride = width * 4
    val dstStride = cropW * 4
    for (row in 0 until cropH) {
        System.arraycopy(rgba, (y0 + row) * srcStride + x0 * 4, out, row * dstStride, dstStride)
    }
    return out
}

/** Deduplicates TMDB portrait URLs that point to the same image file at different sizes (e.g. w185 vs w342). */
internal fun portraitIdentityKey(url: String): String {
    val clean = url.substringBefore('?').trim()
    if (clean.contains("image.tmdb.org/t/p/")) {
        val file = clean.substringAfterLast('/', "")
        if (file.isNotEmpty()) return "tmdb-file:${file.lowercase()}"
    }
    return clean.lowercase()
}

private object XRayDiskCacheSupport {
    private const val MaxFiles = 2000
    private const val PruneTargetFiles = 1600
    private const val PruneCheckInterval = 64
    private val writesSincePrune = AtomicInteger(0)
    private val pruneLock = Any()

    val directory: Path by lazy {
        DesktopStorage.rootDir.resolve("cache").resolve("xray-faces").also { Files.createDirectories(it) }
    }

    fun atomicWrite(target: Path, writePayload: (Path) -> Unit) {
        val partial = directory.resolve("${target.fileName}.${UUID.randomUUID()}.part")
        try {
            writePayload(partial)
            try {
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
            }
            if (writesSincePrune.incrementAndGet() >= PruneCheckInterval) {
                writesSincePrune.set(0)
                pruneIfNeeded()
            }
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(partial) }
        }
    }

    private fun pruneIfNeeded() {
        synchronized(pruneLock) {
            runCatching {
                val entries = Files.list(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.toList()
                }
                val staleParts = entries.filter { it.fileName.toString().endsWith(".part") }
                val nowMs = System.currentTimeMillis()
                for (part in staleParts) {
                    val ageMs = nowMs - runCatching { Files.getLastModifiedTime(part).toMillis() }.getOrDefault(nowMs)
                    if (ageMs > 60_000L) runCatching { Files.deleteIfExists(part) }
                }
                val cacheFiles = entries.filter { !it.fileName.toString().endsWith(".part") }
                if (cacheFiles.size <= MaxFiles) return
                val ordered = cacheFiles.sortedBy {
                    runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L)
                }
                val toDelete = ordered.size - PruneTargetFiles
                for (i in 0 until toDelete.coerceAtLeast(0)) {
                    runCatching { Files.deleteIfExists(ordered[i]) }
                }
            }
        }
    }
}

private object XRayPersonPhotosDiskCache {
    fun read(personId: Int): List<String>? = runCatching {
        val file = XRayDiskCacheSupport.directory.resolve("person_$personId.txt")
        if (!file.exists()) return null
        val text = Files.readString(file)
        if (text == "-") return emptyList()
        text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    }.getOrNull()

    fun write(personId: Int, urls: List<String>) {
        val target = XRayDiskCacheSupport.directory.resolve("person_$personId.txt")
        val payload = if (urls.isEmpty()) "-" else urls.joinToString("\n")
        XRayDiskCacheSupport.atomicWrite(target) { partial ->
            Files.writeString(partial, payload)
        }
    }
}

/**
 * Tiny binary disk cache of portrait embeddings (`517 bytes` per cached portrait URL, including
 * negative hits when a portrait has no detectable face so we never re-fetch it).
 */
private object XRayEmbeddingDiskCache {
    private const val Version = 2

    data class Entry(val embedding: FloatArray?)

    fun read(url: String): Entry? = runCatching {
        val file = XRayDiskCacheSupport.directory.resolve(fileName(url))
        if (!file.exists()) return null
        DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() != Version) return null
            val hasFace = input.readByte().toInt() != 0
            if (!hasFace) return Entry(null)
            val dim = input.readInt()
            if (dim <= 0 || dim > 2048) return null
            val vec = FloatArray(dim) { input.readFloat() }
            Entry(vec)
        }
    }.getOrNull()

    fun write(url: String, embedding: FloatArray?) {
        val target = XRayDiskCacheSupport.directory.resolve(fileName(url))
        XRayDiskCacheSupport.atomicWrite(target) { partial ->
            DataOutputStream(partial.outputStream().buffered()).use { out ->
                out.writeInt(Version)
                if (embedding == null) {
                    out.writeByte(0)
                } else {
                    out.writeByte(1)
                    out.writeInt(embedding.size)
                    for (v in embedding) out.writeFloat(v)
                }
            }
        }
    }

    private fun fileName(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return buildString(digest.size * 2 + 4) {
            for (byte in digest) {
                val n = byte.toInt() and 0xFF
                append(HexChars[n ushr 4])
                append(HexChars[n and 0x0F])
            }
            append(".bin")
        }
    }

    private const val HexChars = "0123456789abcdef"
}

private fun meanLuma(rgba: ByteArray, width: Int, height: Int): Float {
    val totalPixels = width * height
    if (totalPixels <= 0) return 128f
    val step = max(1, totalPixels / 2048)
    var sum = 0.0
    var count = 0
    var idx = 0
    while (idx < totalPixels) {
        val p = idx * 4
        val r = rgba[p].toInt() and 0xFF
        val g = rgba[p + 1].toInt() and 0xFF
        val b = rgba[p + 2].toInt() and 0xFF
        sum += 0.299 * r + 0.587 * g + 0.114 * b
        count++
        idx += step
    }
    return if (count > 0) (sum / count).toFloat() else 128f
}

private fun boxMeanLuma(rgba: ByteArray, width: Int, height: Int, face: DetectedFace): Float {
    val x0 = face.x.toInt().coerceIn(0, width - 1)
    val y0 = face.y.toInt().coerceIn(0, height - 1)
    val x1 = (face.x + face.width).toInt().coerceIn(x0 + 1, width)
    val y1 = (face.y + face.height).toInt().coerceIn(y0 + 1, height)
    val stepX = max(1, (x1 - x0) / 16)
    val stepY = max(1, (y1 - y0) / 16)
    var sum = 0.0
    var count = 0
    var y = y0
    while (y < y1) {
        var x = x0
        val row = y * width
        while (x < x1) {
            val p = (row + x) * 4
            sum += 0.299 * (rgba[p].toInt() and 0xFF) +
                0.587 * (rgba[p + 1].toInt() and 0xFF) +
                0.114 * (rgba[p + 2].toInt() and 0xFF)
            count++
            x += stepX
        }
        y += stepY
    }
    return if (count > 0) (sum / count).toFloat() else 128f
}

private fun liftGammaRgba(rgba: ByteArray, gamma: Double): ByteArray {
    val lut = ByteArray(256) { i -> ((i / 255.0).pow(gamma) * 255.0).roundToInt().coerceIn(0, 255).toByte() }
    val out = ByteArray(rgba.size)
    var i = 0
    while (i + 3 < rgba.size) {
        out[i] = lut[rgba[i].toInt() and 0xFF]
        out[i + 1] = lut[rgba[i + 1].toInt() and 0xFF]
        out[i + 2] = lut[rgba[i + 2].toInt() and 0xFF]
        out[i + 3] = 0xFF.toByte()
        i += 4
    }
    return out
}

/** Eye-line roll angle in degrees (+ = clockwise tilt in image space). */
private fun faceRollDegrees(landmarks: FloatArray): Double {
    if (landmarks.size < 4) return 0.0
    val dx = (landmarks[2] - landmarks[0]).toDouble()
    val dy = (landmarks[3] - landmarks[1]).toDouble()
    return Math.toDegrees(atan2(dy, dx))
}

/** Rotates [rgba] around its centre by [degrees] (positive = clockwise) into a same-size frame. */
private fun rotateRgbaBilinear(rgba: ByteArray, width: Int, height: Int, degrees: Double): ByteArray {
    val rad = Math.toRadians(degrees)
    val c = cos(rad)
    val s = sin(rad)
    val cx = width * 0.5
    val cy = height * 0.5
    val maxX = width - 1
    val maxY = height - 1
    val out = ByteArray(width * height * 4)
    for (y in 0 until height) {
        val dy = y - cy
        val dstRow = y * width
        for (x in 0 until width) {
            val dx = x - cx
            val sx = c * dx + s * dy + cx
            val sy = -s * dx + c * dy + cy
            val dst = (dstRow + x) * 4
            if (sx >= 0.0 && sx <= maxX && sy >= 0.0 && sy <= maxY) {
                val ix = floor(sx).toInt()
                val iy = floor(sy).toInt()
                val fx = (sx - ix).toFloat()
                val fy = (sy - iy).toFloat()
                val x1 = min(ix + 1, maxX)
                val y1 = min(iy + 1, maxY)
                val w00 = (1f - fx) * (1f - fy)
                val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy
                val w11 = fx * fy
                val p00 = (iy * width + ix) * 4
                val p10 = (iy * width + x1) * 4
                val p01 = (y1 * width + ix) * 4
                val p11 = (y1 * width + x1) * 4
                out[dst] = ((rgba[p00].toInt() and 0xFF) * w00 + (rgba[p10].toInt() and 0xFF) * w10 +
                    (rgba[p01].toInt() and 0xFF) * w01 + (rgba[p11].toInt() and 0xFF) * w11).roundToInt().toByte()
                out[dst + 1] = ((rgba[p00 + 1].toInt() and 0xFF) * w00 + (rgba[p10 + 1].toInt() and 0xFF) * w10 +
                    (rgba[p01 + 1].toInt() and 0xFF) * w01 + (rgba[p11 + 1].toInt() and 0xFF) * w11).roundToInt().toByte()
                out[dst + 2] = ((rgba[p00 + 2].toInt() and 0xFF) * w00 + (rgba[p10 + 2].toInt() and 0xFF) * w10 +
                    (rgba[p01 + 2].toInt() and 0xFF) * w01 + (rgba[p11 + 2].toInt() and 0xFF) * w11).roundToInt().toByte()
                out[dst + 3] = 0xFF.toByte()
            } else {
                out[dst + 3] = 0xFF.toByte()
            }
        }
    }
    return out
}

private const val YuNetInputSize = 640
private val YuNetStrides = intArrayOf(8, 16, 32)
private const val FaceScoreThreshold = 0.55f
private const val PausedFrameScoreThreshold = 0.42f
private const val FaceNmsThreshold = 0.30f
private const val MinFaceSizeInDetector = 12f
private const val SFaceInputSize = 112
private const val DarkFrameLumaThreshold = 90f
private const val DarkFaceLumaThreshold = 115f
private const val DarkFrameGamma = 0.55
private const val WideTileMinWidth = 1200
private const val SmallFaceRefinePx = 240f
private const val ConfidentUprightFaceScore = 0.80f
private const val TiltedFaceRealignDeg = 18.0
private val TiltedFallbackAnglesDeg = doubleArrayOf(-35.0, 35.0)

/** OpenCV `FaceRecognizerSF::alignCrop` 5-point canonical template in 112x112 coordinates. */
private val SFaceTemplate = doubleArrayOf(
    38.2946, 51.6963, // Left eye (viewer's left)
    73.5318, 51.5014, // Right eye (viewer's right)
    56.0252, 71.7366, // Nose tip
    41.5493, 92.3655, // Left mouth corner
    70.7299, 92.2041, // Right mouth corner
)
