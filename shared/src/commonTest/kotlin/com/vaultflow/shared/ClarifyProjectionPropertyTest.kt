package com.vaultflow.shared

import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.ClarifyCommand
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `clarify_cards` read model (Slice 9a): random request / resolve / dismiss logs (incl. resolve-before-request
 * on another node, repeated resolves, same-ms writes): live == in-order replay == shuffled replay ==
 * rebuild, and the device-local Reflex tables are never touched by a rebuild.
 */
class ClarifyProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val heads = listOf("kind", "area")
    private val opts = listOf("task", "note", "reminder", "work", "home", "money")

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(db.retrievalQueries.selectAllClarify().executeAsList())

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122591L
        println("ClarifyProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val phone = EventStore(db, node = "phone01", clockNowMs = { clock })
            val desk = EventStore(db, node = "desk01", clockNowMs = { clock })
            val cards = (0 until 4).map { Id("cc-$opSeed-$it") }
            repeat(rng.nextInt(2, 20)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 30_000)
                val s = if (rng.nextBoolean()) phone else desk
                val card = cards.random(rng)
                val head = heads.random(rng)
                val cmd = if (rng.nextInt(3) == 0) {
                    val o = opts.shuffled(rng).take(rng.nextInt(2, 4))
                    ClarifyCommand.Request(card, "item-${rng.nextInt(3)}", head, "Q$head", o)
                } else {
                    ClarifyCommand.Resolve(card, "item-${rng.nextInt(3)}", head, if (rng.nextInt(4) == 0) null else opts.random(rng))
                }
                s.append(listOf(cmd), Actor.USER)
            }
            db.retrievalQueries.insertReflexLog("0011223344556677", "kind", 0.4, "fallback", 1L, clock)
            db.retrievalQueries.upsertVec("item", "item-0", "m@256", 1L, "h", ByteArray(4), clock)

            val live = snapshot(db)
            val records = phone.readAllRawEvents()
            phone.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            phone.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            phone.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
            assertEquals(1L, db.retrievalQueries.countReflexLog().executeAsOne(), "local_reflex_log must survive rebuild")
            assertEquals(1L, db.retrievalQueries.countVecForModel("item", "m@256").executeAsOne(), "local_vec_map must survive rebuild")
        }
    }
}
