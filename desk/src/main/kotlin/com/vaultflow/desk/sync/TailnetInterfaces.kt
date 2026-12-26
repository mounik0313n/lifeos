package com.vaultflow.desk.sync

import com.vaultflow.shared.sync.SyncAddresses
import java.net.NetworkInterface

/** One OS network interface as plain facts (so selection is a pure function, testable with fakes). */
internal data class NetIfFacts(
    val name: String,
    val displayName: String,
    val up: Boolean,
    val loopback: Boolean,
    val addresses: List<String>,
)

/**
 * Tailscale listener address selection (owner decision 2026-12-26: Desk binds LAN + Tailscale only).
 * An address qualifies when the interface is up, not loopback, and EITHER
 * - the address is in Tailscale's ranges (100.64.0.0/10, fd7a:115c:a1e0::/48), OR
 * - the adapter is named "Tailscale" and the address is private (site-local IPv4 or ULA fc00::/7).
 * Never the wildcard, never a public / global address. IPv4 is preferred over IPv6.
 */
internal object TailnetInterfaces {
    fun select(interfaces: List<NetIfFacts>): String? {
        val candidates = interfaces.filter { it.up && !it.loopback }.flatMap { ni ->
            val named = ni.name.contains("tailscale", ignoreCase = true) || ni.displayName.contains("tailscale", ignoreCase = true)
            ni.addresses.map { it.substringBefore('%') }.filter { a -> qualifies(a, named) }
        }
        return candidates.firstOrNull { SyncAddresses.parseIpv4(it) != null } ?: candidates.firstOrNull()
    }

    private fun qualifies(address: String, namedTailscale: Boolean): Boolean {
        // The unspecified (wildcard) addresses fail every range check below, so they can never qualify.
        if (address.isBlank()) return false
        if (SyncAddresses.isTailnet(address)) return true
        if (!namedTailscale) return false
        val v4 = SyncAddresses.parseIpv4(address)
        if (v4 != null) return SyncAddresses.isLanV4(address) && v4[0] != 127 && !(v4[0] == 169 && v4[1] == 254)
        // ULA fc00::/7 only (never global, never link-local fe80::/10).
        if (!SyncAddresses.isIpv6Literal(address)) return false
        val first = address.substringBefore(':').ifEmpty { "0" }.toIntOrNull(16) ?: return false
        return first and 0xfe00 == 0xfc00
    }

    /** Live OS interfaces (Desk only). Errors mean "no Tailscale", never a wildcard bind. */
    fun live(): List<NetIfFacts> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().map { ni ->
            NetIfFacts(
                name = ni.name,
                displayName = ni.displayName ?: ni.name,
                up = runCatching { ni.isUp }.getOrDefault(false),
                loopback = runCatching { ni.isLoopback }.getOrDefault(true),
                addresses = ni.inetAddresses.toList().mapNotNull { it.hostAddress },
            )
        }
    }.getOrDefault(emptyList())

    fun detect(): String? = select(live())
}
