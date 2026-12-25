package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `signals` read model (Slice 6): random signal logs (incl. duplicate ids and same-ms writes):
 * live == in-order replay == shuffled replay, and `rebuildProjections()` never touches the
 * device-local `local_nudges` / `local_nudge_mutes`.
 */
class SignalProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)
    private val apps = listOf("code", "chrome", "idea64", "vfprivate")

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(db.workQueries.selectAllSignals().executeAsList())

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122561L
        println("SignalProjectionPropertyTest.liveEqualsReplayEqualsShuffledReplay seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "desk01", clockNowMs = { clock })
            val ids = (0 until 6).map { Id("sig-$opSeed-$it") }
            repeat(rng.nextInt(3, 25)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val at = 1_798_000_000_000L + rng.nextInt(0, 50) * 300_000L
                val secs = rng.nextInt(1, 11) * 30
                val data = WorkActivityData(
                    app = apps.random(rng),
                    title = if (rng.nextBoolean()) "T${rng.nextInt(9)}" else null,
                    titleHash = if (rng.nextBoolean()) "h${rng.nextInt(9)}" else null,
                    repo = if (rng.nextBoolean()) "repo${rng.nextInt(3)}" else null,
                    seconds = secs,
                    minutes = secs / 60.0,
                )
                store.append(
                    listOf(
                        RecordSignalCommand(
                            // Reused ids model a duplicate delivery of the same signal id.
                            signalId = ids.random(rng),
                            source = SignalRecordedPayload.SOURCE_DESK_WORK_SENSOR,
                            kind = SignalRecordedPayload.KIND_WORK_ACTIVITY,
                            at = at,
                            data = EventCodec.json.encodeToJsonElement(WorkActivityData.serializer(), data).jsonObject,
                            ttlUntil = at + rng.nextLong(1, 30) * 86_400_000L,
                        ),
                    ),
                    Actor.SYSTEM,
                )
            }
            db.workQueries.insertNudge("n-$opSeed", "2026-12-25", "drift", "youtube", null, clock)
            db.workQueries.muteNudgeKey("reddit", clock)

            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x5EED)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            store.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
            assertEquals(1L, db.workQueries.countNudgesForDay("2026-12-25").executeAsOne(), "local_nudges must survive rebuild")
            assertEquals(listOf("reddit"), db.workQueries.selectNudgeMutes().executeAsList().map { it.nudge_key })
        }
    }
}
