package com.vaultflow.desk.sync

import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Properties

/**
 * Device-local Desk sync settings (`<profile>/sync.properties`). Sync is OFF until the owner turns it
 * on and picks a LAN interface. There is deliberately no "all interfaces" option (ARCHITECTURE §19).
 */
internal data class DeskSyncSettings(
    val enabled: Boolean = false,
    val bindAddress: String = "",
    val port: Int = DEFAULT_PORT,
    /** Also listen on the Tailscale interface when one is up (owner decision 2026-12-26). Never "all interfaces". */
    val tailscale: Boolean = true,
) {
    companion object {
        const val DEFAULT_PORT = 47811
    }
}

internal class DeskSyncSettingsStore(profileDir: File) {
    val file = File(profileDir, FILE_NAME)

    fun load(): DeskSyncSettings {
        if (!file.exists()) return DeskSyncSettings()
        val p = Properties()
        runCatching { file.reader(Charsets.UTF_8).use { p.load(it) } }.onFailure { return DeskSyncSettings() }
        val port = p.getProperty("port")?.trim()?.toIntOrNull()?.takeIf { it in 0..65535 } ?: DeskSyncSettings.DEFAULT_PORT
        return DeskSyncSettings(
            enabled = p.getProperty("enabled")?.trim() == "true",
            bindAddress = p.getProperty("bind_address")?.trim().orEmpty(),
            port = port,
            tailscale = p.getProperty("tailscale")?.trim() != "false",
        )
    }

    fun save(s: DeskSyncSettings) {
        val p = Properties()
        p.setProperty("enabled", s.enabled.toString())
        p.setProperty("bind_address", s.bindAddress)
        p.setProperty("port", s.port.toString())
        p.setProperty("tailscale", s.tailscale.toString())
        file.writer(Charsets.UTF_8).use { p.store(it, "VaultFlow Desk LAN sync (device-local)") }
    }

    companion object {
        const val FILE_NAME = "sync.properties"
    }
}

/** A bindable LAN interface address: up, not loopback, IPv4, site-local (10/8, 172.16/12, 192.168/16). */
internal data class LanInterface(val name: String, val displayName: String, val address: String) {
    /** Hyper-V / WSL / VM / VPN-tunnel adapters: never auto-picked, listed last. */
    val isVirtual: Boolean get() = LanInterfaces.isVirtualName("$name $displayName")
}

internal object LanInterfaces {
    /** Up, site-local IPv4 addresses, best first ([rank]). Tailscale (100.64/10) is not site-local: it stays separate. */
    fun list(): List<LanInterface> = runCatching {
        val all = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress && !it.isAnyLocalAddress && !it.isLoopbackAddress }
                    .map { LanInterface(ni.name, ni.displayName ?: ni.name, it.hostAddress) }
            }
        // No route probe (it would need an unbound socket, refused by verifyServerSocketsBound): name + subnet rank.
        order(all, defaultRoute = null)
    }.getOrDefault(emptyList())

    /** The interface the owner most likely means when none is chosen: the best-ranked real (non-virtual) one. */
    fun best(list: List<LanInterface>): LanInterface? = list.firstOrNull { !it.isVirtual }

    private val VIRTUAL = Regex(
        """hyper-v|vethernet|\bwsl\b|virtualbox|vmware|wintun|\btap\b|tap-windows|loopback|docker|\bvirtual\b|vpn|tunnel""",
        RegexOption.IGNORE_CASE,
    )
    private val REAL = Regex("""wi-?fi|wireless|wlan|ethernet|\beth\d|802\.11""", RegexOption.IGNORE_CASE)

    fun isVirtualName(text: String): Boolean = VIRTUAL.containsMatchIn(text)

    /**
     * Higher = better: the adapter carrying the default route, then real Wi-Fi / Ethernet names, then
     * 192.168/16 over 10/8 over 172.16/12 (Hyper-V and WSL hand out 172.x); virtual adapters sink to the bottom.
     */
    fun rank(i: LanInterface, defaultRoute: String?): Int {
        var score = 0
        if (i.isVirtual) score -= 1_000
        if (defaultRoute != null && i.address == defaultRoute) score += 500
        if (REAL.containsMatchIn("${i.name} ${i.displayName}")) score += 100
        score += when {
            i.address.startsWith("192.168.") -> 30
            i.address.startsWith("10.") -> 20
            else -> 10
        }
        return score
    }

    fun order(list: List<LanInterface>, defaultRoute: String?): List<LanInterface> =
        list.sortedWith(compareByDescending<LanInterface> { rank(it, defaultRoute) }.thenBy { it.address })
}
