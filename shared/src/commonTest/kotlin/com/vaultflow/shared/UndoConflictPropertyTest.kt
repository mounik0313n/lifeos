package com.vaultflow.shared

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.serialization.json.JsonPrimitive

class UndoConflictPropertyTest {
    private val valArb = Arb.string(minSize = 1, maxSize = 12)
    private val prioArb = Arb.int(0..10)

    @Test
    fun undoRefusedWithConflictNoteWhenFieldChangedSince() = runBlockingTest {
        val seed = 2026122505L
        var count = 0
        println("UndoConflictPropertyTest.undoRefusedWithConflictNoteWhenFieldChangedSince seed=$seed")

        seededCheckAll(
            iterations = 1000,
            seed = seed,
            valArb, valArb, prioArb,
        ) { base, other, prio ->
            val v2 = "$base-v2"
            val v3 = "$other-v3"
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
            val itemId = Id("it-$count")

            store.append(
                listOf(Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = base, priority = prio))),
                Actor.USER,
            )
            val update1 = assertIs<AppendOutcome.Applied>(
                store.append(
                    listOf(Command.UpdateItem(itemId, mapOf("title" to FieldChange(JsonPrimitive(base), JsonPrimitive(v2))))),
                    Actor.USER,
                ).single(),
            ).event
            // Second concurrent/later edit changes title from v2 -> v3
            store.append(
                listOf(Command.UpdateItem(itemId, mapOf("title" to FieldChange(JsonPrimitive(v2), JsonPrimitive(v3))))),
                Actor.USER,
            )

            val undoRes = store.append(listOf(Command.Undo(update1.id)), Actor.USER).single()
            assertIs<AppendOutcome.Conflict>(undoRes)
            val warnings = db.vaultFlowQueries.selectActiveWarnings().executeAsList()
            assertEquals(1, warnings.size)
            assertEquals("undo_conflict", warnings.single().kind)
            assertEquals(v3, db.vaultFlowQueries.selectItemById(itemId.value).executeAsOne().title)
            count++
        }
        assertEquals(1000, count)
    }

    @Test
    fun undoWindowOf30DaysIsEnforced() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { clock })
        val itemId = Id("it-window")
        val createEv = assertIs<AppendOutcome.Applied>(
            store.append(
                listOf(Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = "Window test"))),
                Actor.USER,
            ).single(),
        ).event

        clock += EventStore.UNDO_WINDOW_MS + 1L
        val outcome = store.append(listOf(Command.Undo(createEv.id)), Actor.USER).single()
        assertIs<AppendOutcome.Refused>(outcome)
    }
}
