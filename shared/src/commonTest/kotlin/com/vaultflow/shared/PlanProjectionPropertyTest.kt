package com.vaultflow.shared

import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventCreatedPayload
import com.vaultflow.shared.events.FixedEventDeletedPayload
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Random planning logs (proposals, block edits, fixed events, check-ins, undos):
 * live read models == in-order replay == shuffled replay; `inverse(inverse(e)) == e`.
 */
class PlanProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val blockIds = listOf("plan:2026-12-25:a", "plan:2026-12-25:b", "plan:2026-12-25:c", "plan:2026-12-25:d")
    private val fixedIds = listOf("fx-1", "fx-2", "fx-3")

    private fun snapshot(db: VaultFlowDatabase): List<Any> {
        val q = db.vaultFlowQueries
        return listOf(
            q.selectAllPlanBlocks().executeAsList(),
            q.selectAllPlanDays().executeAsList(),
            q.selectAllFixedEvents().executeAsList(),
            q.selectAllCheckins().executeAsList(),
        )
    }

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122551L
        println("PlanProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { clock })
            val undoable = mutableListOf<Id>()

            repeat(rng.nextInt(5, 31)) {
                // Same-ms writes exercise the HLC counter.
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 120_000)
                val cmd: Command = when (rng.nextInt(6)) {
                    0 -> {
                        val chosen = blockIds.shuffled(rng).take(rng.nextInt(0, 4))
                        val superseded = blockIds.filter { it !in chosen && rng.nextBoolean() }
                        val blocks = chosen.map { id ->
                            val start = 1_798_000_000_000L + rng.nextInt(0, 64) * 900_000L
                            PlanBlockSnapshot(id, "2026-12-25", start, start + rng.nextInt(1, 5) * 900_000L, "item-${id.last()}", "task", "T${rng.nextInt(9)}")
                        }
                        Command.ProposePlan(
                            day = "2026-12-25",
                            trigger = "prop",
                            blocks = blocks,
                            supersededBlockIds = superseded,
                            notToday = listOf(NotTodaySnapshot("item-x", "X", listOf("no_capacity", "energy_mismatch").random(rng))).take(rng.nextInt(2)),
                        )
                    }
                    1 -> {
                        val changes = buildMap {
                            if (rng.nextBoolean()) put("locked", FieldChange(JsonPrimitive(rng.nextBoolean()), JsonPrimitive(rng.nextBoolean())))
                            if (rng.nextBoolean()) {
                                val s = 1_798_000_000_000L + rng.nextInt(0, 64) * 900_000L
                                put("startAt", FieldChange(JsonPrimitive(0L), JsonPrimitive(s)))
                                put("endAt", FieldChange(JsonPrimitive(0L), JsonPrimitive(s + 1_800_000L)))
                            }
                            if (isEmpty()) put("locked", FieldChange(JsonPrimitive(false), JsonPrimitive(true)))
                        }
                        Command.UpdatePlanBlock(blockIds.random(rng), changes)
                    }
                    2 -> Command.CreateFixedEvent(Id(fixedIds.random(rng)), FixedEventSnapshot("F${rng.nextInt(9)}", clock, clock + 3_600_000L))
                    3 -> Command.DeleteFixedEvent(Id(fixedIds.random(rng)), FixedEventSnapshot("F", clock, clock + 1))
                    4 -> Command.RecordCheckin(Id("ck-${rng.nextInt(1_000_000)}"), CheckinRecordedPayload.KIND_ENERGY, rng.nextInt(1, 6), clock)
                    else -> if (undoable.isNotEmpty()) Command.Undo(undoable.random(rng)) else Command.RecordCheckin(Id("ck-u${rng.nextInt(1_000_000)}"), "energy", 3, clock)
                }
                val out = store.append(listOf(cmd), Actor.USER).single()
                if (out is AppendOutcome.Applied && out.event is com.vaultflow.shared.events.Event.Undoable) undoable += out.event.id
            }

            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
        }
    }

    @Test
    fun inverseOfInverseIsIdentityForPlanUndoables() {
        val rng = Random(2026122552L)
        repeat(1000) {
            val upd = PlanBlockUpdatedPayload(
                mapOf(
                    "locked" to FieldChange(JsonPrimitive(rng.nextBoolean()), JsonPrimitive(rng.nextBoolean())),
                    "startAt" to FieldChange(JsonPrimitive(rng.nextLong()), JsonPrimitive(rng.nextLong())),
                ),
            )
            assertEquals(upd, upd.inverse().inverse())
            val snap = FixedEventSnapshot("F${rng.nextInt()}", rng.nextLong(), rng.nextLong())
            assertEquals(FixedEventCreatedPayload(snap), FixedEventCreatedPayload(snap).inverse().inverse())
            assertEquals(FixedEventDeletedPayload(snap), FixedEventDeletedPayload(snap).inverse().inverse())
        }
    }
}
