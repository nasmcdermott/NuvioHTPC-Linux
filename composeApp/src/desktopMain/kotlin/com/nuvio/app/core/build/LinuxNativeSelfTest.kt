package com.nuvio.app.core.build

import com.nuvio.app.features.input.LinuxGamepadNative
import com.nuvio.app.features.player.desktop.LinuxAwtViewResolver
import com.nuvio.app.features.player.desktop.LinuxInhibitionNative
import com.nuvio.app.features.player.desktop.LinuxMprisSession
import com.nuvio.app.features.player.desktop.LinuxMprisState
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import com.nuvio.app.features.player.desktop.NativePlayerEventSink
import com.nuvio.app.features.player.desktop.NativePlayerHost
import com.nuvio.app.features.player.desktop.nativeMprisBackend
import java.awt.Frame
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The Linux half of [NativeImageSupport.startSelfTestIfRequested] (`NUVIO_NATIVE_SELFTEST`, run by
 * `linuxNativeSmoke` inside a throwaway container with a private Xvfb and D-Bus). Each probe drives
 * real Linux JNI through the image: the calls Java makes into `libplayer_bridge.so`, and the
 * callbacks its mpv / GLib threads make back into Java after `AttachCurrentThreadAsDaemon`, which
 * fail natively when their metadata is missing (`composeApp/native-image-linux/README.md`).
 * Everything stays in the process, temporary files and a private D-Bus daemon.
 */
internal object LinuxNativeSelfTest {

