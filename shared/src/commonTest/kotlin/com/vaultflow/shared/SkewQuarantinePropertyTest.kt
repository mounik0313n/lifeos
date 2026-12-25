package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SkewQuarantinePropertyTest {
    private val skewDeltaArb = Arb.long((Hlc.MAX_CLOCK_SKEW_MS + 1L)..(Hlc.MAX_CLOCK_SKEW_MS * 10L))
    private val nodeArb = Arb.of("remoteA", "remoteB", "desk01")

    @Test
    fun futureSkewQuarantinesNodeAndHoldsLaterEvents() = runBlockingTest {
        val seed = 2026122506L
        var count = 0
        println("SkewQuarantinePropertyTest.futureSkewQuarantinesNodeAndHoldsLaterEvents seed=$seed")

        checkAll(
            iterations = 1000,
            skewDeltaArb, nodeArb,
        ) { delta, remoteNode ->
            val nowMs = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

            val badRec = makeRemoteEvent(
                id = "bad-$count",
                node = remoteNode,
                seq = 0L,
                wallMs = nowMs + delta,
                prevHash = null,
            )
            val res1 = store.applyRemote(badRec)
            assertIs<RemoteApplyOutcome.Quarantined>(res1)

            // Subsequent valid-timestamp event from the SAME node must be HELD (not stored/applied)
            val laterSameNode = makeRemoteEvent(
                id = "later-$count",
                node = remoteNode,
                seq = 1L,
                wallMs = nowMs,
                prevHash = badRec.hash,
            )
            val res2 = store.applyRemote(laterSameNode)
            assertIs<RemoteApplyOutcome.Held>(res2)

            // Different healthy node still applies normally
            val healthyNode = "healthy99"
            val healthyRec = makeRemoteEvent(
                id = "ok-$count",
                node = healthyNode,
                seq = 0L,
                wallMs = nowMs,
                prevHash = null,
            )
            assertIs<RemoteApplyOutcome.Applied>(store.applyRemote(healthyRec))

            // Exactly one local_warnings row for remoteNode; skew warning is NOT an event
            val warnings = db.vaultFlowQueries.selectActiveWarnings().executeAsList()
            assertEquals(1, warnings.size)
            assertEquals(remoteNode, warnings.single().scope)
            assertEquals(1, store.readAllRawEvents().size) // only healthyRec stored

            count++
        }
        assertEquals(1000, count)
    }

    private fun makeRemoteEvent(
        id: String,
        node: String,
        seq: Long,
        wallMs: Long,
        prevHash: String?,
    ): RawEventRecord {
        val hlc = Hlc(wallMs, 0, node).toFixedWidth()
        val payload = ItemCreatedPayload(ItemSnapshot(kind = "task", title = "Synthetic $id"))
        val bytes = EventCodec.encodePayload(payload)
        val hash = EventHasher.compute(
            id = id,
            hlc = hlc,
            node = node,
            seq = seq,
            v = 1,
            type = payload.typeName,
            entity = "item",
            entityId = "item-$id",
            actor = "user",
            caps = "[\"USER\"]",
            undoOf = null,
            sagaId = null,
            prevHash = prevHash,
            payloadBytes = bytes,
        )
        return RawEventRecord(
            id = id,
            hlc = hlc,
            node = node,
            seq = seq,
            v = 1,
            type = payload.typeName,
            entity = "item",
            entityId = "item-$id",
            payloadBytes = bytes,
            actor = "user",
            caps = "[\"USER\"]",
            undoOf = null,
            sagaId = null,
            hash = hash,
            prevHash = prevHash,
        )
    }
}
