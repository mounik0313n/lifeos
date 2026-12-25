package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

class BugRegressionTest {

    // BUG 1a: create -> edit title -> undo create -> redo: final title must be the EDITED title.
    @Test
    fun undoCreateThenRedoPreservesEditedTitle() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val itemId = Id("it-undo-redo")

        val createEv = assertIs<AppendOutcome.Applied>(
            store.append(
                listOf(Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = "Original"))),
                Actor.USER,
            ).single(),
        ).event

        store.append(
            listOf(
                Command.UpdateItem(
                    itemId = itemId,
                    changes = mapOf("title" to FieldChange(JsonPrimitive("Original"), JsonPrimitive("Edited"))),
                ),
            ),
            Actor.USER,
        )

        val undoCreateEv = assertIs<AppendOutcome.Applied>(
            store.append(listOf(Command.Undo(createEv.id)), Actor.USER).single(),
        ).event

        assertIs<AppendOutcome.Applied>(
            store.append(listOf(Command.Undo(undoCreateEv.id)), Actor.USER).single(),
        )

        val finalRow = db.vaultFlowQueries.selectItemById(itemId.value).executeAsOne()
        assertEquals(0L, finalRow.deleted)
        assertEquals("Edited", finalRow.title, "Undo+redo of create must preserve edited title")
    }

    // BUG 1b: phone deletes with stale snapshot, desk edits title with later HLC -> title edit survives.
    @Test
    fun staleDeleteSnapshotDoesNotOverwriteTitleEdit() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val itemId = Id("it-stale-del")
        val staleSnap = ItemSnapshot(kind = "task", title = "Stale Title")

        store.append(listOf(Command.CreateItem(itemId, staleSnap)), Actor.USER)
        // Desk edits title first
        store.append(
            listOf(
                Command.UpdateItem(
                    itemId = itemId,
                    changes = mapOf("title" to FieldChange(JsonPrimitive("Stale Title"), JsonPrimitive("Desk Edited"))),
                ),
            ),
            Actor.USER,
        )
        // Phone deletes with stale snapshot (later HLC)
        store.append(listOf(Command.DeleteItem(itemId, staleSnap)), Actor.USER)

        val row = db.vaultFlowQueries.selectItemById(itemId.value).executeAsOne()
        assertEquals(1L, row.deleted)
        assertEquals("Desk Edited", row.title, "ItemDeleted must only affect deleted field, not title")
    }

    // BUG 3a: own-node spoof must be rejected (not applied, not stored).
    @Test
    fun applyRemoteRejectsOwnNodeSpoof() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

        val spoof = makeRemoteEvent(id = "spoof-1", node = "phone01", seq = 0L, wallMs = nowMs, prevHash = null)
        val outcome = store.applyRemote(spoof)
        assertFalse(outcome is RemoteApplyOutcome.Applied, "Own-node spoof must not be applied, got $outcome")
        assertTrue(store.readAllRawEvents().isEmpty(), "Own-node spoof must not be stored")
    }

    // Follow-up 2: applyRemote hash mismatch must return Rejected (not throw) and not store/apply.
    @Test
    fun applyRemoteRejectsHashMismatchWithoutThrowing() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

        val valid = makeRemoteEvent(id = "tamper-1", node = "desk01", seq = 0L, wallMs = nowMs, prevHash = null)
        val tampered = valid.copy(hash = "0".repeat(64))

        val outcome = store.applyRemote(tampered)
        assertIs<RemoteApplyOutcome.Rejected>(outcome)
        assertTrue(store.readAllRawEvents().isEmpty(), "Hash-mismatch event must not be stored")
    }

    // BUG 3b: sequence gap must be held (not applied, not stored).
    @Test
    fun applyRemoteHoldsSequenceGap() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

        val ev1 = makeRemoteEvent(id = "gap-1", node = "desk01", seq = 1L, wallMs = nowMs, prevHash = "missing")
        val outcome = store.applyRemote(ev1)
        assertIs<RemoteApplyOutcome.Held>(outcome)
        assertTrue(store.readAllRawEvents().isEmpty(), "Gap event must not be stored")
    }

    // BUG 3c: fork (same seq expected, wrong prev_hash) must be held (not applied, not stored).
    @Test
    fun applyRemoteHoldsForkPrevHashMismatch() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

        val ev0 = makeRemoteEvent(id = "fork-0", node = "desk01", seq = 0L, wallMs = nowMs, prevHash = null)
        assertIs<RemoteApplyOutcome.Applied>(store.applyRemote(ev0))

        val fork1 = makeRemoteEvent(id = "fork-1", node = "desk01", seq = 1L, wallMs = nowMs + 1L, prevHash = "wronghash")
        val outcome = store.applyRemote(fork1)
        assertIs<RemoteApplyOutcome.Held>(outcome)
        assertEquals(1, store.readAllRawEvents().size, "Fork event must not be stored")
    }

    // BUG 3d: out-of-order arrival then fill.
    @Test
    fun applyRemoteOutOfOrderHeldThenAppliedAfterFill() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })

        val ev0 = makeRemoteEvent(id = "ooo-0", node = "desk01", seq = 0L, wallMs = nowMs, prevHash = null)
        val ev1 = makeRemoteEvent(id = "ooo-1", node = "desk01", seq = 1L, wallMs = nowMs + 1L, prevHash = ev0.hash)

        assertIs<RemoteApplyOutcome.Held>(store.applyRemote(ev1))
        assertIs<RemoteApplyOutcome.Applied>(store.applyRemote(ev0))
        assertIs<RemoteApplyOutcome.Applied>(store.applyRemote(ev1))
        assertEquals(2, store.readAllRawEvents().size)
    }

    // BUG 4: skew -> resolve -> skew again -> must create new active warning and hold again.
    @Test
    fun quarantineReTriggersAfterResolve() = runBlockingTest {
        val nowMs = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { nowMs })
        val skewMs = Hlc.MAX_CLOCK_SKEW_MS + 10_000L

        val bad1 = makeRemoteEvent(id = "q-bad-1", node = "desk01", seq = 0L, wallMs = nowMs + skewMs, prevHash = null)
        assertIs<RemoteApplyOutcome.Quarantined>(store.applyRemote(bad1))
        store.resolveQuarantine("desk01")
        assertTrue(db.vaultFlowQueries.selectActiveWarnings().executeAsList().isEmpty())

        val bad2 = makeRemoteEvent(id = "q-bad-2", node = "desk01", seq = 0L, wallMs = nowMs + skewMs, prevHash = null)
        assertIs<RemoteApplyOutcome.Quarantined>(store.applyRemote(bad2))

        val followUp = makeRemoteEvent(id = "q-next", node = "desk01", seq = 0L, wallMs = nowMs, prevHash = null)
        assertIs<RemoteApplyOutcome.Held>(store.applyRemote(followUp))
        assertEquals(1, db.vaultFlowQueries.selectActiveWarnings().executeAsList().size)
    }

    // BUG 5: ConflictNote must be stored in local_warnings (kind = undo_conflict) and survive rebuildProjections().
    @Test
    fun undoConflictWarningSurvivesRebuildProjections() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val itemId = Id("it-conflict-rebuild")

        store.append(listOf(Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = "A"))), Actor.USER)
        val upd1 = assertIs<AppendOutcome.Applied>(
            store.append(
                listOf(Command.UpdateItem(itemId, mapOf("title" to FieldChange(JsonPrimitive("A"), JsonPrimitive("B"))))),
                Actor.USER,
            ).single(),
        ).event
        store.append(
            listOf(Command.UpdateItem(itemId, mapOf("title" to FieldChange(JsonPrimitive("B"), JsonPrimitive("C"))))),
            Actor.USER,
        )

        val conflict = store.append(listOf(Command.Undo(upd1.id)), Actor.USER).single()
        assertIs<AppendOutcome.Conflict>(conflict)

        store.rebuildProjections()

        val warnings = db.vaultFlowQueries.selectActiveWarnings().executeAsList()
        assertTrue(
            warnings.any { it.kind == "undo_conflict" },
            "Expected undo_conflict warning in local_warnings after rebuildProjections(), got: $warnings",
        )
        assertTrue(
            db.vaultFlowQueries.selectAllCards().executeAsList().isEmpty(),
            "ConflictNote must not be written directly to cards table",
        )
    }

    // BUG 6: ReminderFired before ReminderScheduled must not be lost.
    @Test
    fun reminderFiredBeforeScheduledIsNotLost() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val remId = Id("rem-ooo")
        val firedAt = 1_798_000_123_000L

        store.append(
            listOf(Command.RecordReminderFired(remId, firedAt = firedAt)),
            Actor.USER,
        )
        store.append(
            listOf(Command.ScheduleReminder(remId, ReminderSnapshot(itemId = "it-1", fireAt = 1_798_000_100_000L))),
            Actor.USER,
        )

        val row = db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull()
        assertNotNull(row, "Reminder row must exist after fired + scheduled")
        assertEquals(firedAt, row.last_fired, "ReminderFired before ReminderScheduled must preserve last_fired")
    }

    // BUG 6b: Reminder cancel/reschedule converge via field_hlc LWW and last_fired = max.
    @Test
    fun reminderCancelIsLwwTombstoneAndPreservesLastFired() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val remId = Id("rem-lww")
        val snap = ReminderSnapshot(itemId = "it-1", fireAt = 1_798_000_500_000L)

        store.append(listOf(Command.ScheduleReminder(remId, snap)), Actor.USER)
        store.append(listOf(Command.RecordReminderFired(remId, firedAt = 1_798_000_600_000L)), Actor.USER)
        store.append(listOf(Command.CancelReminder(remId, snap)), Actor.USER)

        val row = db.vaultFlowQueries.selectReminderById(remId.value).executeAsOne()
        assertEquals(1L, row.cancelled, "Cancel must set cancelled=1 tombstone")
        assertEquals(1_798_000_600_000L, row.last_fired, "Cancel must preserve last_fired")
        assertTrue(db.vaultFlowQueries.selectActiveReminders().executeAsList().isEmpty())
    }

    // BUG 8: local_sync_peers.last_ack_seq must be nullable (NULL = nothing acked).
    @Test
    fun localSyncPeersLastAckSeqIsNullable() {
        val db = createTestDatabase()
        db.vaultFlowQueries.upsertSyncPeer(
            node = "desk01",
            pubkey = "pk-test",
            last_ack_hlc = null,
            last_ack_seq = null,
            last_seen = 1_798_000_000_000L,
        )
        val peer = db.vaultFlowQueries.selectSyncPeerByNode("desk01").executeAsOne()
        assertEquals(null, peer.last_ack_seq, "Unacked peer must have NULL last_ack_seq, not 0")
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
