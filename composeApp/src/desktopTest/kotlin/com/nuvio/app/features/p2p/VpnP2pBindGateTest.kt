package com.nuvio.app.features.p2p

import com.nuvio.app.features.vpn.VpnBindController
import com.nuvio.app.features.vpn.VpnBindAvailability
import java.net.Socket
import java.nio.channels.DatagramChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The P2P half of the VPN bind (patches/0006-desktop-vpn-interface-bind.patch): under
 * STREAMS_AND_P2P / FULL_APP the session is pinned to the verified interface, and every
 * un-pinnable state answers with an explicit BLOCK — the gate must never hand the engine's create
 * an empty interface while protection is on.
 */
class VpnP2pBindGateTest {

    private class FakeLowLevel(var index: Int) : com.nuvio.app.features.vpn.VpnBindLowLevel {
        override fun ifIndex(ifName: String): Int = index
        override fun bindSocket(socket: Socket, ifName: String): Boolean = index > 0
        override fun bindDatagramChannel(channel: DatagramChannel, ifName: String): Boolean = index > 0
        override fun probe(): Boolean = index > 0
    }

    private val target = com.nuvio.app.features.vpn.VpnBindTarget("wg0", listOf("10.64.0.1"))

    @AfterTest
    fun reset() {
        VpnBindController.resetForTest()
    }

    @Test
    fun `off and streams modes leave the engine unbound`() {
        assertEquals(
            VpnP2pBind.Unbound,
            vpnP2pBind(state = VpnBindController.state(), engineSupportsBind = true),
        )
        VpnBindController.enable(
            VpnBindController.Mode.STREAMS, target,
            lowLevel = FakeLowLevel(5),
            availability = VpnBindAvailability.AVAILABLE,
        )
        assertEquals(
            VpnP2pBind.Unbound,
            vpnP2pBind(state = VpnBindController.state(), engineSupportsBind = true),
        )
    }

    @Test
    fun `verified p2p mode pins the engine to the interface`() {
        VpnBindController.enable(
            VpnBindController.Mode.STREAMS_AND_P2P, target,
            lowLevel = FakeLowLevel(5),
            availability = VpnBindAvailability.AVAILABLE,
        )
        val bind = vpnP2pBind(state = VpnBindController.state(), engineSupportsBind = true)
        assertEquals(VpnP2pBind.Pinned("wg0"), bind)
    }

    /** Reverting the gate's fail-closed rules would hand the engine a null interface: a leak. */
    @Test
    fun `unverified p2p mode blocks instead of handing over an unbound session`() {
        VpnBindController.enable(
            VpnBindController.Mode.STREAMS_AND_P2P, target,
            lowLevel = FakeLowLevel(0),
            availability = VpnBindAvailability.AVAILABLE,
        )
        val bind = vpnP2pBind(state = VpnBindController.state(), engineSupportsBind = true)
        assertTrue(bind is VpnP2pBind.Block, "$bind")
    }

    @Test
    fun `engine artifact without the bind patch blocks`() {
        VpnBindController.enable(
            VpnBindController.Mode.FULL_APP, target,
            lowLevel = FakeLowLevel(5),
            availability = VpnBindAvailability.AVAILABLE,
        )
        val bind = vpnP2pBind(state = VpnBindController.state(), engineSupportsBind = false)
        assertTrue(bind is VpnP2pBind.Block, "$bind")
    }
}
