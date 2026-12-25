package com.vaultflow.shared

import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordLedgerEntryCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `ledger` read model (Slice 10, synced): random logs incl. duplicate entry ids and same-ms writes:
 * live == in-order replay == shuffled replay == rebuild, and device-local `local_rule_state` survives
 * `rebuildProjections()`.
 */
class LedgerProjectionPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)

    private fun snapshot(db: VaultFlowDatabase): List<Any> = listOf(db.connectorsQueries.selectAllLedger().executeAsList())

    @Test
    fun liveEqualsReplayEqualsShuffledReplay() = runBlockingTest {
        val seed = 2026122510L
        println("LedgerProjectionPropertyTest seed=$seed")
        seededCheckAll(iterations = 1000, seed = seed, genSeedArb) { opSeed ->
            val rng = Random(opSeed)
            var clock = 1_798_000_000_000L
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { clock })
            val ids = (0 until 5).map { Id("led-$opSeed-$it") }
            repeat(rng.nextInt(2, 20)) {
                if (rng.nextInt(3) != 0) clock += rng.nextLong(1, 60_000)
                val pkg = listOf("com.phonepe.app", "net.one97.paytm", "com.google.android.apps.messaging").random(rng)
                store.append(
                    listOf(
                        RecordLedgerEntryCommand(
                            entryId = ids.random(rng),
                            payload = LedgerEntryRecordedPayload(
                                at = 1_798_000_000_000L + rng.nextLong(0, 86_400_000L),
                                amountPaise = rng.nextLong(1, 10_000_000),
                                direction = if (rng.nextBoolean()) "debit" else "credit",
                                counterparty = "Demo ${rng.nextInt(9)}",
                                source = "upi.demo",
                                rawRef = "sig-${rng.nextInt(99)}",
                            ),
                            caps = listOf(CapSource.notif(pkg)),
                        ),
                    ),
                    Actor.SYSTEM,
                )
            }
            db.connectorsQueries.upsertRuleState("upi_large_debit", clock, 2)

            val live = snapshot(db)
            val records = store.readAllRawEvents()
            store.replayInOrder(records)
            assertEquals(live, snapshot(db), "in-order replay differs (opSeed=$opSeed)")
            store.replayInOrder(records.shuffled(Random(opSeed xor 0x1ED6E5)))
            assertEquals(live, snapshot(db), "shuffled replay differs (opSeed=$opSeed)")
            store.rebuildProjections()
            assertEquals(live, snapshot(db), "rebuild differs (opSeed=$opSeed)")
            assertEquals(2L, db.connectorsQueries.selectRuleState("upi_large_debit").executeAsOne().fires, "local_rule_state must survive rebuild")
        }
    }
}
