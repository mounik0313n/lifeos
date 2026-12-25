package com.vaultflow.shared

import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.FACT_STATUS_ACTIVE
import com.vaultflow.shared.events.FACT_STATUS_ALT
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MEMORY_TARGET_FACT
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.MemoryCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Random Slice 9b memory logs (episodes, fact assert / reinforce / supersede, archive set + undo) on two
 * nodes: live read models == in-order replay == shuffled replay == rebuildProjections();
 * `inverse(inverse(e)) == e` for the Undoable archive payload.
 */
class MemoryProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val episodeIds = listOf("ep:2026-12-24:a", "ep:2026-12-24:b", "ep:2026-12-25:c")
    private val factIds = listOf("fact:1", "fact:2", "fact:3")
    private val capsPool = listOf(
        listOf(CapSource.USER),
        listOf(CapSource.USER, CapSource.reader("Episode")),
        listOf(CapSource.note("n-1"), CapSource.reader("Fact")),
    )

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(
        db.memoryQueries.selectAllEpisodes().executeAsList(),
        db.memoryQueries.selectAllFacts().executeAsList(),
    )

    private fun randomCommand(rng: Random, clock: Long): Command {
        val caps = capsPool.random(rng)
        return when (rng.nextInt(6)) {
            0 -> MemoryCommand.RecordEpisode(
                Id(episodeIds.random(rng)),
                EpisodeRecordedPayload(
                    day = listOf("2026-12-24", "2026-12-25").random(rng),
                    summary = "S${rng.nextInt(9)}",
                    entities = listOf("t-${rng.nextInt(3)}", "p-${rng.nextInt(2)}").take(rng.nextInt(1, 3)),
                    sourceIds = listOf("e-${rng.nextInt(20)}", "e-${rng.nextInt(20)}"),
                    importance = rng.nextInt(0, 11) / 10.0,
                    sensitivity = listOf("normal", "health").random(rng),
                    summarizer = listOf("reader", "deterministic").random(rng),
                ),
                caps,
            )
            1 -> MemoryCommand.AssertFact(
                Id(factIds.random(rng)),
                FactAssertedPayload(
                    subject = listOf("user", "Ship VaultFlow").random(rng), predicate = "works_on",
                    obj = "O${rng.nextInt(3)}", confidence = rng.nextInt(0, 11) / 10.0,
                    sourceIds = listOf(episodeIds.random(rng)), sensitivity = "normal",
                    status = listOf(FACT_STATUS_ACTIVE, FACT_STATUS_ALT).random(rng), seenAt = clock,
                ),
                caps,
            )
            2 -> MemoryCommand.ReinforceFact(
                Id(factIds.random(rng)),
                FactReinforcedPayload(0.5, 0.75, listOf(episodeIds.random(rng)), clock),
                caps,
            )
            3 -> MemoryCommand.SupersedeFact(Id(factIds.random(rng)), factIds.random(rng), caps)
            else -> {
                val ep = rng.nextBoolean()
                val b = rng.nextBoolean()
                MemoryCommand.SetArchived(
                    Id(if (ep) episodeIds.random(rng) else factIds.random(rng)),
                    MemoryArchiveSetPayload(
                        if (ep) MEMORY_TARGET_EPISODE else MEMORY_TARGET_FACT, before = b, after = !b,
                        reason = listOf(MemoryArchiveSetPayload.REASON_USER, MemoryArchiveSetPayload.REASON_DECAY).random(rng),
                    ),
                    caps,
                )
            }
        }
    }

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122591L
        println("MemoryProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val stores = listOf(
                EventStore(db, node = "desk0001", clockNowMs = { clock }),
                EventStore(db, node = "phone001", clockNowMs = { clock }),
            )
            val undoable = mutableListOf<Id>()
            repeat(rng.nextInt(5, 31)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 120_000)
                val store = stores.random(rng)
                val cmd = if (undoable.isNotEmpty() && rng.nextInt(6) == 0) Command.Undo(undoable.random(rng)) else randomCommand(rng, clock)
                val out = store.append(listOf(cmd), Actor.SYSTEM).single()
                if (out is AppendOutcome.Applied && out.event is Event.Undoable) undoable += out.event.id
            }
            val live = snapshot(db)
            val store = stores.first()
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
    fun inverseOfInverseIsIdentityForArchiveSet() {
        val rng = Random(2026122592L)
        repeat(1000) {
            val b = rng.nextBoolean()
            val p = MemoryArchiveSetPayload(
                if (rng.nextBoolean()) MEMORY_TARGET_EPISODE else MEMORY_TARGET_FACT, before = b, after = rng.nextBoolean(),
                reason = "r${rng.nextInt(3)}",
            )
            assertEquals(p, p.inverse().inverse())
            assertEquals(p.before, (p.inverse() as MemoryArchiveSetPayload).after)
        }
    }
}
