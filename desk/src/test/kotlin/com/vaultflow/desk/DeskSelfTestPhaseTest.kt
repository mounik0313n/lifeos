package com.vaultflow.desk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `--phase` parsing: an unknown name must never silently fall back to phase 1. */
class DeskSelfTestPhaseTest {
    @Test
    fun noPhaseDefaultsToOne() = assertEquals(1, DeskSelfTest.resolvePhase(null))

    @Test
    fun numericPhasesPassThrough() {
        for (n in 1..9) assertEquals(n, DeskSelfTest.resolvePhase(n.toString()))
    }

    @Test
    fun everyKnownNameResolvesToADistinctNonDefaultPhase() {
        val names = DeskSelfTest.KNOWN_PHASE_NAMES
        for (expected in listOf("brain", "vault", "night", "voice", "evals", "security", "guardian", "rules", "sync", "sync-peer", "ui", "guide", "export", "onboarding")) {
            assertTrue(expected in names, "missing phase name $expected")
        }
        assertTrue("money" !in names, "the money phase left with the Money screen (owner 2026-12-26)")
        val ids = names.map { assertNotNull(DeskSelfTest.resolvePhase(it), it) }
        assertEquals(ids.size, ids.toSet().size, "phase ids must be distinct")
        assertTrue(ids.none { it in 1..9 }, "a named phase must not alias a numeric phase")
    }

    @Test
    fun unknownNamesAreRejected() {
        for (bad in listOf("guardain", "UI", "", "sync_peer", "phase1", "1a")) {
            assertNull(DeskSelfTest.resolvePhase(bad), "'$bad' must be unknown")
        }
        assertEquals(2, DeskSelfTest.EXIT_UNKNOWN_PHASE)
    }
}
