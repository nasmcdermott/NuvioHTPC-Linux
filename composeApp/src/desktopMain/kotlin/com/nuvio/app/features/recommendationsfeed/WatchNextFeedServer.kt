package com.nuvio.app.features.recommendationsfeed

import co.touchlab.kermit.Logger
import kotlinx.serialization.encodeToString
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

/*
 * The HTTP transport of the Watch-Next feed (spec §1.2): one GET on a fixed loopback port serving
 * the same document the drop-directory writer publishes.
 *
 * Deliberately JDK-httpserver rather than a Ktor server stack: one route, loopback only, no auth
 * in this configuration (§1.2 — loopback MAY serve unauthenticated; only wider binds MUST carry
 * the token). The transport is a superset of the drop directory, not a replacement: the file keeps
 * being written, and the server serves whatever the publisher last produced.
 */

internal object WatchNextFeedServer {
    private val log = Logger.withTag("WatchNextFeed")

    /** Fixed default port (spec §1.2); a busy port walks up through the fallback range. */
    const val DefaultPort = 11570
    private const val PortFallbacks = 10
    const val FeedPath = "/v1/watch-next.json"

    /** The encoded document the publisher last produced; the server serves this. */
    @Volatile internal var currentJson: String? = null

    @Volatile private var server: HttpServer? = null
    @Volatile internal var boundPort: Int = -1

    fun startInBackground() {
        if (server != null) return
        threadDaemon(name = "watch-next-feed-server") {
            // v1 does NOT announce over mDNS (spec §1.3 is optional): this server binds loopback
            // only, and an mDNS name resolves to interface addresses that can never reach a
            // loopback bind — found by the Bigscreen consumer's stage-3 rehearsal. Same-machine
            // consumers are served by the drop directory (§1.1); cross-machine consumers arrive
            // with the wider bind, which per §1.2 MUST carry the §1.4 token — that change announces
            // with token=1 and turns WatchNextFeedAnnouncer on. Until then the announcement stays
            // dormant rather than publishing an unreachable service.
            runCatching { start() }
                .onFailure { log.w(it) { "Watch-Next HTTP feed did not start" } }
        }
    }

    /** Returns the bound port, or -1. Synchronous so tests can await it. */
    internal fun start(portRangeStart: Int = DefaultPort): Int {
        val emptyFeed = WatchNextFeedJson.encodeToString(
            WatchNextFeedDocument(updatedAtMs = Instant.now().toEpochMilli()),
        )
        val pool = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "watch-next-feed-http").apply { isDaemon = true }
        }
        var bound = -1
        var candidate = portRangeStart
        while (bound == -1 && candidate < portRangeStart + PortFallbacks) {
            try {
                val created = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 8)
                created.createContext("/") { exchange -> serve(exchange, emptyFeed) }
                created.executor = pool
                created.start()
                server = created
                bound = created.address.port
            } catch (failure: java.io.IOException) {
                // Port taken (another app, or a second Nuvio copy): walk to the next candidate.
                log.d { "Watch-Next HTTP feed port $candidate busy" }
                candidate++
            }
        }
        boundPort = bound
        return bound
    }

    internal fun stop() {
        server?.stop(0)
        server = null
        boundPort = -1
    }

    private fun serve(exchange: HttpExchange, emptyFeed: String) {
        runCatching {
            when (exchange.requestMethod?.uppercase()) {
                "OPTIONS" -> {
                    exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
                    exchange.responseHeaders.add("Access-Control-Allow-Methods", "GET")
                    exchange.sendResponseHeaders(204, -1)
                }

                "GET" -> {
                    if (exchange.requestURI.path != FeedPath) {
                        exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
                        exchange.sendResponseHeaders(404, -1)
                    } else {
                        val body = currentJson ?: emptyFeed
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        // Open CORS on every route, the Stremio addon-protocol rule (spec §1.2).
                        exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                }

                else -> exchange.sendResponseHeaders(405, -1)
            }
        }.onFailure { failure -> log.w(failure) { "Watch-Next HTTP feed request failed" } }
        exchange.close()
    }
}

internal fun threadDaemon(name: String, block: () -> Unit) {
    Thread(block, name).apply { isDaemon = true }.start()
}
