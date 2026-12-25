package com.vaultflow.shared

import com.vaultflow.shared.model.Hlc
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HlcOrderPropertyTest {
    private val nodeArb = Arb.of("phone01", "desk01", "mac02", "alpha", "z_99")
    private val wallArb = Arb.long(0L..Hlc.MAX_WALL_MS)
    private val safeWallArb = Arb.long(0L..(Hlc.MAX_WALL_MS - 10L))
    private val counterArb = Arb.int(0..Hlc.MAX_COUNTER)

    @Test
    fun fixedWidthLexicalOrderMatchesCompareTo() = runBlockingTest {
        val seed = 2026122501L
        var count = 0
        println("HlcOrderPropertyTest.fixedWidthLexicalOrderMatchesCompareTo seed=$seed")
        seededCheckAll(
            iterations = 1000,
            seed = seed,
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
    fun hlcNextAndRecvAreStrictlyMonotonic() = runBlockingTest {
        val seed = 2026122511L
        var count = 0
        println("HlcOrderPropertyTest.hlcNextAndRecvAreStrictlyMonotonic seed=$seed")
        seededCheckAll(
            iterations = 1000,
            seed = seed,
            safeWallArb, counterArb, nodeArb,
            safeWallArb, counterArb, nodeArb,
            safeWallArb,
        ) { wLocal, cLocal, nLocal, wRemote, cRemote, nRemote, nowMs ->
            val local = Hlc(wLocal, cLocal, nLocal)
            val remote = Hlc(wRemote, cRemote, nRemote)

            val next = Hlc.next(local, nowMs, nLocal)
            assertTrue(next > local, "Hlc.next must be > prev: next=$next prev=$local now=$nowMs")
            assertTrue(next.wallMs >= nowMs, "Hlc.next wallMs must be >= nowMs")

            val recv = Hlc.recv(local, remote, nowMs, nLocal)
            assertTrue(recv > local, "Hlc.recv must be > local: recv=$recv local=$local remote=$remote now=$nowMs")
            assertTrue(recv > remote, "Hlc.recv must be > remote: recv=$recv local=$local remote=$remote now=$nowMs")
            assertTrue(recv.wallMs >= nowMs, "Hlc.recv wallMs must be >= nowMs")
            count++
        }
        assertEquals(1000, count)
    }

    @Test
    fun propTestSeedReproducesIdenticalFirstValues() = runBlockingTest {
        val seed = 2026122599L
        val run1 = mutableListOf<String>()
        val run2 = mutableListOf<String>()

        seededCheckAll(iterations = 3, seed = seed, safeWallArb, counterArb, nodeArb) { w, c, n ->
            run1.add(Hlc(w, c, n).toFixedWidth())
        }
        seededCheckAll(iterations = 3, seed = seed, safeWallArb, counterArb, nodeArb) { w, c, n ->
            run2.add(Hlc(w, c, n).toFixedWidth())
        }

        println("SeedDeterminism seed=$seed run1=$run1 run2=$run2")
        assertEquals(3, run1.size)
        assertEquals(run1, run2, "Same seed must produce identical generated values")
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
