package com.vaultflow.shared.sync

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.NoiseTransport
import com.vaultflow.shared.crypto.NoiseXXHandshake
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.model.NodeId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.kotlincrypto.hash.sha2.SHA256
import org.kotlincrypto.random.CryptoRand

/**
 * 6-digit pairing by numeric comparison with commitment (owner decision 2026-12-26, ARCHITECTURE §9),
 * like Bluetooth SSP. The 6 digits are NEVER a key: they only let the owner confirm that both screens
 * saw the same Noise XX handshake (a man in the middle runs two handshakes with different hashes, and
 * the commitment stops him from choosing his nonce after seeing the other side's).
 *
 *  1. initiator -> responder: [MAGIC] frame (selects pairing mode on the shared listener), then Noise XX.
 *  2. responder: C = SHA-256("vf-pair-commit" || Nd)            (Nd = 16 random bytes)
 *  3. initiator: Np                                              (16 random bytes)
 *  4. responder reveals Nd; the initiator checks C.
 *  5. both: SAS = first 20 bits of SHA-256("vf-pair-sas" || handshakeHash || Nd || Np) mod 1 000 000.
 *  6. initiator sends CONFIRM only after its owner taps Match (it carries the fresh 32-byte session PSK);
 *     the responder answers DONE ok only if ITS owner tapped Match too. Keys + PSK are pinned only then.
 * Nothing here logs digits, nonces, keys or PSKs.
 */
object SasPairing {
    const val NONCE_BYTES = 16
    const val WINDOW_MS = 5 * 60_000L
    const val MAX_ATTEMPTS = 3

    /** How long each side waits for its owner's tap. */
    const val DECISION_TIMEOUT_MS = 120_000L

    /** Frame read timeout while the other side's owner decides (decision timeout + slack). */
    const val IO_TIMEOUT_MS = DECISION_TIMEOUT_MS + 10_000L

    /** First frame of a pairing connection. Never 32 bytes, so it can't be an XXpsk3 message 1. */
    val MAGIC: ByteArray = "vf-sas-pair-v1".encodeToByteArray()
    internal val PROLOGUE = "vf-pair-sas-v1".encodeToByteArray()
    private val COMMIT_TAG = "vf-pair-commit".encodeToByteArray()
    private val SAS_TAG = "vf-pair-sas".encodeToByteArray()

    fun isMagic(frame: ByteArray): Boolean = frame.contentEquals(MAGIC)

    fun randomNonce(): ByteArray = ByteArray(NONCE_BYTES).also { CryptoRand.nextBytes(it) }

    fun commitment(nd: ByteArray): ByteArray = SHA256().digest(COMMIT_TAG + nd)

    fun verifyCommitment(c: ByteArray, nd: ByteArray): Boolean {
        val expected = commitment(nd)
        if (c.size != expected.size) return false
        var diff = 0
        for (i in c.indices) diff = diff or (c[i].toInt() xor expected[i].toInt())
        return diff == 0
    }

    /** 0..999 999. */
    fun sas(handshakeHash: ByteArray, nd: ByteArray, np: ByteArray): Int {
        val d = SHA256().digest(SAS_TAG + handshakeHash + nd + np)
        val first20 = ((d[0].toInt() and 0xff) shl 12) or ((d[1].toInt() and 0xff) shl 4) or ((d[2].toInt() and 0xff) ushr 4)
        return first20 % 1_000_000
    }

    /** "482 913". */
    fun format(sas: Int): String {
        val s = sas.toString().padStart(6, '0')
        return s.substring(0, 3) + " " + s.substring(3)
    }

