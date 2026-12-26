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
internal data class LanInterface(val name: String, val displayName: String, val address: String)

internal object LanInterfaces {
    fun list(): List<LanInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress && !it.isAnyLocalAddress && !it.isLoopbackAddress }
                    .map { LanInterface(ni.name, ni.displayName ?: ni.name, it.hostAddress) }
            }
            .sortedBy { it.address }
    }.getOrDefault(emptyList())
}
