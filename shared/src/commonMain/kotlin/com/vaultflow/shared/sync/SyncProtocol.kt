package com.vaultflow.shared.sync

import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import com.vaultflow.shared.store.VaultFlowDatabase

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
 * - Gapless per-node `seq` and `prev_hash` enforced via `EventStore.applyRemote()`.
 * - Held / quarantined events **NEVER** advance `last_ack_seq`, so peers resend after gaps resolve.
 * - Peer cursor state lives strictly in device-local `local_sync_peers`.
 */
class SyncSession(
    private val localNode: String,
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val queries = database.vaultFlowQueries

    fun createHello(peerNode: String): SyncMessage.Hello {
        val peer = queries.selectSyncPeerByNode(peerNode).executeAsOneOrNull()
        return SyncMessage.Hello(
            node = localNode,
            lastAckHlc = peer?.last_ack_hlc,
            lastAckSeq = peer?.last_ack_seq ?: -1L,
        )
    }

    fun buildPush(hello: SyncMessage.Hello, maxBatch: Int = MAX_BATCH_SIZE): SyncMessage.Push {
        val events = eventStore.readAllRawEvents()
            .filter { it.node == localNode && it.seq > hello.lastAckSeq }
            .sortedBy { it.seq }
            .take(maxBatch)
        return SyncMessage.Push(fromNode = localNode, events = events)
    }

    suspend fun receivePush(push: SyncMessage.Push, peerPubkey: String = "pinned"): SyncMessage.Ack {
        val existingPeer = queries.selectSyncPeerByNode(push.fromNode).executeAsOneOrNull()
        var contiguousSeq = existingPeer?.last_ack_seq ?: -1L
        var maxHlc = existingPeer?.last_ack_hlc
        var heldCount = 0
        var quarantined = false
        var stoppedAdvancing = false

        for (record in push.events.sortedBy { it.seq }) {
            val outcome = eventStore.applyRemote(record)
            when (outcome) {
                is RemoteApplyOutcome.Applied -> {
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
                    // Critical invariant: ACK MUST NOT advance past a held event.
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
                }
            }
        }

        queries.upsertSyncPeer(
            node = push.fromNode,
            pubkey = peerPubkey,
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

    companion object {
        const val MAX_BATCH_SIZE = 500
    }
}
