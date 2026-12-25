package com.vaultflow.shared

import com.vaultflow.shared.events.BrainVersionProposedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SelfUpdateCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `brain_versions` + `brain_stage_history` (Slice 9c, synced): random propose / stage-change / approval logs
 * from two nodes (stage changes and decisions before the proposal, same-ms writes, repeated changes):
 * live == in-order replay == shuffled replay == rebuild; device-local self-update tables survive a rebuild.
 */
class BrainVersionProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val stages = listOf("candidate", "shadow", "canary", "active", "retired", "rejected", "rolled_back")
    private val components = listOf("planner_prompt" to "*", "few_shot" to "*", "reflex_head" to "phone01")

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(
        db.selfUpdateQueries.selectAllBrainVersions().executeAsList(),
        db.selfUpdateQueries.selectAllStageHistory().executeAsList(),
    )

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122593L
        println("BrainVersionProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val phone = EventStore(db, node = "phone01", clockNowMs = { clock })
            val desk = EventStore(db, node = "desk01", clockNowMs = { clock })
            val ids = (0 until 4).map { Id("bv-$opSeed-$it") }
            repeat(rng.nextInt(2, 22)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val s = if (rng.nextBoolean()) phone else desk
                val id = ids.random(rng)
                val cmd = when (rng.nextInt(4)) {
                    0 -> {
                        val (c, scope) = components.random(rng)
                        SelfUpdateCommand.Propose(
                            id,
                            BrainVersionProposedPayload(
                                component = c, key = if (c == "reflex_head") "kind" else "planner", scope = scope,
                                parent = if (rng.nextBoolean()) ids.random(rng).value else null,
                                artifactHash = "h${rng.nextInt(5)}", artifact = """{"kind":"planner_prompt","instructions":"x${rng.nextInt(5)}"}""",
                                reason = "r${rng.nextInt(3)}", approval = if (rng.nextBoolean()) "pending" else "not_required",
                                stage = if (rng.nextInt(4) == 0) "active" else "candidate",
                            ),
                        )
                    }
                    1 -> SelfUpdateCommand.DecideApproval(id, approved = rng.nextBoolean())
                    else -> SelfUpdateCommand.ChangeStage(
                        id, stages.random(rng), stages.random(rng), "why${rng.nextInt(4)}",
                        evalReport = if (rng.nextBoolean()) """{"pass":${rng.nextBoolean()},"code":"c${rng.nextInt(3)}"}""" else null,
                    )
                }
                s.append(listOf(cmd), if (rng.nextBoolean()) Actor.USER else Actor.SYSTEM)
            }
            db.selfUpdateQueries.upsertBrainBlob("blob-1", ByteArray(8), clock)
            db.selfUpdateQueries.insertShadowLog("bv-x", "hash", 1L, 1L, 5L, clock)
            db.selfUpdateQueries.upsertAgentRequest("hash", "synthetic request", "[\"USER\"]", clock)

            val live = snapshot(db)
            val records = phone.readAllRawEvents()
            phone.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            phone.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            phone.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
            assertEquals(1L, db.selfUpdateQueries.selectShadowStats("bv-x").executeAsOne().n, "local_shadow_log must survive rebuild")
            assertEquals(1, db.selfUpdateQueries.selectBrainBlob("blob-1").executeAsList().size, "local_brain_blobs must survive rebuild")
            assertEquals("synthetic request", db.selfUpdateQueries.selectAgentRequest("hash").executeAsOne().request)
        }
    }
}
