package com.vaultflow.shared

import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.GoalDeletedPayload
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.GoalUpdatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.HabitDeletedPayload
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.HabitUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ProjectDeletedPayload
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.ProjectUpdatedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Random Slice 5a logs (goal / project / habit create + update + archive, habit check-ins, block progress,
 * undos) on two interleaved nodes: live read models == in-order replay == shuffled replay;
 * `inverse(inverse(e)) == e` for every new Undoable payload.
 */
class GoalsProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val goalIds = listOf("g-1", "g-2", "g-3")
    private val projectIds = listOf("p-1", "p-2", "p-3")
    private val habitIds = listOf("h-1", "h-2")
    private val blockIds = listOf("plan:2026-12-25:a", "plan:2026-12-25:habit:h-1")
    private val days = listOf("2026-12-24", "2026-12-25")

    private fun snapshot(db: VaultFlowDatabase): List<Any> {
        val g = db.goalsQueries
        return listOf(
            g.selectAllGoals().executeAsList(),
            g.selectAllProjects().executeAsList(),
            g.selectAllHabits().executeAsList(),
            g.selectAllHabitCheckins().executeAsList(),
            g.selectAllBlockProgress().executeAsList(),
            db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList(),
        )
    }

    private fun s(rng: Random) = JsonPrimitive("v${rng.nextInt(5)}")

    private fun randomCommand(rng: Random, clock: Long): Command = when (rng.nextInt(10)) {
        0 -> GoalsCommand.CreateGoal(Id(goalIds.random(rng)), GoalSnapshot("G${rng.nextInt(9)}", area = "a${rng.nextInt(3)}", target = "${rng.nextInt(100)}"))
        1 -> GoalsCommand.UpdateGoal(
            Id(goalIds.random(rng)),
            buildMap {
                if (rng.nextBoolean()) put("status", FieldChange(JsonPrimitive("active"), JsonPrimitive(listOf("active", "archived").random(rng))))
                if (rng.nextBoolean() || isEmpty()) put("title", FieldChange(s(rng), s(rng)))
            },
        )
        2 -> GoalsCommand.CreateProject(Id(projectIds.random(rng)), ProjectSnapshot("P${rng.nextInt(9)}", goalId = goalIds.random(rng).takeIf { rng.nextBoolean() }, deadline = clock.takeIf { rng.nextBoolean() }))
        3 -> GoalsCommand.UpdateProject(
            Id(projectIds.random(rng)),
            buildMap {
                if (rng.nextBoolean()) put("goalId", FieldChange(null, goalIds.random(rng).takeIf { rng.nextBoolean() }?.let(::JsonPrimitive)))
                if (rng.nextBoolean()) put("deadline", FieldChange(null, JsonPrimitive(clock + rng.nextLong(0, 1_000_000))))
                if (rng.nextBoolean() || isEmpty()) put("status", FieldChange(JsonPrimitive("active"), JsonPrimitive(listOf("active", "archived").random(rng))))
            },
        )
        4 -> GoalsCommand.CreateHabit(Id(habitIds.random(rng)), HabitSnapshot("H${rng.nextInt(9)}", schedule = listOf("daily", "weekdays", "mon,fri").random(rng), durationMin = rng.nextInt(5, 60)))
        5 -> GoalsCommand.UpdateHabit(
            Id(habitIds.random(rng)),
            buildMap {
                if (rng.nextBoolean()) put("durationMin", FieldChange(JsonPrimitive(15L), JsonPrimitive(rng.nextLong(5, 90))))
                if (rng.nextBoolean() || isEmpty()) put("schedule", FieldChange(JsonPrimitive("daily"), JsonPrimitive(listOf("daily", "weekdays", "sat,sun").random(rng))))
            },
        )
        6 -> GoalsCommand.SetHabitCheckin(habitIds.random(rng), days.random(rng), rng.nextBoolean(), rng.nextBoolean())
        7 -> GoalsCommand.UpdateBlockProgress(
            blockIds.random(rng),
            buildMap {
                if (rng.nextBoolean()) put("status", FieldChange(null, JsonPrimitive(listOf("planned", "started", "done", "skipped").random(rng))))
                if (rng.nextBoolean()) put("startedAt", FieldChange(null, JsonPrimitive(clock)))
                if (rng.nextBoolean()) put("finishedAt", FieldChange(null, if (rng.nextBoolean()) JsonPrimitive(clock) else null))
                if (rng.nextBoolean() || isEmpty()) put("skips", FieldChange(null, JsonPrimitive(rng.nextLong(0, 3))))
            },
        )
        // Task essentials go through item.updated (status / priority / project link).
        8 -> Command.UpdateItem(
            Id("task-${rng.nextInt(2)}"),
            buildMap {
                if (rng.nextBoolean()) put("status", FieldChange(JsonPrimitive("open"), JsonPrimitive(listOf("open", "done").random(rng))))
                if (rng.nextBoolean()) put("projectId", FieldChange(null, projectIds.random(rng).takeIf { rng.nextBoolean() }?.let(::JsonPrimitive)))
                if (rng.nextBoolean() || isEmpty()) put("priority", FieldChange(JsonPrimitive(0L), JsonPrimitive(rng.nextLong(1, 4))))
            },
        )
        else -> Command.CreateItem(Id("task-${rng.nextInt(2)}"), com.vaultflow.shared.events.ItemSnapshot(kind = "task", title = "T${rng.nextInt(9)}"))
    }

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122561L
        println("GoalsProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { clock })
            val undoable = mutableListOf<Id>()

            repeat(rng.nextInt(5, 31)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 120_000) // same-ms writes exercise the HLC counter
                val cmd = if (undoable.isNotEmpty() && rng.nextInt(6) == 0) Command.Undo(undoable.random(rng)) else randomCommand(rng, clock)
                val out = store.append(listOf(cmd), Actor.USER).single()
                if (out is AppendOutcome.Applied && out.event is Event.Undoable) undoable += out.event.id
            }

            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            store.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuildProjections differs (opSeed=$opSeed)")
        }
    }

    @Test
    fun inverseOfInverseIsIdentityForGoalsUndoables() {
        val rng = Random(2026122562L)
        repeat(1000) {
            val changes = mapOf(
                "title" to FieldChange(JsonPrimitive("a${rng.nextInt()}"), JsonPrimitive("b${rng.nextInt()}")),
                "status" to FieldChange(if (rng.nextBoolean()) null else JsonPrimitive("active"), JsonPrimitive("archived")),
            )
            val gs = GoalSnapshot("G${rng.nextInt()}", area = "x", target = "${rng.nextInt()}")
            val ps = ProjectSnapshot("P${rng.nextInt()}", goalId = "g${rng.nextInt()}".takeIf { rng.nextBoolean() }, deadline = rng.nextLong())
            val hs = HabitSnapshot("H${rng.nextInt()}", schedule = "mon,fri", durationMin = rng.nextInt(5, 240))
            val all = listOf(
                GoalCreatedPayload(gs), GoalDeletedPayload(gs), GoalUpdatedPayload(changes),
                ProjectCreatedPayload(ps), ProjectDeletedPayload(ps), ProjectUpdatedPayload(changes),
                HabitCreatedPayload(hs), HabitDeletedPayload(hs), HabitUpdatedPayload(changes),
                HabitCheckinSetPayload("h${rng.nextInt()}", "2026-12-25", rng.nextBoolean(), rng.nextBoolean()),
                PlanBlockProgressPayload(changes),
            )
            for (p in all) assertEquals(p, p.inverse().inverse(), "inverse(inverse) for ${p.typeName}")
        }
    }
}
