package com.vaultflow.shared

import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Hlc
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HashChainTamperPropertyTest {
    private val titleArb = Arb.string(minSize = 1, maxSize = 20)
    private val countArb = Arb.int(2..6)
    private val byteIdxArb = Arb.int(0..1000)

    @Test
    fun detectsAnySingleByteTamperReorderOrNonTailDeletion() = runBlockingTest {
        val seed = 2026122503L
        var count = 0
        println("HashChainTamperPropertyTest.detectsAnySingleByteTamperReorderOrNonTailDeletion seed=$seed")

        checkAll(
            iterations = 1000,
            titleArb, countArb, byteIdxArb,
        ) { title, n, rawIdx ->
            val chain = mutableListOf<RawEventRecord>()
            var prevHash: String? = null
            for (seq in 0L until n.toLong()) {
                val hlc = Hlc(1_798_000_000_000L + seq, 0, "phone01").toFixedWidth()
                val payload = ItemCreatedPayload(ItemSnapshot(kind = "task", title = "$title-$seq"))
                val payloadBytes = EventCodec.encodePayload(payload)
                val id = "ev-$count-$seq"
                val hash = EventHasher.compute(
                    id = id,
                    hlc = hlc,
                    node = "phone01",
                    seq = seq,
                    v = 1,
                    type = payload.typeName,
                    entity = "item",
                    entityId = "item-$seq",
                    actor = "user",
                    caps = "[\"USER\"]",
                    undoOf = null,
                    sagaId = null,
                    prevHash = prevHash,
                    payloadBytes = payloadBytes,
                )
                chain.add(
                    RawEventRecord(
                        id = id,
                        hlc = hlc,
                        node = "phone01",
                        seq = seq,
                        v = 1,
                        type = payload.typeName,
                        entity = "item",
                        entityId = "item-$seq",
                        payloadBytes = payloadBytes,
                        actor = "user",
                        caps = "[\"USER\"]",
                        undoOf = null,
                        sagaId = null,
                        hash = hash,
                        prevHash = prevHash,
                    ),
                )
                prevHash = hash
            }

            // Valid chain passes
            assertIs<ChainVerificationResult.Valid>(EventHasher.verifyChain(chain))

            // 1. Single-byte tamper in payloadBytes
            val targetIdx = rawIdx % chain.size
            val target = chain[targetIdx]
            val tamperedBytes = target.payloadBytes.copyOf()
            val flipPos = rawIdx % tamperedBytes.size
            tamperedBytes[flipPos] = (tamperedBytes[flipPos].toInt() xor 0x01).toByte()
            val tamperedChain = chain.toMutableList().apply {
                this[targetIdx] = target.copy(payloadBytes = tamperedBytes)
            }
            assertIs<ChainVerificationResult.Broken>(EventHasher.verifyChain(tamperedChain))

            // 2. Reorder
            val reordered = chain.toMutableList().apply {
                val tmp = this[0]
                this[0] = this[1]
                this[1] = tmp
            }
            assertIs<ChainVerificationResult.Broken>(EventHasher.verifyChain(reordered))

            // 3. Deletion (any non-tail event breaks seq/prev_hash linkage;
            //    tail truncation is detected against external head hash / max_seq in sync/backup)
            val deleteIdx = rawIdx % (chain.size - 1)
            val deleted = chain.toMutableList().apply { removeAt(deleteIdx) }
            assertIs<ChainVerificationResult.Broken>(EventHasher.verifyChain(deleted))

            // 4. Single-byte tamper in header (seq/node/actor)
            val headerTampered = chain.toMutableList().apply {
                this[targetIdx] = target.copy(actor = target.actor + "x")
            }
            assertIs<ChainVerificationResult.Broken>(EventHasher.verifyChain(headerTampered))

            count++
        }
        assertEquals(1000, count)
    }
}