    internal suspend fun handshake(ch: SyncFrameChannel, staticKey: NoiseKeyPair, initiator: Boolean): NoiseTransport {
        val crypto = platformNoiseCrypto()
        val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val hs = NoiseXXHandshake(crypto, initiator, PROLOGUE, staticKey, NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)))
        if (initiator) {
            ch.writeFrame(hs.writeMessage(ByteArray(0)))
            hs.readMessage(ch.readFrame(MAX_HANDSHAKE_FRAME))
            ch.writeFrame(hs.writeMessage(ByteArray(0)))
        } else {
            hs.readMessage(ch.readFrame(MAX_HANDSHAKE_FRAME))
            ch.writeFrame(hs.writeMessage(ByteArray(0)))
            hs.readMessage(ch.readFrame(MAX_HANDSHAKE_FRAME))
        }
        return hs.split()
    }

    internal suspend fun send(t: NoiseTransport, ch: SyncFrameChannel, text: String) =
        ch.writeFrame(t.sendCipher.encryptWithAd(ByteArray(0), text.encodeToByteArray()))

    internal suspend fun recv(t: NoiseTransport, ch: SyncFrameChannel): String =
        t.recvCipher.decryptWithAd(ByteArray(0), ch.readFrame(MAX_HANDSHAKE_FRAME)).decodeToString()

    internal fun hexOf(b: ByteArray) = SyncSession.bytesToHex(b)

    internal fun bytesOf(hex: String, n: Int): ByteArray {
        if (hex.length != n * 2 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) throw SasPairingException(SasPairingException.BAD_MESSAGE)
        return SyncSession.hexToBytes(hex)
    }
}

/** Why a 6-digit pairing stopped. [code] is a fixed token (safe to log / show). */
class SasPairingException(val code: String) : Exception(code) {
    companion object {
        const val COMMIT_MISMATCH = "commit_mismatch"
        const val REJECTED_HERE = "numbers_did_not_match_here"
        const val REJECTED_BY_PEER = "numbers_did_not_match_on_other_device"
        const val WINDOW_CLOSED = "pairing_window_closed"
        const val BAD_MESSAGE = "bad_message"
        const val ALREADY_PAIRED_OTHER_KEY = "already_paired_under_another_key"
        const val REFUSED = "pairing_refused"
    }
}

@Serializable
data class SasCommitWire(
    val kind: String = KIND,
    val node: String,
    val name: String,
    val c: String,
    val lanHint: String = "",
    val tsHint: String? = null,
) {
    companion object {
        const val KIND = "sas_commit"
    }
}

@Serializable
data class SasNonceWire(val kind: String = KIND, val node: String, val np: String) {
    companion object {
        const val KIND = "sas_nonce"
    }
}

@Serializable
data class SasRevealWire(val kind: String = KIND, val nd: String) {
    companion object {
        const val KIND = "sas_reveal"
    }
}

@Serializable
data class SasConfirmWire(val kind: String = KIND, val ok: Boolean, val sessionPskHex: String = "", val lanHint: String = "") {
    override fun toString(): String = "SasConfirmWire(ok=$ok)"

    companion object {
        const val KIND = "sas_confirm"
    }
}

@Serializable
data class SasDoneWire(val kind: String = KIND, val ok: Boolean) {
    companion object {
        const val KIND = "sas_done"
    }
}

/** What the initiator's owner compares. [digits] is "482 913": show it, never log it. */
data class SasPrompt(val digits: String, val peerNode: String, val peerName: String) {
    override fun toString(): String = "SasPrompt(peer=$peerNode, digits_len=${digits.count { it.isDigit() }})"
}

