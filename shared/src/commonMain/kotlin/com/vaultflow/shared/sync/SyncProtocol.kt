package com.vaultflow.shared.sync

import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.Events
import com.vaultflow.shared.store.HoldCause
import com.vaultflow.shared.store.RemoteApplyOutcome
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SyncHelloWire(
    val node: String,
    val lastAckHlc: String?,
    val lastAckSeq: Long,
)

@Serializable
data class SyncRawEventWire(
    val id: String,
    val hlc: String,
    val node: String,
    val seq: Long,
    val v: Int,
    val type: String,
    val entity: String,
    val entityId: String,
    val payloadHex: String,
    val actor: String,
    val caps: String?,
    val undoOf: String?,
    val sagaId: String?,
    val hash: String,
    val prevHash: String?,
)

@Serializable
data class SyncPushWire(
    val fromNode: String,
    val events: List<SyncRawEventWire>,
)

@Serializable
data class SyncAckWire(
    val fromNode: String,
    val forNode: String,
    val maxHlcApplied: String?,
    val maxSeqApplied: Long,
    val heldCount: Int,
    val quarantined: Boolean,
)

/**
 * The Desk pairing code (QR / text). [tsHint] (owner decision 2026-12-26) is the Desk's Tailscale
 * listener "host:port" when it is bound; optional, omitted from the JSON when null, so codes from older
 * Desks (no `tsHint` key) still parse and old-format codes are byte-identical when Tailscale is absent.
 */
@Serializable
data class PairingQrPayload(
    val nodeId: String,
    val pubkeyHex: String,
    val pskHex: String,
    val lanHint: String,
    val tsHint: String? = null,
) {
    fun encode(): String = json.encodeToString(this)

    /** Never prints the one-time PSK (Slice 7b: PSKs and keys are never logged). */
    override fun toString(): String = "PairingQrPayload(nodeId=$nodeId, pubkey=${pubkeyHex.take(8)}..., lanHint=$lanHint, tsHint=$tsHint)"

    companion object {
        private val json = Json { ignoreUnknownKeys = false }

        fun decode(raw: String): PairingQrPayload {
            val p = json.decodeFromString<PairingQrPayload>(raw)
            require(p.nodeId.isNotBlank()) { "nodeId must not be blank" }
            require(p.pubkeyHex.length == 64) { "pubkeyHex must be 32-byte hex" }
            require(p.pskHex.length == 64) { "pskHex must be 32-byte hex" }
            p.tsHint?.let { ts ->
                val hp = SyncAddresses.parseHostPort(ts)
                // Loopback is accepted only so the in-process selftests can stand in for the tailnet.
                require(hp != null && (SyncAddresses.isTailnet(hp.first) || hp.first.startsWith("127."))) { "tsHint must be a Tailscale address" }
            }
            return p
        }
    }
}

data class SyncScheduleConfig(
    val intervalMinutes: Int = 15,
    val debounceAfterWriteSec: Int = 5,
    val syncOnNightStart: Boolean = true,
)

sealed interface SyncMessage {
    data class Hello(
        val node: String,
        val lastAckHlc: String?,
        val lastAckSeq: Long,
    ) : SyncMessage

    data class Push(
        val fromNode: String,
        val events: List<RawEventRecord>,
    ) : SyncMessage

    data class Ack(
        val fromNode: String,
        val forNode: String,
        val maxHlcApplied: String?,
        val maxSeqApplied: Long,
        val heldCount: Int,
        val quarantined: Boolean,
    ) : SyncMessage
}

/**
 * Deterministic LAN sync session logic (ARCHITECTURE §9).
 * - `buildPush()` queries by `(node, seq)` with SQL `LIMIT` (never loads all events).
 * - Held / quarantined / rejected events **NEVER** advance `last_ack_seq`.
 * - Rejected events raise a deduplicated `local_warnings` row (`kind = "sync_rejected"`).
 * - Peer cursor & pinned key state live strictly in device-local `local_sync_peers`.
 */
