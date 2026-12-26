package com.vaultflow.shared.sync

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.store.VaultFlowDatabase
import org.kotlincrypto.random.CryptoRand

/**
 * A paired peer as shown in Sync status (no secrets). [lanHint] is the classic "ip:port" (empty for a
 * phone); [routes] adds the tailnet hint and the owner-typed laptop address (owner decision 2026-12-26).
 */
data class PairedPeer(
    val node: String,
    val pubkeyHex: String,
    val lanHint: String,
    val lastAckSeq: Long,
    val lastAckHlc: String?,
    val lastSeenMs: Long,
    val pairedAtMs: Long,
    val routes: PeerRoutes = PeerRoutes(lanHint),
) {
    val tailnetHint: String? get() = routes.tailnet
    val manualAddress: String? get() = routes.manual
}

/**
 * Device-local sync key material (ARCHITECTURE §2.4, §9): this node's Noise static key and each
 * paired peer's pinned static key + session PSK. Everything lives in `local_*` tables of the
 * SQLCipher DB (H1 adds Keystore/DPAPI wrapping). Nothing here is logged or synced.
 *
 * A peer is "paired" only when BOTH its pin (`local_sync_peers`) and its session PSK
 * (`local_sync_peer_secrets`) exist; [unpair] deletes both, so its next handshake is refused.
 */
class SyncKeyring(
    private val database: VaultFlowDatabase,
    private val localNode: String,
    private val clockNowMs: () -> Long,
) {
    private val sync = database.syncQueries
    private val core = database.vaultFlowQueries

    /** Loads this node's static key, creating it (CSPRNG) on first use. */
    fun staticKey(): NoiseKeyPair {
        val existing = sync.selectIdentity().executeAsOneOrNull()
        if (existing != null && existing.node == localNode) {
            return NoiseKeyPair(existing.static_priv, SyncSession.hexToBytes(existing.static_pub))
        }
        check(existing == null) { "sync identity belongs to another node id" }
        val priv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val pub = platformNoiseCrypto().x25519PublicKey(priv)
        sync.insertIdentityIfAbsent(localNode, priv, SyncSession.bytesToHex(pub), clockNowMs())
        val row = checkNotNull(sync.selectIdentity().executeAsOneOrNull())
        return NoiseKeyPair(row.static_priv, SyncSession.hexToBytes(row.static_pub))
    }

    fun staticPublicHex(): String = SyncSession.bytesToHex(staticKey().publicKey)

    /** Session PSK for a paired peer node, or null if not (or no longer) paired. */
    fun sessionPskForNode(node: String): ByteArray? {
        if (core.selectSyncPeerByNode(node).executeAsOneOrNull() == null) return null
        return sync.selectPeerSecret(node).executeAsOneOrNull()?.session_psk
    }

    /** Node id of the paired peer whose pinned static key is [pubkeyHex], or null. */
    fun pairedNodeForPubkey(pubkeyHex: String): String? =
        sync.selectPeerNodeByPubkey(pubkeyHex).executeAsList().singleOrNull()

    fun isPaired(node: String): Boolean = sessionPskForNode(node) != null

    /**
     * Pins [node] + [pubkeyHex] and stores the session PSK (one transaction). [tailnetHint] is the pairing
     * code's `tsHint`; an owner-typed manual address from an earlier pairing is kept.
     */
    fun storePairedPeer(node: String, pubkeyHex: String, sessionPsk: ByteArray, lanHint: String, tailnetHint: String? = null) {
        require(sessionPsk.size == 32) { "session PSK must be 32 bytes" }
        require(node != localNode) { "cannot pair with own node" }
        val nowMs = clockNowMs()
        database.transaction {
            val previousManual = sync.selectPeerSecret(node).executeAsOneOrNull()?.let { PeerRoutes.decode(it.lan_hint).manual }
            val routes = PeerRoutes(lanHint, tailnetHint?.takeIf { it.isNotBlank() }, previousManual).encode()
            val existing = core.selectSyncPeerByNode(node).executeAsOneOrNull()
            core.upsertSyncPeer(
                node = node,
                pubkey = pubkeyHex.lowercase(),
                last_ack_hlc = existing?.last_ack_hlc,
                last_ack_seq = existing?.last_ack_seq ?: -1L,
                last_seen = nowMs,
            )
            sync.upsertPeerSecret(node, sessionPsk.copyOf(), routes, nowMs)
        }
    }

    /**
     * Sets (or clears with blank) the owner-typed "Laptop address (Tailscale)" for a paired peer. Accepts
     * only LAN / Tailscale IP literals (port defaults to the peer's LAN or tailnet port). False if the
     * peer is not paired or the address is not dialable. Device-local, never synced.
     */
    fun setManualAddress(node: String, input: String): Boolean {
        val row = sync.selectPeerSecret(node).executeAsOneOrNull() ?: return false
        val routes = PeerRoutes.decode(row.lan_hint)
        val manual = if (input.isBlank()) {
            null
        } else {
            val port = listOfNotNull(routes.lan.ifBlank { null }, routes.tailnet)
                .firstNotNullOfOrNull { SyncAddresses.parseHostPort(it)?.second } ?: DEFAULT_SYNC_PORT
            SyncAddresses.normalizeManual(input, port) ?: return false
        }
        sync.upsertPeerSecret(node, row.session_psk, routes.copy(manual = manual).encode(), row.paired_at)
        return true
    }

    /** Removes the pin and the session PSK; later handshakes from that key are refused. */
    fun unpair(node: String) {
        database.transaction {
            sync.deletePeerSecret(node)
            sync.deleteSyncPeer(node)
        }
    }

    fun pairedPeers(): List<PairedPeer> = sync.selectPairedPeers().executeAsList().map {
        val routes = PeerRoutes.decode(it.lan_hint)
        PairedPeer(
            node = it.node,
            pubkeyHex = it.pubkey,
            lanHint = routes.lan,
            routes = routes,
            lastAckSeq = it.last_ack_seq ?: -1L,
            lastAckHlc = it.last_ack_hlc,
            lastSeenMs = it.last_seen,
            pairedAtMs = it.paired_at,
        )
    }

    companion object {
        /** Desk's default sync port (DeskSyncSettings.DEFAULT_PORT); used when a typed address has none. */
        const val DEFAULT_SYNC_PORT = 47811

        fun randomPsk(): ByteArray = ByteArray(32).also { CryptoRand.nextBytes(it) }
    }
}
