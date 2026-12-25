package com.vaultflow.shared

import com.vaultflow.shared.model.Hlc
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HlcOrderPropertyTest {
    private val nodeArb = Arb.of("phone01", "desk01", "mac02", "alpha", "z_99")
    private val wallArb = Arb.long(0L..Hlc.MAX_WALL_MS)
    private val counterArb = Arb.int(0..Hlc.MAX_COUNTER)

    @Test
    fun fixedWidthLexicalOrderMatchesCompareTo() = runBlockingTest {
        val seed = 2026122501L
        var count = 0
        println("HlcOrderPropertyTest.fixedWidthLexicalOrderMatchesCompareTo seed=$seed")
        checkAll(
            iterations = 1000,
            wallArb, counterArb, nodeArb,
            wallArb, counterArb, nodeArb,
        ) { w1, c1, n1, w2, c2, n2 ->
            val a = Hlc(w1, c1, n1)
            val b = Hlc(w2, c2, n2)
            val cmp = a.compareTo(b).compareTo(0)
            val lex = a.toFixedWidth().compareTo(b.toFixedWidth()).compareTo(0)
            assertEquals(cmp, lex, "Mismatch for $a vs $b")
            assertEquals(a, Hlc.parse(a.toFixedWidth()))
            count++
        }
        assertEquals(1000, count)
    }

    @Test
    fun counterOverflowBumpsWallMs() {
        val full = Hlc(wallMs = 1_000L, counter = Hlc.MAX_COUNTER, node = "phone01")
        val next = Hlc.next(full, nowMs = 1_000L, node = "phone01")
        assertEquals(1_001L, next.wallMs)
        assertEquals(0, next.counter)
        assertTrue(next > full)

        val recv = Hlc.recv(full, full, nowMs = 1_000L, node = "desk01")
        assertEquals(1_001L, recv.wallMs)
        assertEquals(0, recv.counter)
        assertTrue(recv > full)
    }
}