    fun run(probe: (String, () -> String) -> Unit) {
        LinuxRuntimeProbes.run(probe)
        // native-image emits libawt & co. beside the exe and the layout adds libjawt.so under
        // runtime/lib; a second copy of either mapped from another path would split AWT's state.
        probe("linux jdk libraries") {
            val maps = File("/proc/self/maps").readLines().mapNotNull { line ->
                line.substringAfter('/', "").takeIf(String::isNotEmpty)?.let { "/$it" }
            }.toSet()
            val libraries = listOf("libawt.so", "libawt_xawt.so", "libjawt.so", "libfontmanager.so")
            val copies = libraries.associateWith { name -> maps.filter { it.endsWith("/$name") } }
            copies.forEach { (name, paths) -> check(paths.size <= 1) { "$name mapped from $paths" } }
            check(copies.getValue("libawt_xawt.so").size == 1) { "XToolkit library is not loaded" }
            copies.entries.joinToString(" ") { (name, paths) -> "$name=${paths.size}" }
        }
        probe("linux player bridge") {
            NativePlayerBridge.ensureNativeLibraryLoaded()
            "loaded from ${NativePlayerBridge.runtimeDllDir()}"
        }
        probe("linux x11 view") {
            withVideoFrame { _, host -> onEdt { "drawable=0x" + LinuxAwtViewResolver.resolveNativeViewPointer(host).toString(16) } }
        }
        probe("linux playback") { playback() }
        // Match display refresh rate: the bridge's two calls are there and answer without a
        // desktop that can switch (the smoke runs on Xvfb, which offers none). 0 restores nothing.
        probe("linux display refresh") {
            withVideoFrame { _, host ->
                val window = onEdt { LinuxAwtViewResolver.resolveNativeViewPointer(host) }
                val rates = NativePlayerBridge.displayRefreshRates(window)
                check(NativePlayerBridge.setDisplayRefreshRate(window, 0)) { "restore with nothing switched failed" }
                "rates=${rates.toList()}"
            }
        }
        // Controllers: the reader's session and the DualSense settings call (lights, mic button) are in
        // the bridge. Leave-alone settings write nothing; the smoke machine has no pad to open.
        probe("linux gamepad") {
            NativePlayerBridge.configureGamepads(false, 0, 0, false)
            val handle = LinuxGamepadNative.open()
            check(handle != 0L) { "no gamepad session" }
            try {
                "connected=${LinuxGamepadNative.poll(handle, 0xff, IntArray(64))}"
            } finally {
                LinuxGamepadNative.close(handle)
            }
        }
        // The packages point libraries and data directories at their own files; a program of the
        // host that inherits them fails with symbol errors (LinuxHostProcess).
        probe("linux child environment") { childEnvironment() }
        probe("linux mpris") { mpris() }
        // The P2P engine went missing from the packages once with nothing to catch it. Stage 1's
        // linuxNativeSmoke layout has no TorrServer yet; stage.py adds it with release-info.json.
        probe("linux p2p engine") {
            val staged = File(System.getProperty("jpackage.app-path").orEmpty()).parentFile
                ?.resolveSibling("release-info.json")?.isFile == true
            val bundled = PackagedResources.open("torrserver/linux-amd64/TorrServer")?.also { it.close() } != null
            if (staged || bundled) com.nuvio.app.features.p2p.TorrServerP2pBackend.selfTestEngine() else "no TorrServer in this layout"
        }
        // No inhibition backend is expected on the smoke's private bus (acquire returns 0); a
        // desktop session takes and releases a real lease. Either way the JNI round trip runs.
        // The default P2P engine, loaded by path. Stage 1's smoke layout does not have it yet;
        // verify.py requires the file in every package.
        probe("linux nuvio engine") {
            if (!com.nuvio.engine.internal.NuvioEngineLibrary.isAvailable) {
                "not in this layout"
            } else {
                val root = java.nio.file.Files.createTempDirectory("nuvio-engine-probe").toFile()
                try {
                    val config = com.nuvio.engine.NuvioEngineConfig(
                        dataDirectory = root.resolve("state").apply { mkdirs() },
                        cacheDirectory = root.resolve("cache").apply { mkdirs() },
                        diskCacheCapacityBytes = 0L,
                        ramOnlyMode = true,
                    )
                    com.nuvio.engine.NuvioEngine.create(config).close()
                    "${com.nuvio.engine.NuvioEngine.version}, ${com.nuvio.engine.NuvioEngine.protocolBackendVersion}"
                } finally {
                    root.deleteRecursively()
                }
            }
        }
        // The speech engine, loaded by path; verify.py requires the file in every package. No model
        // is bundled, so this stops at the CPU line. The microphone side is "linux voice capture".
        probe("linux whisper engine") {
            if (com.nuvio.app.features.voice.WhisperLibrary.resolve() == null) {
                "not in this layout"
            } else {
                com.nuvio.app.features.voice.WhisperLibrary.load().getOrThrow()
                com.nuvio.app.features.voice.WhisperNative.nativeSystemInfo().also { check(it.isNotBlank()) }
            }
        }
        // The built-in Usenet engine, started as a child process; verify.py requires the file in every
        // package. Stage 1's smoke layout does not have it yet.
        probe("linux usenet engine") { com.nuvio.app.features.usenet.linuxUsenetEngineSelfTest() }
        // Browsing sounds: the bundled WAVs are resources of the image and decode through Java Sound's
        // readers (upstream's java-sound metadata). Opening a Clip needs a sound card the smoke lacks.
        probe("linux navigation sounds") {
            listOf("navigate", "select", "back").joinToString(" ") { name ->
                val resource = "/navigation/audio/$name.wav"
                val stream = checkNotNull(LinuxNativeSelfTest::class.java.getResourceAsStream(resource)) { "missing $resource" }
                stream.use { raw ->
                    javax.sound.sampled.AudioSystem.getAudioInputStream(java.io.BufferedInputStream(raw)).use { audio ->
                        val format = audio.format
                        check(format.sampleRate > 0f && format.channels > 0) { "$resource: $format" }
                        "$name=${format.sampleRate.toInt()}Hz/${format.sampleSizeInBits}bit/${audio.frameLength}"
                    }
                }
            }
        }
        probe("linux voice capture") { com.nuvio.app.features.voice.VoiceAudio.microphones().size.let { "microphones=$it" } }
        probe("linux inhibitor") {
            val handle = LinuxInhibitionNative.acquire(Runnable { })
            LinuxInhibitionNative.release(handle)
            if (handle == 0L) "no backend (expected on a private bus)" else "acquired and released"
        }

        // SubtitleCharsetDetector falls back to UTF-8 without a word when one of these is missing.
        probe("linux charsets") {
            listOf(
                "windows-1250", "windows-1251", "windows-1252", "windows-1253", "windows-1254", "windows-1255",
                "windows-1256", "windows-1258", "windows-874", "TIS-620", "KOI8-R", "GB18030", "Big5", "Shift_JIS",
                "EUC-KR",
            ).onEach { name -> java.nio.charset.Charset.forName(name) }.size.toString()
        }

        // Found by name, so a build without it, or without its metadata, would only show as tracks
        // that do not play. Local preflights need -Pnuvio.innertubex=true too.
        probe("linux innertubex") {
            com.nuvio.app.features.music.MusicStreamFallbacks.active?.name
                ?: error("not in this image: built without -Pnuvio.innertubex=true, or its metadata is missing")
        }
        // kotlinx.serialization reaches an object's, a sealed base's or an enum's serializer by
        // reflection. Navigation builds every route's serializer right after sign-in, a screen the
        // signed-out smoke never shows; a native build once crashed there on TabsRoute (2026-10-18).
        probe("linux app serializers") {
            listOf(
                com.nuvio.app.TabsRoute::class.java,
                com.nuvio.app.DetailRoute::class.java,
                com.nuvio.app.features.catalog.CatalogTargetKind::class.java,
            ).joinToString(" ") { type -> kotlinx.serialization.serializer(type).descriptor.serialName.substringAfterLast('.') }
        }
    }

