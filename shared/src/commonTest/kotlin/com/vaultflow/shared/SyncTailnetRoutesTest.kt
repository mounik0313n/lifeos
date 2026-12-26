package com.vaultflow.shared

import com.vaultflow.shared.sync.DialCandidate
import com.vaultflow.shared.sync.DialRoute
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.PeerRoutes
import com.vaultflow.shared.sync.PipeDialOrder
import com.vaultflow.shared.sync.SyncAddresses
import com.vaultflow.shared.sync.SyncPeerTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Owner decision 2026-12-26 (sync over Tailscale): address classes, pairing code, route codec, LINK dial order. */
class SyncTailnetRoutesTest {
    private val pub = "ab".repeat(32)
    private val psk = "cd".repeat(32)

    @Test
    fun addressClasses() {
        for (a in listOf("100.64.0.1", "100.101.102.103", "100.127.255.254", "fd7a:115c:a1e0::1", "fd7a:115c:a1e0:ab12:4843:cd96:6258:b240")) {
            assertTrue(SyncAddresses.isTailnet(a), a)
            assertTrue(SyncAddresses.isDialable(a), a)
        }
        for (a in listOf("100.63.255.255", "100.128.0.1", "fd7a:115c:a1e1::1", "fd7a:115c::a1e0:1", "2001:db8::1", "fd7a:115c:a1e0::1%3")) {
            assertFalse(SyncAddresses.isTailnet(a), a)
        }
        for (a in listOf("192.168.1.20", "10.0.0.5", "172.20.1.1", "127.0.0.1", "169.254.3.4")) assertTrue(SyncAddresses.isLanV4(a), a)
        for (a in listOf("8.8.8.8", "172.32.0.1", "example.ts.net", "", "300.1.1.1", "1.2.3")) assertFalse(SyncAddresses.isDialable(a), a)
        assertEquals("100.101.1.2" to 47811, SyncAddresses.parseHostPort("100.101.1.2:47811"))
        assertEquals("fd7a:115c:a1e0::5" to 47811, SyncAddresses.parseHostPort("[fd7a:115c:a1e0::5]:47811"))
        assertNull(SyncAddresses.parseHostPort("laptop.tail1234.ts.net:47811"), "no host names: LINK never resolves DNS")
        assertNull(SyncAddresses.parseHostPort("100.101.1.2:0"))
        assertEquals("100.101.1.2:47811", SyncAddresses.normalizeManual(" 100.101.1.2 ", 47811))
        assertEquals("100.101.1.2:5000", SyncAddresses.normalizeManual("100.101.1.2:5000", 47811))
        assertEquals("[fd7a:115c:a1e0::5]:47811", SyncAddresses.normalizeManual("fd7a:115c:a1e0::5", 47811))
        assertNull(SyncAddresses.normalizeManual("8.8.8.8", 47811), "public addresses are refused")
        assertNull(SyncAddresses.normalizeManual("my-laptop", 47811))
    }

    @Test
    fun pairingCodeRoundTripWithAndWithoutTsHint() {
        val withTs = PairingQrPayload("n_desk", pub, psk, "192.168.1.20:47811", tsHint = "100.101.102.103:47811")
        assertEquals(withTs, PairingQrPayload.decode(withTs.encode()))
        assertTrue(withTs.encode().contains("\"tsHint\":\"100.101.102.103:47811\""))
        assertFalse(withTs.toString().contains(psk), "toString never prints the PSK")

        val without = PairingQrPayload("n_desk", pub, psk, "192.168.1.20:47811")
        assertEquals(without, PairingQrPayload.decode(without.encode()))
        assertFalse(without.encode().contains("tsHint"), "no Tailscale: the code keeps the old format")
    }

    @Test
    fun oldCodeWithoutTsHintStillParses() {
        // Exactly what a pre-Tailscale Desk printed.
        val old = """{"nodeId":"n_desk","pubkeyHex":"$pub","pskHex":"$psk","lanHint":"192.168.1.20:47811"}"""
        val p = PairingQrPayload.decode(old)
        assertEquals("192.168.1.20:47811", p.lanHint)
        assertNull(p.tsHint)
    }

    @Test
    fun tsHintMustBeATailnetAddress() {
        val bad = """{"nodeId":"n_desk","pubkeyHex":"$pub","pskHex":"$psk","lanHint":"192.168.1.20:47811","tsHint":"8.8.8.8:47811"}"""
        assertFailsWith<IllegalArgumentException> { PairingQrPayload.decode(bad) }
        val name = """{"nodeId":"n_desk","pubkeyHex":"$pub","pskHex":"$psk","lanHint":"192.168.1.20:47811","tsHint":"desk.tail1.ts.net:47811"}"""
        assertFailsWith<IllegalArgumentException> { PairingQrPayload.decode(name) }
    }

