package com.vaultflow.shared

import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Audit #3: `action_queue` is order-independent. Live state == in-order replay == shuffled
 * replay over random ActionQueued / ActionDecided sequences; a decision applied BEFORE its
 * queue event keeps its status (placeholder row), and competing decisions resolve by HLC.
 */
class ActionQueueReplayPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val ids = listOf("a1", "a2", "a3")
    private val statuses = listOf("approved", "rejected", "edited", "expired", "failed")

    private fun snapshot(db: VaultFlowDatabase) =
        db.vaultFlowQueries.selectAllActions().executeAsList().sortedBy { it.id }

    private fun queue(id: String, rng: Random, clock: Long) = Command.QueueAction(
        actionId = Id(id),
        runId = "run-${rng.nextInt(3)}",
        planStep = "s${rng.nextInt(1, 4)}",
        tool = listOf("reschedule", "archive_item", "update_item").random(rng),
        argsJson = """{"id":"it-${rng.nextInt(5)}"}""",
        diff = "d${rng.nextInt(9)}",
        risk = listOf("MEDIUM", "HIGH").random(rng),
        expiresAt = clock + 172_800_000L,
        caps = listOf(if (rng.nextBoolean()) CapSource.USER else CapSource.note("n${rng.nextInt(3)}")),
    )

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122581L
        println("ActionQueueReplayPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "desk01", clockNowMs = { clock })
            repeat(rng.nextInt(2, 16)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val id = ids.random(rng)
                val cmd: Command = if (rng.nextInt(3) == 0) queue(id, rng, clock) else Command.DecideAction(Id(id), statuses.random(rng))
                store.append(listOf(cmd), Actor.USER)
            }
            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.reversed())
            assertEquals(live, snapshot(db), "reversed replay differs (opSeed=$opSeed)")
        }
    }

    @Test
    fun decisionArrivingBeforeQueueIsKeptAndLaterDecisionWinsByHlc() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { clock })
        store.append(listOf(queue("a1", Random(1), clock)), Actor.USER)
        clock += 1_000
        store.append(listOf(Command.DecideAction(Id("a1"), "approved")), Actor.USER)
        clock += 1_000
        store.append(listOf(Command.DecideAction(Id("a1"), "failed")), Actor.USER)
        val live = snapshot(db).single()
        assertEquals("failed", live.status)
        assertEquals(clock, live.decided_at)

        val recs = store.readAllRawEvents()
        // decided(failed), decided(approved), queued — worst case order.
        store.replayInOrder(recs.reversed())
        assertEquals(live, snapshot(db).single())
        // Pending list never shows a decided (or placeholder) row.
        assertEquals(0, db.vaultFlowQueries.selectPendingActions().executeAsList().size)
    }
}
