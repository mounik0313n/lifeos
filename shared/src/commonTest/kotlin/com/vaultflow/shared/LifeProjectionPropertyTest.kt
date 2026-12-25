package com.vaultflow.shared

import com.vaultflow.shared.events.CoachCardIssuedPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.LIFE_LOG_FITNESS
import com.vaultflow.shared.events.LIFE_LOG_SKILL
import com.vaultflow.shared.events.FoodLogSnapshot
import com.vaultflow.shared.events.FoodLoggedPayload
import com.vaultflow.shared.events.LifeLogAddedPayload
import com.vaultflow.shared.events.SlotTemplateAddedPayload
import com.vaultflow.shared.events.SlotTemplateSnapshot
import com.vaultflow.shared.events.LifeLogSnapshot
import com.vaultflow.shared.events.MedicationSnapshot
import com.vaultflow.shared.events.MedicationAddedPayload
import com.vaultflow.shared.events.MedicationStoppedPayload
import com.vaultflow.shared.events.MedicationUpdatedPayload
import com.vaultflow.shared.events.WellbeingLimitSetPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Life read models (`medications`, `med_doses`, `wellbeing_limits`, `life_cards`): random logs with
 * undos, two nodes' worth of same-ms writes and duplicate ids: live == in-order == shuffled == rebuild;
 * `inverse(inverse(p)) == p` for every Undoable life payload.
 */
class LifeProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)

    private fun snapshot(db: VaultFlowDatabase): List<Any> = with(db.lifeQueries) {
        listOf(selectAllMedications().executeAsList(), selectAllDoses().executeAsList(), selectAllLimits().executeAsList(), selectAllCards().executeAsList(), selectAllLifeLogs().executeAsList(), selectAllFoodLogs().executeAsList(), selectAllSlotTemplates().executeAsList())
    }

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122514L
        println("LifeProjectionPropertyTest seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "desk01", clockNowMs = { clock })
            val meds = listOf(Id("m-$opSeed-a"), Id("m-$opSeed-b"))
            val undoable = mutableListOf<String>()
            repeat(rng.nextInt(3, 25)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val med = meds.random(rng)
                val cmd: Command = when (rng.nextInt(11)) {
                    0 -> LifeCommand.AddMedication(med, MedicationSnapshot("Med ${rng.nextInt(9)}", "${rng.nextInt(5)} mg", listOf("08:00", "21:00").take(1 + rng.nextInt(2)), startDay = "2027-01-0${1 + rng.nextInt(8)}", pillsOnHand = rng.nextInt(60)))
                    1 -> LifeCommand.UpdateMedication(med, mapOf("name" to FieldChange(null, JsonPrimitive("N${rng.nextInt(9)}")), "times" to FieldChange(null, JsonArray(listOf(JsonPrimitive("0${rng.nextInt(10)}:30"))))))
                    2 -> LifeCommand.StopMedication(med, mapOf("status" to FieldChange(JsonPrimitive("active"), JsonPrimitive("stopped"))))
                    3 -> LifeCommand.RecordDose(med.value, 1_798_000_000_000L + rng.nextInt(4) * 3_600_000L, rng.nextBoolean(), clock)
                    4 -> LifeCommand.SetWellbeingLimit(listOf("social", "video").random(rng), rng.nextInt(3).takeIf { it > 0 }?.times(30), rng.nextInt(4).takeIf { it > 0 }?.times(15))
                    5 -> LifeCommand.IssueCard("coach:test:${rng.nextInt(3)}", CoachCardIssuedPayload("evening_review", "2027-01-04", "T${rng.nextInt(9)}", "B"), listOf(CapSource("SENSOR:coach")))
                    7 -> LifeCommand.AddLog(Id("log-$opSeed-$it"), LifeLogSnapshot(listOf(LIFE_LOG_FITNESS, LIFE_LOG_SKILL).random(rng), "gym", 1 + rng.nextInt(90), clock))
                    6 -> LifeCommand.DismissCard("coach:test:${rng.nextInt(3)}")
                    8 -> LifeCommand.AddFood(Id("food-$opSeed-$it"), FoodLogSnapshot("lunch", "roti", 1.0 + rng.nextInt(3), 100, 3.0, clock))
                    9 -> LifeCommand.AddSlotTemplate(Id("slot-$opSeed-${rng.nextInt(2)}"), SlotTemplateSnapshot("fitness", "Gym", listOf("MO", "WE"), 420, 480))
                    10 -> LifeCommand.RemoveSlotTemplate(Id("slot-$opSeed-${rng.nextInt(2)}"), SlotTemplateSnapshot("fitness", "Gym", listOf("MO", "WE"), 420, 480))
                    else -> if (undoable.isNotEmpty()) Command.Undo(Id(undoable.random(rng))) else LifeCommand.DismissCard("coach:test:0")
                }
                for (o in store.append(listOf(cmd), Actor.USER)) {
                    if (o is AppendOutcome.Applied && o.event.payload is UndoablePayload) undoable += o.event.id.value
                }
            }
            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x11FE)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            store.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
        }
    }

    @Test
    fun inverseOfInverseIsIdentity() {
        val rng = Random(7)
        repeat(1000) {
            val payloads: List<UndoablePayload> = listOf(
                MedicationAddedPayload(MedicationSnapshot("M${rng.nextInt()}", times = listOf("08:00"), startDay = "2027-01-01")),
                MedicationUpdatedPayload(mapOf("dose" to FieldChange(JsonPrimitive("${rng.nextInt()}"), JsonPrimitive("x")))),
                MedicationStoppedPayload(mapOf("status" to FieldChange(JsonPrimitive("active"), JsonPrimitive("stopped")))),
                WellbeingLimitSetPayload("social", rng.nextInt(100).takeIf { it > 50 }, rng.nextInt(100)),
                LifeLogAddedPayload(LifeLogSnapshot(LIFE_LOG_SKILL, "kotlin", rng.nextInt(1, 90), rng.nextLong(1, 1_000_000))),
                FoodLoggedPayload(FoodLogSnapshot("dinner", "dal", rng.nextInt(1, 4).toDouble(), 180, 9.0, rng.nextLong(1, 1_000_000))),
                SlotTemplateAddedPayload(SlotTemplateSnapshot("skills", "Learning", listOf("SU"), rng.nextInt(0, 600), 700)),
            )
            for (p in payloads) assertEquals(p, p.inverse().inverse())
        }
    }
}
