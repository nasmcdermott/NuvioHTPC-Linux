package com.nuvio.app.features.player

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import com.nuvio.app.core.build.PackagedResources
import com.nuvio.app.features.details.MetaPerson
import com.nuvio.app.features.home.components.OnnxRuntimeNatives
import java.nio.FloatBuffer
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlayerXRayRecognizerTest {

    private fun useTempOnnxNatives() {
        // Only Windows needs the persistent DLL workaround. On Linux/macOS, ORT's own
        // loader selects the matching natives from the jar and cleans its temporary files.
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        if (System.getProperty("onnxruntime.native.path") != null) return
        val dir = Files.createTempDirectory("nuvio-xray-ort-test")
        for (library in listOf("onnxruntime.dll", "onnxruntime4j_jni.dll", "onnxruntime_providers_shared.dll")) {
            javaClass.getResourceAsStream("/ai/onnxruntime/native/win-x64/$library")?.use { input ->
                dir.resolve(library).toFile().outputStream().use(input::copyTo)
            }
        }
        System.setProperty("onnxruntime.native.path", dir.toAbsolutePath().toString())
    }

    @Test
    fun yunetAndSfaceModelsLoadRunAndReleaseWhenIdle() {
        useTempOnnxNatives()

        assertTrue(PlayerXRayRecognizer.modelsAvailable(), "YuNet + SFace ONNX models failed to load")
        assertTrue(PlayerXRayRecognizer.areModelsLoaded())

        // Run YuNet detector end-to-end on a synthetic frame (ensuring kps_* decode path works).
        val width = 320
        val height = 180
        val rgba = ByteArray(width * height * 4) { index ->
            when (index % 4) {
                3 -> 0xFF.toByte()
                else -> (((index / 4) * 29) and 0xFF).toByte()
            }
        }
        val detected = PlayerXRayRecognizer.detectFacesWithLandmarks(rgba, width, height)
        assertTrue(detected.isEmpty(), "Synthetic noise image should not contain faces")

        // Verify SFace ONNX session accepts our aligned [1, 3, 112, 112] tensor and emits a 128-d embedding.
        OnnxRuntimeNatives.install()
        val env = OrtEnvironment.getEnvironment()
        val sfaceBytes = assertNotNull(PackagedResources.open("face-recognition/sface.onnx")).use { it.readBytes() }
        val landmarks = floatArrayOf(
            38.2946f, 51.6963f,
            73.5318f, 51.5014f,
            56.0252f, 71.7366f,
            41.5493f, 92.3655f,
            70.7299f, 92.2041f,
        )
        val aligned = assertNotNull(alignFaceToSFaceTensor(rgba, width, height, landmarks))
        assertEquals(3 * 112 * 112, aligned.size)

        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(2)
            opts.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
            opts.setCPUArenaAllocator(false)
            opts.setMemoryPatternOptimization(false)
            env.createSession(sfaceBytes, opts).use { session ->
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(aligned),
                    longArrayOf(1, 3, 112, 112),
                ).use { tensor ->
                    session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                        val buf = (result.get(0) as OnnxTensor).floatBuffer
                        val raw = FloatArray(buf.remaining()).also { buf.get(it) }
                        assertEquals(128, raw.size, "SFace should output a 128-dim embedding")
                        val unit = assertNotNull(l2Normalize(raw))
                        val norm = sqrt(unit.sumOf { (it * it).toDouble() })
                        assertTrue(abs(norm - 1.0) < 1e-4, "Expected unit norm, got $norm")
                    }
                }
            }
        }

        // Verify idle unloading and transparent reload.
        val now = System.currentTimeMillis()
        assertFalse(PlayerXRayRecognizer.releaseIdleModels(nowMs = now, idleMs = 30_000L))
        assertTrue(PlayerXRayRecognizer.areModelsLoaded())
        assertTrue(PlayerXRayRecognizer.releaseIdleModels(nowMs = now + 60_000L, idleMs = 30_000L))
        assertFalse(PlayerXRayRecognizer.areModelsLoaded())
        assertTrue(PlayerXRayRecognizer.modelsAvailable())
        assertTrue(PlayerXRayRecognizer.releaseIdleModels(idleMs = 0L))
        assertFalse(PlayerXRayRecognizer.areModelsLoaded())
    }

    @Test
    fun alignFaceToSFaceTensorPreservesIdentityMappingPixels() {
        val w = 112
        val h = 112
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = (y * w + x) * 4
                rgba[p] = (x * 2).coerceIn(0, 255).toByte()
                rgba[p + 1] = (y * 2).coerceIn(0, 255).toByte()
                rgba[p + 2] = 120.toByte()
                rgba[p + 3] = 0xFF.toByte()
            }
        }
        val canonical = floatArrayOf(
            38.2946f, 51.6963f,
            73.5318f, 51.5014f,
            56.0252f, 71.7366f,
            41.5493f, 92.3655f,
            70.7299f, 92.2041f,
        )
        val tensor = assertNotNull(alignFaceToSFaceTensor(rgba, w, h, canonical))
        val plane = 112 * 112
        // Check a sample interior pixel (50, 60) -> R=100, G=120, B=120
        val idx = 60 * 112 + 50
        assertTrue(abs(tensor[idx] - 100f) < 0.5f, "Expected R~100, got ${tensor[idx]}")
        assertTrue(abs(tensor[plane + idx] - 120f) < 0.5f, "Expected G~120, got ${tensor[plane + idx]}")
        assertTrue(abs(tensor[2 * plane + idx] - 120f) < 0.5f, "Expected B~120, got ${tensor[2 * plane + idx]}")
    }

    @Test
    fun bipartiteMatcherEnforcesOneToOneAndBorderlineMargin() {
        val actorA = l2Normalize(floatArrayOf(1f, 0f, 0f, 0f))!!
        val actorB = l2Normalize(floatArrayOf(0f, 1f, 0f, 0f))!!
        val actorC = l2Normalize(floatArrayOf(0f, 0f, 1f, 0f))!!

        val faceMatchesA = l2Normalize(floatArrayOf(0.95f, 0.1f, 0f, 0f))!!
        val faceMatchesB = l2Normalize(floatArrayOf(0.05f, 0.96f, 0f, 0f))!!
        val faceExtra = l2Normalize(floatArrayOf(0f, 0f, 0f, 1f))!!
        // Ambiguous borderline face roughly equidistant (~0.38 vs ~0.37) to actorA and actorC
        val faceAmbiguous = l2Normalize(floatArrayOf(0.38f, 0f, 0.37f, 0.848f))!!

        val gallery = mapOf(
            "tmdb:1" to listOf(actorA),
            "tmdb:2" to listOf(actorB),
            "tmdb:3" to listOf(actorC),
        )

        val matches = matchFaceEmbeddingsToCast(
            faceEmbeddings = listOf(faceMatchesA, faceMatchesB, faceExtra, faceAmbiguous),
            castGallery = gallery,
        )
        assertEquals(listOf("tmdb:2", "tmdb:1"), matches.map { it.key })
    }

    @Test
    fun pauseOverlayCastFloatsMatchedGuestStarToFront() {
        val lead1 = MetaPerson(name = "Lead One", role = "Hero", photo = "https://img/1.jpg", tmdbId = 10)
        val lead2 = MetaPerson(name = "Lead Two", role = "Partner", photo = "https://img/2.jpg", tmdbId = 20)
        val guest = MetaPerson(name = "Guest Star", role = "Detective", photo = "https://img/3.jpg", tmdbId = 30)

        val merged = mergeXRayCastCandidates(
            titleCast = listOf(lead1, lead2),
            episodeCast = emptyList(),
            episodeGuestStars = listOf(guest),
        )
        val items = buildPauseOverlayCastItems(
            titleCast = listOf(lead1, lead2),
            candidatePool = merged,
            sceneMatches = listOf(XRayCastMatch(key = "tmdb:30", score = 0.62f)),
            limit = 10,
        )

        assertEquals(3, items.size)
        assertEquals("Guest Star", items[0].name)
        assertTrue(items[0].inScene)
        assertEquals("Lead One", items[1].name)
        assertFalse(items[1].inScene)
        assertEquals("Lead Two", items[2].name)
        assertFalse(items[2].inScene)
    }

    @Test
    fun crowdSceneRejectsSubThresholdExtrasWhileKeepingStrongCastMatches() {
        val lars = l2Normalize(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f))!!
        val lennart = l2Normalize(floatArrayOf(0f, 1f, 0f, 0f, 0f, 0f))!!
        val josh = l2Normalize(floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f))!!
        val mark = l2Normalize(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f))!!
        val gallery = mapOf(
            "lars" to listOf(lars),
            "lennart" to listOf(lennart),
            "josh" to listOf(josh),
            "mark" to listOf(mark),
        )

        // Simulate a 4-face crowd scene: two real matches (0.40 and 0.39 with strong margin)
        // plus two borderline extras (0.37 and 0.35) that should be rejected.
        val faceLars = l2Normalize(floatArrayOf(0.40f, 0.15f, 0f, 0f, 0.904f, 0f))!!
        val faceLennart = l2Normalize(floatArrayOf(0.10f, 0.39f, 0f, 0f, 0f, 0.915f))!!
        val extraNearJosh = l2Normalize(floatArrayOf(0f, 0f, 0.37f, 0.18f, 0.911f, 0f))!!
        val extraNearMark = l2Normalize(floatArrayOf(0f, 0f, 0.15f, 0.35f, 0f, 0.924f))!!

        val matches = matchFaceEmbeddingsToCast(
            faceEmbeddings = listOf(faceLars, faceLennart, extraNearJosh, extraNearMark),
            castGallery = gallery,
        )
        assertEquals(listOf("lars", "lennart"), matches.map { it.key })
    }

    @Test
    fun multiViewMatcherUsesStrongestExposureAndAcceptsBorderlineMargin() {
        val connie = l2Normalize(floatArrayOf(1f, 0f, 0f, 0f))!!
        val other = l2Normalize(floatArrayOf(0f, 1f, 0f, 0f))!!
        val gallery = mapOf(
            "connie" to listOf(connie),
            "other" to listOf(other),
        )
        // Raw shaded exposure scores below threshold (0.31), while gamma-lifted exposure scores 0.39 vs 0.32 (margin 0.07).
        val shadedRaw = l2Normalize(floatArrayOf(0.31f, 0.25f, 0.917f, 0f))!!
        val shadedLifted = l2Normalize(floatArrayOf(0.39f, 0.32f, 0.863f, 0f))!!

        val matches = matchFaceViewsToCast(
            faceEmbeddingSets = listOf(listOf(shadedRaw, shadedLifted)),
            castGallery = gallery,
        )
        assertEquals(listOf("connie"), matches.map { it.key })
    }

    @Test
    fun cropRgbaRegionAndPortraitIdentityKeyBehaveCorrectly() {
        val w = 4
        val h = 4
        val rgba = ByteArray(w * h * 4) { it.toByte() }
        val crop = assertNotNull(cropRgbaRegion(rgba, w, h, x0 = 1, y0 = 2, cropW = 2, cropH = 2))
        assertEquals(2 * 2 * 4, crop.size)
        // First pixel of crop must equal pixel (1, 2) of source.
        val srcOffset = (2 * w + 1) * 4
        assertEquals(rgba[srcOffset], crop[0])
        assertEquals(rgba[srcOffset + 1], crop[1])
        assertEquals(rgba[srcOffset + 2], crop[2])

        assertEquals(
            portraitIdentityKey("https://image.tmdb.org/t/p/w185/abcDEF123.jpg"),
            portraitIdentityKey("https://image.tmdb.org/t/p/w342/abcDEF123.jpg"),
        )
    }
}