class SyncSession(
    private val localNode: String,
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    val scheduleConfig: SyncScheduleConfig = SyncScheduleConfig(),
    /** Slice 7b: ConflictNote on concurrent same-field edits (§9). Null disables (simulation tests). */
    private val conflictDetector: SyncConflictDetector? = SyncConflictDetector(database, localNode, clockNowMs),
) {
    private val queries = database.vaultFlowQueries

    fun pinPeer(pairing: PairingQrPayload) {
        queries.upsertSyncPeer(
            node = pairing.nodeId,
            pubkey = pairing.pubkeyHex,
            last_ack_hlc = null,
            last_ack_seq = -1L,
            last_seen = clockNowMs(),
        )
    }

    /**
     * True only if [node] was paired via [pinPeer] AND [remotePubHex] equals its pinned static key.
     * Transports must call this before exchanging any HELLO/PUSH (ARCHITECTURE §9: both sides pin keys).
     */
    fun isPinned(node: String, remotePubHex: String): Boolean {
        val peer = queries.selectSyncPeerByNode(node).executeAsOneOrNull() ?: return false
        return peer.pubkey.equals(remotePubHex, ignoreCase = true)
    }

    fun createHello(peerNode: String): SyncMessage.Hello {
        val peer = queries.selectSyncPeerByNode(peerNode).executeAsOneOrNull()
        return SyncMessage.Hello(
            node = localNode,
            lastAckHlc = peer?.last_ack_hlc,
            lastAckSeq = peer?.last_ack_seq ?: -1L,
        )
    }

    /**
     * Next batch for the peer, capped by count ([maxBatch]) AND by encoded wire size ([maxBatchBytes], audit #7):
     * a batch never approaches the transport frame limit ([MAX_SYNC_FRAME_BYTES]), so the receiver can always
     * read it. At least one event is sent when it fits a frame on its own. A single event that can NEVER fit
     * ([maxEventBytes]) stops the batch before it and raises one deduplicated `sync_event_too_large` warning
     * (scope `node:seq`) instead of resending an unreadable frame every round; later events wait behind it
     * because the receiver's chain is gapless.
     */
    fun buildPush(
        hello: SyncMessage.Hello,
        maxBatch: Int = MAX_BATCH_SIZE,
        maxBatchBytes: Int = MAX_BATCH_BYTES,
        maxEventBytes: Int = MAX_EVENT_WIRE_BYTES,
    ): SyncMessage.Push {
        // Uses indexed SQL query with LIMIT — never loads the entire event log into memory.
        val rows = queries.selectEventsByNodeAfterSeq(
            node = localNode,
            seq = hello.lastAckSeq,
            value_ = maxBatch.toLong(),
        ).executeAsList()
        val out = ArrayList<RawEventRecord>(rows.size)
        var used = PUSH_ENVELOPE_BYTES + localNode.length
        for (row in rows) {
            val rec = row.toRawRecord()
            val size = estimateWireBytes(rec)
            if (size > maxEventBytes) {
                val nowMs = clockNowMs()
                queries.insertWarningIfAbsent(
                    id = Id.uuidv7(nowMs).value,
                    kind = WARN_SYNC_EVENT_TOO_LARGE,
                    scope = "${rec.node}:${rec.seq}",
                    severity = "error",
                    message_code = "sync_event_too_large_kib=${size / 1024}",
                    created_at = nowMs,
                )
                break
            }
            if (out.isNotEmpty() && used + size > maxBatchBytes) break
            out.add(rec)
            used += size
        }
        return SyncMessage.Push(fromNode = localNode, events = out)
    }

    suspend fun receivePush(push: SyncMessage.Push, peerPubkey: String = "pinned"): SyncMessage.Ack {
        val existingPeer = queries.selectSyncPeerByNode(push.fromNode).executeAsOneOrNull()
        var contiguousSeq = existingPeer?.last_ack_seq ?: -1L
        var maxHlc = existingPeer?.last_ack_hlc
        var heldCount = 0
        var quarantined = false
        var stoppedAdvancing = false

        for (record in push.events.sortedBy { it.seq }) {
            val outcome = when {
                // A peer may only push its own node's events (identity is bound to the pinned key).
                record.node != push.fromNode -> RemoteApplyOutcome.Rejected(record.node, record.id, "foreign_node")
                else -> try {
                    eventStore.applyRemote(record)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Unknown/newer payload type, malformed HLC, bad JSON: hold instead of aborting the session.
                    RemoteApplyOutcome.Rejected(record.node, record.id, "undecodable:${e::class.simpleName}")
                }
            }
            when (outcome) {
                is RemoteApplyOutcome.Applied -> {
                    // LWW already applied by the Projector; only records a device-local note.
                    runCatching { conflictDetector?.check(record) }
                    if (!stoppedAdvancing && record.seq == contiguousSeq + 1L) {
                        contiguousSeq = record.seq
                        if (maxHlc == null || record.hlc > maxHlc) maxHlc = record.hlc
                    }
                }
                is RemoteApplyOutcome.Duplicate -> {
                    if (!stoppedAdvancing && record.seq == contiguousSeq + 1L) {
                        contiguousSeq = record.seq
                        if (maxHlc == null || record.hlc > maxHlc) maxHlc = record.hlc
                    }
                }
                is RemoteApplyOutcome.Held -> {
                    // Audit #9: a seq gap / chain fork is never held silently. Only the FIRST stop of a batch
                    // raises it (later events are held only because of that first one).
                    if (!stoppedAdvancing && (outcome.cause == HoldCause.SEQ_GAP || outcome.cause == HoldCause.FORK)) {
                        val nowMs = clockNowMs()
                        val gap = outcome.cause == HoldCause.SEQ_GAP
                        queries.insertWarningIfAbsent(
                            id = Id.uuidv7(nowMs).value,
                            kind = if (gap) WARN_SYNC_GAP else WARN_SYNC_FORK,
                            scope = push.fromNode,
                            severity = "warn",
                            message_code = "${if (gap) "sync_gap" else "sync_fork"}:expected=${outcome.expectedSeq}:got=${record.seq}",
                            created_at = nowMs,
                        )
                    }
                    stoppedAdvancing = true
                    heldCount++
                }
                is RemoteApplyOutcome.Quarantined -> {
                    stoppedAdvancing = true
                    quarantined = true
                    heldCount++
                }
                is RemoteApplyOutcome.Rejected -> {
                    stoppedAdvancing = true
                    heldCount++
                    val nowMs = clockNowMs()
                    queries.insertWarningIfAbsent(
                        id = Id.uuidv7(nowMs).value,
                        kind = WARN_SYNC_REJECTED,
                        scope = "${push.fromNode}:${record.id}",
                        severity = "warn",
                        message_code = "sync_event_rejected",
                        created_at = nowMs,
                    )
                }
            }
        }

        queries.upsertSyncPeer(
            node = push.fromNode,
            pubkey = existingPeer?.pubkey ?: peerPubkey,
            last_ack_hlc = maxHlc,
            last_ack_seq = contiguousSeq,
            last_seen = clockNowMs(),
        )

        return SyncMessage.Ack(
            fromNode = localNode,
            forNode = push.fromNode,
            maxHlcApplied = maxHlc,
            maxSeqApplied = contiguousSeq,
            heldCount = heldCount,
            quarantined = quarantined,
        )
    }

    private fun Events.toRawRecord(): RawEventRecord = RawEventRecord(
        id = id, hlc = hlc, node = node, seq = seq, v = v.toInt(), type = type,
        entity = entity, entityId = entity_id, payloadBytes = payload, actor = actor,
        caps = caps, undoOf = undo_of, sagaId = saga_id, hash = hash, prevHash = prev_hash,
    )

    companion object {
        const val MAX_BATCH_SIZE = 500
        const val WARN_SYNC_REJECTED = "sync_rejected"
        const val WARN_SYNC_EVENT_TOO_LARGE = "sync_event_too_large"
        const val WARN_SYNC_GAP = "sync_gap"
        const val WARN_SYNC_FORK = "sync_fork"

        /** Largest encrypted PUSH frame any transport accepts (desk TCP and the phone LINK pipe must agree). */
        const val MAX_SYNC_FRAME_BYTES = MAX_SYNC_FRAME

        /** Byte budget of one PUSH batch (encoded JSON), far below [MAX_SYNC_FRAME_BYTES]. */
        const val MAX_BATCH_BYTES = 4 * 1024 * 1024

        /** One event larger than this (encoded) can never be framed; it raises `sync_event_too_large`. */
        const val MAX_EVENT_WIRE_BYTES = MAX_SYNC_FRAME_BYTES - 256 * 1024

        private const val PUSH_ENVELOPE_BYTES = 64

        /**
         * "Resync from peer" (audit #9 resolve path for `sync_gap` / `sync_fork`): moves this device's cursor for
         * [peerNode] back to the last event of that node actually stored here, so the peer re-sends everything
         * after it next session (duplicates are idempotent), and lifts both warnings. A real fork (peer restored
         * an older backup and wrote new events) re-raises `sync_fork` on the next session: that peer must be
         * restored from a newer backup or unpaired and re-paired.
         */
        fun resyncCursorFromStore(database: VaultFlowDatabase, peerNode: String, nowMs: Long): Long {
            val q = database.vaultFlowQueries
            return database.transactionWithResult {
                val last = q.selectLastEventForNode(peerNode).executeAsOneOrNull()
                val peer = q.selectSyncPeerByNode(peerNode).executeAsOneOrNull()
                val seq = last?.seq ?: -1L
                if (peer != null) {
                    q.upsertSyncPeer(node = peerNode, pubkey = peer.pubkey, last_ack_hlc = last?.hlc, last_ack_seq = seq, last_seen = peer.last_seen)
                }
                q.resolveWarningByKindAndScope(nowMs, WARN_SYNC_GAP, peerNode)
                q.resolveWarningByKindAndScope(nowMs, WARN_SYNC_FORK, peerNode)
                seq
            }
        }

        /**
         * Upper bound of one event's UTF-8 size inside the PUSH JSON: payload travels hex (2 bytes per byte);
         * every text field is counted 3x so JSON escaping / multi-byte characters can never under-count.
         */
        fun estimateWireBytes(r: RawEventRecord): Int {
            var text = r.id.length + r.hlc.length + r.node.length + r.type.length + r.entity.length +
                r.entityId.length + r.actor.length + r.hash.length
            text += (r.caps?.length ?: 0) + (r.undoOf?.length ?: 0) + (r.sagaId?.length ?: 0) + (r.prevHash?.length ?: 0)
            val total = 2L * r.payloadBytes.size + 3L * text + 256L
            return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        fun bytesToHex(b: ByteArray): String {
            val hex = "0123456789abcdef"
            return buildString(b.size * 2) {
                for (x in b) {
                    val v = x.toInt() and 0xFF
                    append(hex[v ushr 4])
                    append(hex[v and 0x0F])
                }
            }
        }

        fun hexToBytes(s: String): ByteArray = ByteArray(s.length / 2) { i ->
            s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

        fun SyncMessage.Push.toWire(): SyncPushWire = SyncPushWire(
            fromNode = fromNode,
            events = events.map {
                SyncRawEventWire(
                    it.id, it.hlc, it.node, it.seq, it.v, it.type, it.entity, it.entityId,
                    bytesToHex(it.payloadBytes), it.actor, it.caps, it.undoOf, it.sagaId, it.hash, it.prevHash,
                )
            },
        )

        fun SyncPushWire.toDomain(): SyncMessage.Push = SyncMessage.Push(
            fromNode = fromNode,
            events = events.map {
                RawEventRecord(
                    it.id, it.hlc, it.node, it.seq, it.v, it.type, it.entity, it.entityId,
                    hexToBytes(it.payloadHex), it.actor, it.caps, it.undoOf, it.sagaId, it.hash, it.prevHash,
                )
            },
        )
    }
}
