package com.vaultflow.desk.sync

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Robustness audit 2026-12-26: the Tailscale listener was only re-bound when its ADDRESS changed, so a listener
 * whose socket died (adapter reset, sleep) stayed dead. The 60 s health check now re-binds it. Real sockets on
 * loopback (127.0.0.1 = LAN, 127.0.0.2 standing in for the 100.x tailnet address).
 */
class ListenerHealthTest {
    private val nodes = mutableListOf<DeskSyncNode>()

    private fun node(name: String, tailnet: (() -> String?)?): DeskSyncNode {
        val dir = Files.createTempDirectory("vf-health-$name").toFile()
        return DeskSyncNode(dir, autoTick = false, tailnet = tailnet, loopbackMode = true, interfaces = { emptyList() }).also { nodes += it }
    }

    @AfterTest
    fun tearDown() {
        nodes.forEach { it.close() }
        nodes.forEach { n -> runCatching { n.profileDir.deleteRecursively() } }
    }

    @Test
    fun healthyListenersAreLeftAlone() = runBlocking {
        val desk = node("ok", tailnet = { "127.0.0.2" })
        desk.start()
        assertNotNull(desk.sync.state.value.tailnet)
        assertTrue(desk.sync.state.value.tailnetDetected, "Tailscale up: the firewall/profile hint shows")
        assertNull(desk.sync.healthCheck())
        assertEquals(0, desk.sync.state.value.rebinds)
    }

    @Test
    fun deadTailnetListenerIsReBound() = runBlocking {
        val desk = node("dead", tailnet = { "127.0.0.2" })
        desk.start()
        val before = assertNotNull(desk.sync.state.value.tailnet)
        desk.sync.simulateListenerLossForTest()
        Thread.sleep(200) // the accept loop notices the closed socket and stops
        assertEquals("dead_listener", desk.sync.healthCheck())
        val after = assertNotNull(desk.sync.state.value.tailnet, desk.sync.state.value.listenerStatus)
        assertTrue(before.startsWith("127.0.0.2:") && after.startsWith("127.0.0.2:"), after)
        // Port 0 here (ephemeral) so the port may change; LAN and Tailscale still share it, as in production.
        assertEquals(desk.sync.state.value.listening!!.substringAfter(':'), after.substringAfter(':'), "same port on LAN and Tailscale")
        assertEquals(1, desk.sync.state.value.rebinds)
        assertFalse(desk.sync.tailnetBoundAddress!!.isAnyLocalAddress, "never the wildcard")
        // The new listener really accepts connections.
        java.net.Socket("127.0.0.2", after.substringAfter(':').toInt()).use { assertTrue(it.isConnected) }
        assertNull(desk.sync.healthCheck(), "healthy again: no second re-bind")
    }

    @Test
    fun syncOffMeansNoHealthAction() = runBlocking {
        val desk = node("off", tailnet = { null })
        desk.start(enable = false)
        assertNull(desk.sync.healthCheck())
        assertFalse(desk.sync.state.value.tailnetDetected)
    }

    @Test
    fun hintIsReadOnlyText() {
        // The app only TELLS the owner what to run; it never runs netsh / admin commands itself.
        assertTrue(TAILNET_FIREWALL_HINT.contains("Get-NetConnectionProfile -InterfaceAlias Tailscale"))
        assertTrue(TAILNET_FIREWALL_HINT.contains("scripts/sync-firewall.ps1 -Apply"))
    }
}
