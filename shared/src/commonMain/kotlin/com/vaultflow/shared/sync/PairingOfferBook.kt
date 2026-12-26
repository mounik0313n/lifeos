package com.vaultflow.shared.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One pairing offer shown as QR + text code. [payload] carries the one-time PSK: never log it. */
class PairingOffer internal constructor(
    val id: Long,
    val payload: PairingQrPayload,
    val createdAtMs: Long,
    val expiresAtMs: Long,
) {
    internal val psk: ByteArray = SyncSession.hexToBytes(payload.pskHex)

    /** Exact text for the QR and the copyable Desk<->Desk code (same JSON the phone will scan). */
    val code: String get() = payload.encode()

    override fun toString(): String = "PairingOffer(id=$id, node=${payload.nodeId}, expiresAt=$expiresAtMs)"
}

/** What the responder used for a handshake: a pairing offer's PSK, or nothing. */
data class PairingClaim(val offerId: Long, val psk: ByteArray) {
    override fun equals(other: Any?): Boolean = other is PairingClaim && other.offerId == offerId
    override fun hashCode(): Int = offerId.hashCode()
    override fun toString(): String = "PairingClaim(offerId=$offerId)"
}

/**
 * One-time pairing PSKs (ARCHITECTURE §9): 32 random bytes, valid [ttlMs] (10 min), single use,
 * held in memory only (never persisted, never logged). At most one offer is active: creating a
 * new one revokes the previous one.
 */
class PairingOfferBook(
    private val clockNowMs: () -> Long,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val randomPsk: () -> ByteArray = SyncKeyring::randomPsk,
) {
    private val mutex = Mutex()
    private var current: PairingOffer? = null
    private var consumed: Boolean = false
    private var nextId = 1L

    /** [tsHint] = the Desk's Tailscale listener "host:port" when bound (owner decision 2026-12-26), else null. */
    suspend fun create(nodeId: String, pubkeyHex: String, lanHint: String, tsHint: String? = null): PairingOffer = mutex.withLock {
        val now = clockNowMs()
        val offer = PairingOffer(
            id = nextId++,
            payload = PairingQrPayload(nodeId, pubkeyHex, SyncSession.bytesToHex(randomPsk()), lanHint, tsHint?.takeIf { it != lanHint }),
            createdAtMs = now,
            expiresAtMs = now + ttlMs,
        )
        current = offer
        consumed = false
        offer
    }

    /** The active (unexpired, unused) offer, if any. */
    suspend fun active(): PairingOffer? = mutex.withLock { activeLocked(clockNowMs()) }

    /** PSK the responder may try for an unknown initiator key, or null (expired / used / none). */
    suspend fun claimCandidate(): PairingClaim? = mutex.withLock {
        activeLocked(clockNowMs())?.let { PairingClaim(it.id, it.psk.copyOf()) }
    }

    /** Marks the offer used after a successful handshake. False if expired, replaced or already used. */
    suspend fun consume(offerId: Long): Boolean = mutex.withLock {
        val offer = activeLocked(clockNowMs()) ?: return@withLock false
        if (offer.id != offerId) return@withLock false
        consumed = true
        true
    }

    suspend fun cancel() = mutex.withLock {
        current = null
        consumed = false
    }

    private fun activeLocked(now: Long): PairingOffer? {
        val offer = current ?: return null
        if (consumed || now >= offer.expiresAtMs) return null
        return offer
    }

    companion object {
        const val DEFAULT_TTL_MS = 10 * 60 * 1000L
    }
}
