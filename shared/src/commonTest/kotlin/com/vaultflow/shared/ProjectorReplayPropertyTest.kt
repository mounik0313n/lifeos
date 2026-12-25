package com.vaultflow.shared

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonPrimitive

class ProjectorReplayPropertyTest {
    private val titleArb = Arb.of("Alpha", "Beta", "Gamma", "Delta", "Epsilon")
    private val priorityArb = Arb.int(0..5)
    private val seedArb = Arb.long(1L..10_000_000L)

    @Test
    fun replayAndShuffledReplayMatchLiveState() = runBlockingTest {
        val seed = 2026122504L
        var count = 0
        println("ProjectorReplayPropertyTest.replayAndShuffledReplayMatchLiveState seed=$seed")

        checkAll(
            iterations = 1000,
            titleArb, titleArb, priorityArb, priorityArb, seedArb,
        ) { t1, t2, p1, p2, shuffleSeed ->
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
            val itemId = Id("it-1")

            store.append(
                listOf(
                    Command.CreateItem(
                        itemId = itemId,
                        snapshot = ItemSnapshot(kind = "task", title = t1, body = "synthetic body", priority = p1),
                        caps = listOf(CapSource.USER),
                    ),
                    Command.UpdateItem(
                        itemId = itemId,
                        changes = mapOf("title" to FieldChange(JsonPrimitive(t1), JsonPrimitive(t2))),
                        caps = listOf(CapSource.USER),
                    ),
                    Command.UpdateItem(
                        itemId = itemId,
                        changes = mapOf("priority" to FieldChange(JsonPrimitive(p1), JsonPrimitive(p2))),
                        caps = listOf(CapSource.note("n1")),
                    ),
                ),
                Actor.USER,
            )

            val liveRows = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            val liveFts = db.vaultFlowQueries.searchItemsFts("synthetic").executeAsList()
            val log = store.readAllRawEvents()

            // Replay in original order
            store.replayInOrder(log)
            assertEquals(liveRows, db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList())
            assertEquals(liveFts, db.vaultFlowQueries.searchItemsFts("synthetic").executeAsList())

            // Shuffled-order replay must yield identical read models (including update-before-create)
            val shuffled = log.shuffled(Random(shuffleSeed))
            store.replayInOrder(shuffled)
            assertEquals(liveRows, db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList())
            assertEquals(liveFts, db.vaultFlowQueries.searchItemsFts("synthetic").executeAsList())

            count++
        }
        assertEquals(1000, count)
    }
}
