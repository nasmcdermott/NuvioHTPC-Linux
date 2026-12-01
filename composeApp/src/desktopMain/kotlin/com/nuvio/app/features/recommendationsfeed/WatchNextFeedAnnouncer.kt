package com.nuvio.app.features.recommendationsfeed

import co.touchlab.kermit.Logger
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/*
 * The mDNS announcement (spec §1.3): `_watchnext._tcp` on the LAN interface, TXT `path=`,
 * `token=`, and a human-readable `name=`.
 *
 * DORMANT in v1, deliberately: the v1 server binds loopback, and an mDNS name resolves to
 * interface addresses that can never reach a loopback bind — the announced service would be
 * unreachable (found by the Bigscreen consumer's stage-3 rehearsal). The announcement comes back
 * in the same change as a wider bind, and that bind per §1.2 MUST carry the §1.4 token, so the
 * TXT then says token=1 and `announce` is called by the wider-bind configuration only.
 *
 * Consumers (KDNSSD on the Bigscreen side) browse this service type and build
 * `http://<host>:<port><path>` from the TXT record — no further spec change on either side.
 */

internal object WatchNextFeedAnnouncer {
    private val log = Logger.withTag("WatchNextFeed")

    /** Spec §1.3: the service type, instance slug, and TXT keys. */
    internal const val ServiceType = "_watchnext._tcp.local."
    internal const val InstanceName = "nuvio"
    internal val txt: Map<String, String>
        get() = mapOf(
            "path" to WatchNextFeedServer.FeedPath,
            "token" to "0",
            "name" to "Nuvio HTPC",
        )

    internal fun announce(port: Int) {
        if (port <= 0) return
        threadDaemon(name = "watch-next-feed-mdns") {
            runCatching {
                val address = lanAddress() ?: return@threadDaemon
                val jmdns = JmDNS.create(address, InstanceName)
                val info = ServiceInfo.create(
                    ServiceType,
                    InstanceName,
                    port,
                    /* weight = */ 0,
                    /* priority = */ 0,
                    txt,
                )
                jmdns.registerService(info)
                Runtime.getRuntime().addShutdownHook(
                    Thread({
                        runCatching {
                            jmdns.unregisterAllServices()
                            jmdns.close()
                        }
                    }, "watch-next-feed-mdns-shutdown"),
                )
                log.d { "Watch-Next feed announced on ${ServiceType.dropLast(6)} port $port" }
            }.onFailure { failure ->
                log.w(failure) { "Watch-Next mDNS announcement failed (feeds stay reachable via the drop directory and direct URL)" }
            }
        }
    }

    /** A site-local IPv4 on a running interface; mDNS cannot announce on loopback. */
    private fun lanAddress(): InetAddress? =
        java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { address ->
                !address.isLoopbackAddress && address is java.net.Inet4Address && address.isSiteLocalAddress
            }
}
