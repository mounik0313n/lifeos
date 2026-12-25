package com.vaultflow.shared

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.serialization.json.JsonPrimitive

class EventInversePropertyTest {
    private val titleArb = Arb.string(minSize = 1, maxSize = 24)
    private val bodyArb = Arb.string(minSize = 0, maxSize = 40)
    private val kindArb = Arb.of("task", "note", "habit")
    private val priorityArb = Arb.int(0..5)
    private val fireAtArb = Arb.long(1_700_000_000_000L..1_800_000_000_000L)

    @Test
    fun payloadDoubleInverseIsIdentityAndStateRoundTrips() = runBlockingTest {
        val seed = 2026122502L
        var count = 0
        println("EventInversePropertyTest.payloadDoubleInverseIsIdentityAndStateRoundTrips seed=$seed")

        checkAll(
            iterations = 1000,
            kindArb, titleArb, bodyArb, priorityArb, fireAtArb,
        ) { kind, title, body, priority, fireAt ->
            // 1. Payload-level double inverse identity
            val snapshot = ItemSnapshot(kind = kind, title = title, body = body, priority = priority)
            val created = ItemCreatedPayload(snapshot)
            assertEquals(created, created.inverse().inverse())

            val updated = ItemUpdatedPayload(
                changes = mapOf(
                    "title" to FieldChange(JsonPrimitive(title), JsonPrimitive("$title-v2")),
                    "priority" to FieldChange(JsonPrimitive(priority), JsonPrimitive(priority + 1)),
                ),
            )
            assertEquals(updated, updated.inverse().inverse())

            val rem = ReminderScheduledPayload(ReminderSnapshot(itemId = "it", fireAt = fireAt))
            assertEquals(rem, rem.inverse().inverse())

            // 2. State after [e, inv(e), inv(inv(e))] == state after [e]
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
            val itemId = Id("item-$count")

            val createRes = store.append(listOf(Command.CreateItem(itemId, snapshot)), Actor.USER).single()
            val createEv = assertIs<AppendOutcome.Applied>(createRes).event
            val stateAfterCreate = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            val undoRes = store.append(listOf(Command.Undo(createEv.id)), Actor.USER).single()
            val undoEv = assertIs<AppendOutcome.Applied>(undoRes).event
            val redoRes = store.append(listOf(Command.Undo(undoEv.id)), Actor.USER).single()
            assertIs<AppendOutcome.Applied>(redoRes)

            val stateAfterRedo = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            assertEquals(stateAfterCreate.map { it.id to it.title }, stateAfterRedo.map { it.id to it.title })
            assertEquals(stateAfterCreate.map { it.deleted }, stateAfterRedo.map { it.deleted })
            assertEquals(stateAfterCreate.map { it.priority }, stateAfterRedo.map { it.priority })
            assertEquals(stateAfterCreate.map { it.body }, stateAfterRedo.map { it.body })
            count++
        }
        assertEquals(1000, count)
    }
}
