package com.vaultflow.desk.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bug fix 2026-12-26: with no interface chosen Desk listed Hyper-V and "Rust Wintun Tunnel" first, Wi-Fi last
 * (cut off), and stayed "Starting". Real LAN adapters must rank first and be auto-picked.
 */
class LanInterfaceRankingTest {
    private val hyperV = LanInterface("eth12", "Hyper-V Virtual Ethernet Adapter", "172.24.80.1")
    private val vEthernetWsl = LanInterface("eth13", "vEthernet (WSL (Hyper-V firewall))", "172.29.0.1")
    private val wintun = LanInterface("net7", "Rust Wintun Tunnel", "10.77.0.2")
    private val vbox = LanInterface("eth4", "VirtualBox Host-Only Ethernet Adapter", "192.168.56.1")
    private val wifi = LanInterface("wlan2", "Intel(R) Wi-Fi 6E AX211 160MHz", "192.168.1.23")
    private val ethernet = LanInterface("eth3", "Realtek PCIe GbE Family Controller Ethernet", "10.0.0.15")

    private val windowsLaptop = listOf(hyperV, vEthernetWsl, wintun, vbox, wifi)

    @Test
    fun realWifiRanksAboveVirtualAdaptersAndIsAutoPicked() {
        val ordered = LanInterfaces.order(windowsLaptop, defaultRoute = null)
        assertEquals(wifi, ordered.first())
        assertEquals(wifi, LanInterfaces.best(ordered))
        assertTrue(ordered.drop(1).all { it.isVirtual }, "every adapter after Wi-Fi is virtual: $ordered")
    }

    @Test
    fun defaultRouteAdapterWinsOverOtherRealAdapters() {
        val ordered = LanInterfaces.order(listOf(wifi, ethernet, hyperV), defaultRoute = "10.0.0.15")
        assertEquals(ethernet, ordered.first())
        // Without the route hint 192.168.x beats 10.x.
        assertEquals(wifi, LanInterfaces.order(listOf(ethernet, wifi), defaultRoute = null).first())
    }

    @Test
    fun virtualAdapterNeverWinsEvenWithTheDefaultRoute() {
        // A full-tunnel VPN can carry the default route: still not the LAN to listen on.
        val ordered = LanInterfaces.order(listOf(wintun, wifi), defaultRoute = "10.77.0.2")
        assertEquals(wifi, ordered.first())
    }

    @Test
    fun onlyVirtualAdaptersMeansNoAutoPick() {
        assertNull(LanInterfaces.best(LanInterfaces.order(listOf(hyperV, wintun, vbox), null)))
        for (v in listOf(hyperV, vEthernetWsl, wintun, vbox, LanInterface("eth9", "TAP-Windows Adapter V9", "10.8.0.2"), LanInterface("docker0", "Docker NAT", "172.17.0.1"))) {
            assertTrue(v.isVirtual, "$v is virtual")
        }
        assertTrue(!wifi.isVirtual && !ethernet.isVirtual)
    }

    @Test
    fun mdnsAnnouncementCarriesServiceInstanceAndAddress() {
        val name = MdnsAnnouncer.instanceName("n_0123456789ab", "OMEN-16 Laptop")
        assertEquals("n_0123456789ab OMEN-16 Laptop", name)
        assertTrue(MdnsAnnouncer.instanceName("n_0123456789ab", "x".repeat(100)).encodeToByteArray().size <= 63)
        val pkt = MdnsAnnouncer.response(name, "vf-n-0123456789ab.local", byteArrayOf(192.toByte(), 168.toByte(), 1, 23), 47811, "n_0123456789ab", 120)
        assertEquals(0x84, pkt[2].toInt() and 0xff, "response + authoritative")
        assertEquals(4, pkt[7].toInt(), "PTR, SRV, TXT, A")
        val text = String(pkt, Charsets.ISO_8859_1)
        assertTrue(text.contains("_vaultflow") && text.contains("_tcp") && text.contains("local") && text.contains("node=n_0123456789ab"))
        val ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 23)
        assertTrue(pkt.toList().windowed(4).any { it == ip.toList() }, "A record carries the LAN address")
    }
}