    /**
     * A few seconds of a generated local video through the bridge: JAWT surface, libmpv, the
     * WebKitGTK HUD with its exported page, and mpv-thread events into [NativePlayerEventSink].
     * `NUVIO_NATIVE_SELFTEST_MPV_OPTIONS` (`|`-separated) adds options for the environment, such as
     * naming the smoke container's software Vulkan device, which libplacebo never picks by itself.
     */
    private fun playback(): String {
        val source = Files.createTempFile("nuvio-selftest-", ".y4m")
        try {
            writeVideo(source)
            return withVideoFrame { _, host ->
                val events = ConcurrentHashMap.newKeySet<String>()
                val extra = System.getenv("NUVIO_NATIVE_SELFTEST_MPV_OPTIONS").orEmpty()
                    .split('|').map(String::trim).filter(String::isNotEmpty)
                val drawable = onEdt { LinuxAwtViewResolver.resolveNativeViewPointer(host) }
                val handle = NativePlayerBridge.create(
                    hostViewPtr = drawable, sourceUrl = source.toString(), sourceAudioUrl = null,
                    headerLines = emptyArray(), playWhenReady = true, initialPositionMs = 0L,
                    initialProgressFraction = 0.0, controlsPageUrl = NativePlayerBridge.controlsPageUrl,
                    nvidiaRtxSuperResolutionEnabled = false, nvidiaRtxHdrEnabled = false,
                    isAnimeContent = false, animeSvpFilter = null,
                    extraMpvOptions = (listOf("ao=null") + extra).toTypedArray(),
                    eventSink = NativePlayerEventSink { type, _ -> events += type.take(40) },
                )
                check(handle != 0L) { "create returned no player" }
                try {
                    var position = 0L
                    awaitTrue(20, { "position=$position events=${events.sorted()}" }) {
                        position = NativePlayerBridge.positionMs(handle)
                        position >= 1_000L && events.isNotEmpty()
                    }
                    NativePlayerBridge.setPaused(handle, true)
                    "position=${position}ms events=${events.size} (${events.sorted().take(6).joinToString()})"
                } finally {
                    NativePlayerBridge.dispose(handle)
                }
            }
        } finally {
            Files.deleteIfExists(source)
        }
    }

    private fun childEnvironment(): String {
        val process = hostProcessBuilder(listOf("env")).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        check(process.waitFor(5, TimeUnit.SECONDS)) { "env timed out" }
        val child = output.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val image = System.getProperty("jpackage.app-path")?.let { File(it).parentFile?.parent }
        val leaks = leakedEnvironment(child, image, sandboxed = System.getenv("FLATPAK_ID") != null)
        check(leaks.isEmpty()) { "child inherits $leaks" }
        return "${child.size} variables, none private"
    }

    /**
     * Names a host program must not see. In a Flatpak the child stays in the sandbox, whose paths
     * are the only ones it has, so only the loader's variables count there. `_` is the shell's.
     */
    internal fun leakedEnvironment(child: Map<String, String>, image: String?, sandboxed: Boolean): List<String> =
        child.filter { (name, value) ->
            name == "LD_LIBRARY_PATH" || name == "LD_PRELOAD" ||
                (!sandboxed && image != null && name != "_" && image in value)
        }.keys.sorted()

