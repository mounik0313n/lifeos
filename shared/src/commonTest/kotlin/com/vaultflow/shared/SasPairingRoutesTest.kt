package com.vaultflow.shared

import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeException
import com.vaultflow.shared.sync.SasCommitWire
import com.vaultflow.shared.sync.SasInitiator
import com.vaultflow.shared.sync.SyncAddresses
import com.vaultflow.shared.sync.isLocalNetworkDenied
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bug B2 (2026-12-26): pinned dial routes after 6-digit pairing never point at this device's own loopback. */
class SasPairingRoutesTest {
    private fun commit(lan: String = "", ts: String? = null) = SasCommitWire(node = "n_desk", name = "Laptop", c = "00", lanHint = lan, tsHint = ts)

    @Test
    fun loopbackHintNeverWinsOverTheDialedAddress() {
        val (lan, ts) = SasInitiator.routesFor(commit(lan = "127.0.0.1:47811"), "192.168.1.20:47811")
        assertEquals("192.168.1.20:47811", lan)
        assertNull(ts)
        assertFalse(listOfNotNull(lan, ts).any { it.startsWith("127.") })
    }

    @Test
    fun dialedLanAddressRanksFirstThenValidTailnetHint() {
        val (lan, ts) = SasInitiator.routesFor(commit(lan = "192.168.1.99:47811", ts = "100.101.102.103:47811"), "192.168.1.20:47811")
        assertEquals("192.168.1.20:47811", lan)
        assertEquals("100.101.102.103:47811", ts)
    }

    @Test
    fun dialedTailnetKeepsThePeerLanHintAndRejectsLoopbackOrLinkLocal() {
        assertEquals("192.168.1.99:47811" to "100.101.102.103:47811", SasInitiator.routesFor(commit(lan = "192.168.1.99:47811"), "100.101.102.103:47811"))
        for (bad in listOf("127.0.0.1:47811", "127.9.9.9:1", "169.254.3.4:47811")) {
            assertEquals("100.101.102.103:47811" to null, SasInitiator.routesFor(commit(lan = bad), "100.101.102.103:47811"), bad)
        }
    }

    @Test
    fun loopbackDialStaysUsableForSelftests() {
        // Only what THIS device dialed may be loopback (Desk selftest, same machine).
        assertEquals("127.0.0.1:5000" to null, SasInitiator.routesFor(commit(lan = "127.0.0.1:5000"), "127.0.0.1:5000"))
    }

    @Test
    fun remoteRouteHintClasses() {
        for (h in listOf("192.168.1.20", "10.0.0.5", "172.20.1.1", "100.101.102.103", "fd7a:115c:a1e0::1")) assertTrue(SyncAddresses.isRemoteRouteHint(h), h)
        for (h in listOf("127.0.0.1", "127.1.2.3", "169.254.3.4", "::1", "8.8.8.8", "")) assertFalse(SyncAddresses.isRemoteRouteHint(h), h)
    }

    @Test
    fun localNetworkDeniedIsTyped() {
        assertTrue(PipeException(PipeCodes.LOCAL_NETWORK_DENIED, "open failed").isLocalNetworkDenied())
        assertTrue(IllegalStateException("wrapped", PipeException(PipeCodes.LOCAL_NETWORK_DENIED, "x")).isLocalNetworkDenied())
        assertFalse(PipeException(PipeCodes.CONNECT_FAILED, "x").isLocalNetworkDenied())
    }
}
