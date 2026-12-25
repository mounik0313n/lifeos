package com.vaultflow.shared

import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.PlanDraftSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.BrainToolCommand
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Slice 8d `plan_drafts` read model: random propose / status / undo logs from two nodes
 * (incl. status-before-proposal on replay, undo of proposals, same-ms writes):
 * live == in-order replay == shuffled replay == rebuild.
 */
class PlanDraftProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val statuses = listOf("draft", "accepted", "rejected")
    private val scopes = listOf("day", "morning", "afternoon", "evening")

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(db.brainToolsQueries.selectAllPlanDrafts().executeAsList())

    private fun randomSnapshot(rng: Random, clock: Long): PlanDraftSnapshot {
        val day = "2026-12-${(25 + rng.nextInt(3)).toString().padStart(2, '0')}"
        val blocks = (0 until rng.nextInt(0, 4)).map { i ->
            val start = clock + rng.nextLong(0, 36_000_000)
            PlanBlockSnapshot("plan:$day:i$i", day, start, start + 1_800_000, "i$i", "task")
        }
        return PlanDraftSnapshot(day, scopes.random(rng), blocks, if (rng.nextBoolean()) listOf("plan:$day:old") else emptyList())
    }

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122581L
        println("PlanDraftProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val phone = EventStore(db, node = "phone01", clockNowMs = { clock })
            val desk = EventStore(db, node = "desk01", clockNowMs = { clock })
            val drafts = (0 until 3).map { Id("draft-$opSeed-$it") }
            val undoable = mutableListOf<Id>()
            repeat(rng.nextInt(3, 25)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val s = if (rng.nextBoolean()) phone else desk
                val d = drafts.random(rng)
                val caps = if (rng.nextInt(4) == 0) listOf(CapSource.USER, CapSource.note("n-${rng.nextInt(3)}")) else listOf(CapSource.USER)
                val cmd = when {
                    undoable.isNotEmpty() && rng.nextInt(5) == 0 -> Command.Undo(undoable.random(rng))
                    rng.nextInt(3) == 0 -> BrainToolCommand.ProposeDraft(d, randomSnapshot(rng, clock), caps)
                    else -> {
                        val before = statuses.random(rng)
                        BrainToolCommand.SetDraftStatus(d, before, statuses.filter { it != before }.random(rng))
                    }
                }
                val out = s.append(listOf(cmd), Actor.USER).single()
                if (out is AppendOutcome.Applied && out.event is Event.Undoable) undoable += out.event.id
            }

            val live = snapshot(db)
            val records = phone.readAllRawEvents()
            phone.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            phone.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            phone.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
        }
    }
}