    /** Production MPRIS service on a private bus; a D-Bus call comes back on a GLib thread. */
    private fun mpris(): String {
        // Host programs: under the AppImage's library path dbus-daemon cannot start on a newer host.
        val daemon = hostProcessBuilder(listOf("dbus-daemon", "--session", "--nofork", "--print-address=1")).start()
        try {
            val address = checkNotNull(daemon.inputStream.bufferedReader().readLine()) { "dbus-daemon gave no address" }
            val name = "org.mpris.MediaPlayer2.NuvioSelfTest"
            val commands = LinkedBlockingQueue<String>()
            val owner = LinuxMprisSession(nativeMprisBackend(busName = name, busAddress = address), dispatch = { it() })
            try {
                val client = owner.client { method, _ -> commands += method }
                val token = client.newSource()
                client.publish(LinuxMprisState(token = token, trackId = "/org/mpris/MediaPlayer2/track/t$token",
                    title = "Self test", status = "Playing", durationUs = 10_000_000, canSeek = true))
                var reply = ""
                awaitTrue(10, { "PlaybackStatus reply: $reply" }) {
                    reply = gdbus(address, name, "org.freedesktop.DBus.Properties.Get", "org.mpris.MediaPlayer2.Player", "PlaybackStatus")
                    "Playing" in reply
                }
                gdbus(address, name, "org.mpris.MediaPlayer2.Player.Pause")
                val received = commands.poll(10, TimeUnit.SECONDS)
                check(received == "Pause") { "sink received $received" }
                client.close()
            } finally {
                owner.close()
                check(owner.awaitClosed(5_000)) { "MPRIS owner did not close" }
            }
            return "published, Pause delivered from the bus thread"
        } finally {
            daemon.destroy()
            daemon.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun gdbus(address: String, destination: String, method: String, vararg args: String): String {
        val process = hostProcessBuilder(
            listOf("gdbus", "call", "--address", address, "--dest", destination,
                "--object-path", "/org/mpris/MediaPlayer2", "--method", method) + args,
        ).redirectErrorStream(true).start()
        check(process.waitFor(5, TimeUnit.SECONDS)) { "gdbus timed out" }
        return process.inputStream.bufferedReader().readText().also { output ->
            check(process.exitValue() == 0) { "gdbus $method failed: ${output.trim()}" }
        }
    }

    private fun <T> withVideoFrame(block: (Frame, NativePlayerHost) -> T): T {
        val host = NativePlayerHost()
        val frame = onEdt {
            Frame("Nuvio native self-test").apply {
                isAutoRequestFocus = false
                focusableWindowState = false
                add(host)
                setSize(320, 180)
                isVisible = true
            }
        }
        try {
            awaitTrue(5, { "host peer not displayable" }) { host.isDisplayable }
            return block(frame, host)
        } finally {
            onEdt { frame.dispose() }
        }
    }

    /** 30 frames of 64x64 4:2:0 at 10 fps (3 s); mpv reads y4m without any codec. */
    private fun writeVideo(target: Path) {
        Files.newOutputStream(target).use { output ->
            output.write("YUV4MPEG2 W64 H64 F10:1 Ip A1:1 C420jpeg\n".toByteArray())
            val pixels = ByteArray(64 * 64 * 3 / 2) { 128.toByte() }
            repeat(30) { frame ->
                pixels.fill((32 + frame * 6).toByte(), 0, 64 * 64)
                output.write("FRAME\n".toByteArray())
                output.write(pixels)
            }
        }
    }

    private fun <T> onEdt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        // An Error thrown on the EDT does not reliably come back out of invokeAndWait.
        var outcome: Result<T> = Result.failure(IllegalStateException("did not run"))
        SwingUtilities.invokeAndWait { outcome = runCatching(block) }
        return outcome.getOrThrow()
    }

    private fun awaitTrue(seconds: Long, state: () -> String, condition: () -> Boolean) {
        // A condition may throw while the thing it polls is still coming up — the MPRIS probe's first
        // gdbus call races the name registration on the private bus it just started and fails with
        // ServiceUnknown (three smoke runs lost to it on 2026-12-08). A throw is a not-yet, not a
        // failure: keep retrying until the deadline, then surface the last error with the state.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var lastError: Throwable? = null
        while (true) {
            try {
                if (condition()) return
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                lastError = error
            }
            if (System.nanoTime() >= deadline) {
                val message = "timed out after ${seconds}s: ${state()}"
                throw (lastError?.let { IllegalStateException(message, it) } ?: IllegalStateException(message))
            }
            Thread.sleep(50)
        }
    }
}