/** Initiator side (phone, or a Desk pairing another Desk). */
object SasInitiator {
    /**
     * Pairs over [ch] (already connected to [dialedAddress]). [decide] shows the digits and returns the
     * owner's Match (true) / Don't match (false); it should time out to false. Returns the peer node.
     */
    suspend fun pair(
        ch: SyncFrameChannel,
        localNode: String,
        keyring: SyncKeyring,
        dialedAddress: String,
        myLanHint: String,
        decide: suspend (SasPrompt) -> Boolean,
    ): String {
        ch.writeFrame(SasPairing.MAGIC)
        // The responder hangs up before the handshake when it is not in pairing mode (window closed / used up).
        val t = try {
            SasPairing.handshake(ch, keyring.staticKey(), initiator = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            throw SasPairingException(SasPairingException.WINDOW_CLOSED)
        }
        val peerPubHex = SasPairing.hexOf(t.remoteStaticPublicKey)
        val commit = runCatching { syncWireJson.decodeFromString<SasCommitWire>(SasPairing.recv(t, ch)) }.getOrNull()
            ?: throw SasPairingException(SasPairingException.WINDOW_CLOSED)
        if (commit.kind != SasCommitWire.KIND || !NodeId.isValid(commit.node) || commit.node == localNode) throw SasPairingException(SasPairingException.BAD_MESSAGE)
        val c = SasPairing.bytesOf(commit.c, 32)
        if (keyring.isPaired(commit.node)) {
            val pinned = keyring.pairedPeers().firstOrNull { it.node == commit.node }?.pubkeyHex
            if (pinned == null || !pinned.equals(peerPubHex, ignoreCase = true)) throw SasPairingException(SasPairingException.ALREADY_PAIRED_OTHER_KEY)
        }
        val np = SasPairing.randomNonce()
        SasPairing.send(t, ch, syncWireJson.encodeToString(SasNonceWire(node = localNode, np = SasPairing.hexOf(np))))
        val reveal = syncWireJson.decodeFromString<SasRevealWire>(SasPairing.recv(t, ch))
        val nd = SasPairing.bytesOf(reveal.nd, SasPairing.NONCE_BYTES)
        if (reveal.kind != SasRevealWire.KIND || !SasPairing.verifyCommitment(c, nd)) throw SasPairingException(SasPairingException.COMMIT_MISMATCH)
        val digits = SasPairing.format(SasPairing.sas(t.handshakeHash, nd, np))
        val match = decide(SasPrompt(digits, commit.node, commit.name.take(MAX_NAME)))
        if (!match) {
            runCatching { SasPairing.send(t, ch, syncWireJson.encodeToString(SasConfirmWire(ok = false))) }
            throw SasPairingException(SasPairingException.REJECTED_HERE)
        }
        val psk = SyncKeyring.randomPsk()
        SasPairing.send(t, ch, syncWireJson.encodeToString(SasConfirmWire(ok = true, sessionPskHex = SasPairing.hexOf(psk), lanHint = myLanHint)))
        val done = syncWireJson.decodeFromString<SasDoneWire>(SasPairing.recv(t, ch))
        if (done.kind != SasDoneWire.KIND || !done.ok) throw SasPairingException(SasPairingException.REJECTED_BY_PEER)
        val (lan, ts) = routesFor(commit, dialedAddress)
        keyring.storePairedPeer(commit.node, peerPubHex, psk, lan, ts)
        return commit.node
    }

    /**
     * Routes pinned for the peer (bug B2, 2026-12-26). The address we ACTUALLY dialed ranks first (it just
     * worked): a LAN dial is the LAN route; a tailnet dial is the tailnet route, with the peer's LAN hint as
     * the LAN route. Peer hints count only when [SyncAddresses.isRemoteRouteHint]: a peer's loopback or
     * link-local hint would make this device dial ITSELF, so it is never stored.
     */
    internal fun routesFor(commit: SasCommitWire, dialed: String): Pair<String, String?> {
        fun host(h: String?) = h?.let(SyncAddresses::parseHostPort)?.first
        fun remote(h: String?) = host(h)?.let(SyncAddresses::isRemoteRouteHint) == true
        fun tailnet(h: String?) = host(h)?.let(SyncAddresses::isTailnet) == true
        val dialedTs = tailnet(dialed)
        val lan = if (!dialedTs && host(dialed) != null) dialed else commit.lanHint.takeIf { remote(it) && !tailnet(it) } ?: dialed
        val ts = dialed.takeIf { dialedTs && it != lan }
            ?: commit.tsHint?.takeIf { remote(it) && tailnet(it) && it != lan }
        return lan to ts
    }

    const val MAX_NAME = 40
}

/** Final state of one pairing attempt on the responder (shown on Desk; fixed tokens only). */
enum class SasOutcome { PAIRED, MISMATCH_HERE, MISMATCH_PEER, LOCKED_OUT, EXPIRED, FAILED, CANCELLED }

/** Desk-side pairing window, observable by the Sync screen. [digits] is display-only. */
data class SasWindowState(
    val open: Boolean = false,
    val expiresAtMs: Long = 0L,
    val attemptsUsed: Int = 0,
    val digits: String? = null,
    val peerNode: String? = null,
    val awaitingDecision: Boolean = false,
    val outcome: SasOutcome? = null,
) {
    override fun toString(): String = "SasWindowState(open=$open, attempts=$attemptsUsed, showing=${digits != null}, outcome=$outcome)"
}

/**
 * The responder's "Pair a phone" window (owner decision 2026-12-26): open for [windowMs] (5 min), at most
 * [maxAttempts] pairing connections (then it closes: lockout), one at a time, single use (closes on
 * success), and "Don't match" on either side closes it. In memory only. [autoConfirm] answers Match by
 * itself: ONLY the Desk selftest sets it, never a normal run.
 */
class SasPairingWindow(
    private val clockNowMs: () -> Long,
    private val windowMs: Long = SasPairing.WINDOW_MS,
    private val maxAttempts: Int = SasPairing.MAX_ATTEMPTS,
    private val autoConfirm: Boolean = false,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(SasWindowState())
    val state: StateFlow<SasWindowState> = _state.asStateFlow()
    private var attemptSeq = 0L
    private var current: Long? = null
    private var decision: CompletableDeferred<Boolean>? = null

    suspend fun open() = mutex.withLock {
        decision?.complete(false)
        decision = null
        current = null
        _state.value = SasWindowState(open = true, expiresAtMs = clockNowMs() + windowMs)
    }

    suspend fun close(outcome: SasOutcome = SasOutcome.CANCELLED) = mutex.withLock { closeLocked(outcome) }

    suspend fun isOpen(): Boolean = mutex.withLock { openLocked() }

    /** Attempt id, or null (closed, expired, an attempt in progress, or no attempts left). */
    suspend fun beginAttempt(): Long? = mutex.withLock {
        if (!openLocked() || current != null) return@withLock null
        val s = _state.value
        if (s.attemptsUsed >= maxAttempts) {
            closeLocked(SasOutcome.LOCKED_OUT)
            return@withLock null
        }
        val id = ++attemptSeq
        current = id
        decision = CompletableDeferred()
        _state.value = s.copy(attemptsUsed = s.attemptsUsed + 1, digits = null, peerNode = null, awaitingDecision = false, outcome = null)
        id
    }

    suspend fun show(attempt: Long, digits: String, peerNode: String) = mutex.withLock {
        if (current != attempt) return@withLock
        _state.value = _state.value.copy(digits = digits, peerNode = peerNode, awaitingDecision = true)
        if (autoConfirm) decision?.complete(true)
    }

    /** The owner's tap on the Desk (Match / Don't match). */
    suspend fun decide(match: Boolean) = mutex.withLock {
        if (current == null || !_state.value.awaitingDecision) return@withLock
        decision?.complete(match)
        _state.value = _state.value.copy(awaitingDecision = false, outcome = if (match) null else SasOutcome.MISMATCH_HERE)
    }

    /** Waits for the owner's tap; false on timeout or when the window closed. */
    suspend fun awaitDecision(attempt: Long, timeoutMs: Long = SasPairing.DECISION_TIMEOUT_MS): Boolean {
        val d = mutex.withLock { decision.takeIf { current == attempt } } ?: return false
        return withTimeoutOrNull(timeoutMs) { d.await() } ?: false
    }

    /** Ends [attempt]: PAIRED / mismatch close the window; a failure closes it only once attempts are used up. */
    suspend fun finish(attempt: Long, outcome: SasOutcome) = mutex.withLock {
        if (current != attempt) return@withLock
        current = null
        decision?.complete(false)
        decision = null
        when (outcome) {
            SasOutcome.PAIRED, SasOutcome.MISMATCH_HERE, SasOutcome.MISMATCH_PEER, SasOutcome.EXPIRED -> closeLocked(outcome)
            else -> {
                if (_state.value.attemptsUsed >= maxAttempts) closeLocked(SasOutcome.LOCKED_OUT)
                else _state.value = _state.value.copy(digits = null, peerNode = null, awaitingDecision = false, outcome = outcome)
            }
        }
    }

    private fun openLocked(): Boolean {
        val s = _state.value
        if (s.open && clockNowMs() >= s.expiresAtMs) {
            if (current == null) closeLocked(SasOutcome.EXPIRED)
            return false
        }
        return s.open
    }

    private fun closeLocked(outcome: SasOutcome) {
        decision?.complete(false)
        decision = null
        current = null
        _state.value = _state.value.copy(open = false, digits = null, awaitingDecision = false, outcome = outcome)
    }
}

/** Responder side (Desk). The [SasPairing.MAGIC] frame was already read by the listener. */
object SasResponder {
    /**
     * After the Noise XX handshake [t]: commitment, reveal, SAS on [window], both confirmations, then
     * [complete] pins the initiator's static key + session PSK. Returns the paired node.
     */
    suspend fun serve(
        t: NoiseTransport,
        ch: SyncFrameChannel,
        attempt: Long,
        window: SasPairingWindow,
        localNode: String,
        localName: String,
        lanHint: String,
        tsHint: String?,
        complete: (remoteStaticHex: String, pair: SyncPairWire) -> Boolean,
    ): String {
        val nd = SasPairing.randomNonce()
        val commit = SasCommitWire(node = localNode, name = localName.take(SasInitiator.MAX_NAME), c = SasPairing.hexOf(SasPairing.commitment(nd)), lanHint = lanHint, tsHint = tsHint)
        SasPairing.send(t, ch, syncWireJson.encodeToString(commit))
        val nonce = syncWireJson.decodeFromString<SasNonceWire>(SasPairing.recv(t, ch))
        if (nonce.kind != SasNonceWire.KIND || !NodeId.isValid(nonce.node) || nonce.node == localNode) throw SasPairingException(SasPairingException.BAD_MESSAGE)
        val np = SasPairing.bytesOf(nonce.np, SasPairing.NONCE_BYTES)
        SasPairing.send(t, ch, syncWireJson.encodeToString(SasRevealWire(nd = SasPairing.hexOf(nd))))
        window.show(attempt, SasPairing.format(SasPairing.sas(t.handshakeHash, nd, np)), nonce.node)
        val confirm = syncWireJson.decodeFromString<SasConfirmWire>(SasPairing.recv(t, ch))
        if (confirm.kind != SasConfirmWire.KIND) throw SasPairingException(SasPairingException.BAD_MESSAGE)
        if (!confirm.ok) {
            window.finish(attempt, SasOutcome.MISMATCH_PEER)
            throw SasPairingException(SasPairingException.REJECTED_BY_PEER)
        }
        val mine = window.awaitDecision(attempt)
        if (!mine) {
            runCatching { SasPairing.send(t, ch, syncWireJson.encodeToString(SasDoneWire(ok = false))) }
            window.finish(attempt, SasOutcome.MISMATCH_HERE)
            throw SasPairingException(SasPairingException.REJECTED_HERE)
        }
        val pair = SyncPairWire(node = nonce.node, sessionPskHex = confirm.sessionPskHex, lanHint = confirm.lanHint)
        val remoteHex = SasPairing.hexOf(t.remoteStaticPublicKey)
        if (confirm.sessionPskHex.length != 64 || !complete(remoteHex, pair)) {
            runCatching { SasPairing.send(t, ch, syncWireJson.encodeToString(SasDoneWire(ok = false))) }
            throw SasPairingException(SasPairingException.REFUSED)
        }
        SasPairing.send(t, ch, syncWireJson.encodeToString(SasDoneWire(ok = true)))
        window.finish(attempt, SasOutcome.PAIRED)
        return nonce.node
    }
}
