package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.sync.SyncMessage
import com.vaultflow.shared.sync.SyncSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncSimulationTest {
    private val baseNow = 1_766_565_000_000L

    @Test
    fun twoNodeSyncConvergesUnderDropsDuplicatesReorderAndPartitions() = runBlockingTest {
        val dbA = createTestDatabase()
        val storeA = EventStore(dbA, node = "node_a", clockNowMs = { baseNow })
        val sessionA = SyncSession("node_a", dbA, storeA, { baseNow })

        val dbB = createTestDatabase()
        val storeB = EventStore(dbB, node = "node_b", clockNowMs = { baseNow + 1000L })
        val sessionB = SyncSession("node_b", dbB, storeB, { baseNow + 1000L })

        val capA = CaptureHandler(storeA, clockNowMs = { baseNow })
        val r1 = capA.capture("Task A1", source = "phone")
        val r2 = capA.capture("Task A2", source = "phone")

        val allFromA = storeA.readAllRawEvents()
        assertEquals(4, allFromA.size) // seq 0,1,2,3

        // Simulate partition/drop: drop seq 1, reorder remaining, duplicate seq 0
        val faultyBatch = listOf(allFromA[0], allFromA[2], allFromA[0], allFromA[3])
        val ack1 = sessionB.receivePush(SyncMessage.Push("node_a", faultyBatch))

        // Critical invariant: ACK MUST NOT advance past missing seq 1!
        assertEquals(0L, ack1.maxSeqApplied, "ACK must stop at seq 0 when seq 1 is dropped")
        assertTrue(ack1.heldCount > 0)

        // Now heal partition: build push from hello (seq > 0) -> resends seq 1,2,3 cleanly
        val hello = sessionB.createHello("node_a")
        assertEquals(0L, hello.lastAckSeq)
        val resend = sessionA.buildPush(hello)
        assertEquals(listOf(1L, 2L, 3L), resend.events.map { it.seq })

        val ack2 = sessionB.receivePush(resend)
        assertEquals(3L, ack2.maxSeqApplied)
        assertEquals(0, ack2.heldCount)

        // Both nodes now contain both items
        val itemsB = dbB.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet()
        assertEquals(setOf(r1.itemId.value, r2.itemId.value), itemsB)
    }

    @Test
    fun skewedClockQuarantinesAndNeverAdvancesAck() = runBlockingTest {
        val dbB = createTestDatabase()
        val storeB = EventStore(dbB, node = "node_b", clockNowMs = { baseNow })
        val sessionB = SyncSession("node_b", dbB, storeB, { baseNow })

        // Create a valid event from skewed_node 48h in the future (> 24h skew guard)
        val futureHlc = Hlc(baseNow + 48L * 3_600_000L, 0, "skewed_node").toFixedWidth()
        val payload = EventCodec.encodePayload(ItemCreatedPayload(ItemSnapshot("task", "Future")))
        val id = Id.uuidv7(baseNow).value
        val hash = EventHasher.compute(
            id = id, hlc = futureHlc, node = "skewed_node", seq = 0L, v = 1,
            type = ItemCreatedPayload.TYPE_NAME, entity = "item", entityId = "sk1",
            actor = "user", caps = EventCodec.encodeCaps(listOf(CapSource.USER)),
            undoOf = null, sagaId = null, prevHash = null, payloadBytes = payload,
        )
        val rec = RawEventRecord(
            id = id, hlc = futureHlc, node = "skewed_node", seq = 0L, v = 1,
            type = ItemCreatedPayload.TYPE_NAME, entity = "item", entityId = "sk1",
            payloadBytes = payload, actor = "user", caps = EventCodec.encodeCaps(listOf(CapSource.USER)),
            undoOf = null, sagaId = null, hash = hash, prevHash = null,
        )

        val ack = sessionB.receivePush(SyncMessage.Push("skewed_node", listOf(rec)))
        assertTrue(ack.quarantined)
        assertEquals(-1L, ack.maxSeqApplied, "Quarantined event must NEVER advance ACK")
        assertEquals(0, dbB.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }
    @Test
    fun foreignNodeAndUndecodableRecordsAreHeldNotFatal() = runBlockingTest {
        val dbA = createTestDatabase()
        val storeA = EventStore(dbA, node = "node_a", clockNowMs = { baseNow })
        CaptureHandler(storeA, clockNowMs = { baseNow }).capture("Task A1", source = "phone")
        val good = storeA.readAllRawEvents()
        val dbB = createTestDatabase()
        val sessionB = SyncSession("node_b", dbB, EventStore(dbB, node = "node_b", clockNowMs = { baseNow }), { baseNow })

        // 1) node_a may not push events claiming to come from node_x (identity bound to pinned key).
        val forged = good[0].copy(node = "node_x")
        val ack1 = sessionB.receivePush(SyncMessage.Push("node_a", listOf(forged)))
        assertEquals(-1L, ack1.maxSeqApplied)
        assertEquals(1, ack1.heldCount)

        // 2) A malformed HLC / unknown future payload must not throw out of the session.
        val broken = good[0].copy(hlc = "not-an-hlc", type = "future.type.v9")
        val ack2 = sessionB.receivePush(SyncMessage.Push("node_a", listOf(broken)))
        assertEquals(-1L, ack2.maxSeqApplied, "Cursor must not advance past an undecodable record")
        assertEquals(1, ack2.heldCount)
        assertTrue(dbB.vaultFlowQueries.selectActiveWarnings().executeAsList().any { it.kind == SyncSession.WARN_SYNC_REJECTED })
        assertTrue(dbB.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty())

        // 3) The real records still apply afterwards.
        val ack3 = sessionB.receivePush(SyncMessage.Push("node_a", good))
        assertEquals(1L, ack3.maxSeqApplied)
    }
}
