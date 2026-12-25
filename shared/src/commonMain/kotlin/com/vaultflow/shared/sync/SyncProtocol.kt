package com.vaultflow.shared.sync

import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.Events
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

@Serializable
data class PairingQrPayload(
    val nodeId: String,
    val pubkeyHex: String,
    val pskHex: String,
    val lanHint: String,
) {
    fun encode(): String = json.encodeToString(this)

    /** Never prints the one-time PSK (Slice 7b: PSKs and keys are never logged). */
    override fun toString(): String = "PairingQrPayload(nodeId=$nodeId, pubkey=${pubkeyHex.take(8)}..., lanHint=$lanHint)"

    companion object {
        private val json = Json { ignoreUnknownKeys = false }

        fun decode(raw: String): PairingQrPayload {
            val p = json.decodeFromString<PairingQrPayload>(raw)
            require(p.nodeId.isNotBlank()) { "nodeId must not be blank" }
            require(p.pubkeyHex.length == 64) { "pubkeyHex must be 32-byte hex" }
            require(p.pskHex.length == 64) { "pskHex must be 32-byte hex" }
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

    fun buildPush(hello: SyncMessage.Hello, maxBatch: Int = MAX_BATCH_SIZE): SyncMessage.Push {
        // Uses indexed SQL query with LIMIT — never loads the entire event log into memory.
        val rows = queries.selectEventsByNodeAfterSeq(
            node = localNode,
            seq = hello.lastAckSeq,
            value_ = maxBatch.toLong(),
        ).executeAsList()
        return SyncMessage.Push(fromNode = localNode, events = rows.map { it.toRawRecord() })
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