    @Test
    fun peerRoutesCodecIsBackwardCompatible() {
        assertEquals(PeerRoutes("192.168.1.20:47811"), PeerRoutes.decode("192.168.1.20:47811"), "old rows decode unchanged")
        assertEquals(PeerRoutes(""), PeerRoutes.decode(""), "phone rows (empty) decode unchanged")
        assertEquals("192.168.1.20:47811", PeerRoutes("192.168.1.20:47811").encode(), "no Tailscale: stored value unchanged")
        val full = PeerRoutes("192.168.1.20:47811", "100.101.102.103:47811", "[fd7a:115c:a1e0::5]:47811")
        assertEquals(full, PeerRoutes.decode(full.encode()))
        assertEquals(listOf("100.101.102.103:47811", "[fd7a:115c:a1e0::5]:47811"), full.fallbacks())
        val tsOnly = PeerRoutes("", "100.101.102.103:47811")
        assertEquals(tsOnly, PeerRoutes.decode(tsOnly.encode()))
    }

    @Test
    fun peerWithOnlyTailnetRouteIsStillDialable() {
        assertTrue(SyncPeerTarget("n", "192.168.1.20:47811").dialable)
        assertTrue(SyncPeerTarget("n", "", listOf("100.101.102.103:47811")).dialable, "triggers are not gated on the LAN")
        assertFalse(SyncPeerTarget("n", "").dialable, "a phone (never listens) is never dialled")
    }

    @Test
    fun linkConnectOrderIsLanThenNsdThenTailnetThenManual() {
        val tried = mutableListOf<DialCandidate>()
        val nsdCalls = mutableListOf<String>()
        val r = PipeDialOrder.dial(
            host = "192.168.1.20",
            port = 47811,
            serviceName = "n_desk",
            fallbacks = listOf("100.101.102.103:47811", "8.8.8.8:47811", "100.90.0.7:47811"),
            connectTimeoutMs = 10_000,
            nsd = { name, _ ->
                nsdCalls += name
                listOf("192.168.1.44" to 47811, "8.8.4.4" to 47811)
            },
            connect = { c -> tried += c; if (c.host == "100.90.0.7") "socket" else null },
        )
        assertEquals("socket", r)
        assertEquals(listOf("n_desk"), nsdCalls)
        assertEquals(
            listOf("192.168.1.20" to DialRoute.LAN_HINT, "192.168.1.44" to DialRoute.LAN_NSD, "100.101.102.103" to DialRoute.TAILNET, "100.90.0.7" to DialRoute.TAILNET),
            tried.map { it.host to it.route },
            "public NSD / fallback addresses are never dialled",
        )
        assertEquals(PipeDialOrder.LAN_TIMEOUT_MS, tried[0].timeoutMs, "LAN gets the short timeout")
        assertEquals(PipeDialOrder.LAN_TIMEOUT_MS, tried[1].timeoutMs)
        assertEquals(10_000, tried[2].timeoutMs, "the tailnet gets the full timeout")
    }

    @Test
    fun lanAnswersFirstSoTheTailnetIsNeverTried() {
        val tried = mutableListOf<String>()
        val r = PipeDialOrder.dial("192.168.1.20", 47811, "n", listOf("100.101.102.103:47811"), 10_000, nsd = { _, _ -> error("not reached") }, connect = { c -> tried += c.host; "s" })
        assertEquals("s", r)
        assertEquals(listOf("192.168.1.20"), tried)
    }

    @Test
    fun manualLanAddressAndDuplicatesAndNothingDialable() {
        val c = PipeDialOrder.candidates("192.168.1.20", 47811, listOf("192.168.1.20:47811", "10.0.0.9:47811"), 10_000)
        assertEquals(listOf(DialRoute.LAN_HINT, DialRoute.MANUAL), c.map { it.route }, "duplicates skipped; a LAN manual address is MANUAL")
        assertFalse(PipeDialOrder.hasAnyTarget("8.8.8.8", 443, listOf("example.com:1")))
        assertTrue(PipeDialOrder.hasAnyTarget("", 0, listOf("100.101.102.103:47811")), "blank LAN hint + tailnet hint is dialable")
        assertNull(PipeDialOrder.dial("", 0, "", listOf("1.1.1.1:53"), 1_000, nsd = null, connect = { "never" }))
    }
}
