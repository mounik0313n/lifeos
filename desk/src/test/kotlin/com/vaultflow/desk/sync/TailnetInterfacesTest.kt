package com.vaultflow.desk.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Owner decision 2026-12-26: which local address the Desk binds for Tailscale (pure, fake interface lists). */
class TailnetInterfacesTest {
    private fun ni(name: String, vararg addrs: String, up: Boolean = true, loopback: Boolean = false, display: String = name) =
        NetIfFacts(name, display, up, loopback, addrs.toList())

    @Test
    fun picksTheTailscaleCgnatAddress() {
        val list = listOf(
            ni("wlan0", "192.168.1.20", "fe80::1%wlan0", display = "Wi-Fi"),
            ni("eth3", "100.101.102.103", "fd7a:115c:a1e0::5", "fe80::9%eth3", display = "Tailscale"),
            ni("lo", "127.0.0.1", "::1", loopback = true),
        )
        assertEquals("100.101.102.103", TailnetInterfaces.select(list), "IPv4 preferred")
    }

    @Test
    fun cgnatAddressQualifiesEvenWhenTheAdapterHasAnotherName() {
        assertEquals("100.64.7.9", TailnetInterfaces.select(listOf(ni("utun4", "100.64.7.9"))))
    }

    @Test
    fun ipv6TailnetWhenThereIsNoIpv4() {
        assertEquals("fd7a:115c:a1e0::5", TailnetInterfaces.select(listOf(ni("tailscale0", "fd7a:115c:a1e0::5%12", "fe80::1%12"))))
    }

    @Test
    fun adapterNamedTailscaleWithPrivateAddressOnly() {
        assertEquals("10.20.0.3", TailnetInterfaces.select(listOf(ni("eth9", "10.20.0.3", display = "Tailscale Tunnel"))))
        // A public / global address on an adapter named Tailscale is never bound.
        assertNull(TailnetInterfaces.select(listOf(ni("eth9", "203.0.113.5", "2001:db8::5", display = "Tailscale"))))
        assertNull(TailnetInterfaces.select(listOf(ni("eth9", "169.254.1.1", "fe80::1", display = "Tailscale"))))
    }

    @Test
    fun neverWildcardPublicDownOrLoopback() {
        assertNull(TailnetInterfaces.select(emptyList()))
        assertNull(TailnetInterfaces.select(listOf(ni("wlan0", "192.168.1.20", "8.8.8.8"))), "plain LAN / public addresses are not Tailscale")
        assertNull(TailnetInterfaces.select(listOf(ni("tailscale0", "0.0.0.0", "::"))))
        assertNull(TailnetInterfaces.select(listOf(ni("tailscale0", "100.101.102.103", up = false))), "adapter down")
        assertNull(TailnetInterfaces.select(listOf(ni("lo", "100.101.102.103", loopback = true))))
        assertNull(TailnetInterfaces.select(listOf(ni("eth0", "100.128.0.1", "100.63.0.1"))), "outside 100.64.0.0/10")
    }
}
