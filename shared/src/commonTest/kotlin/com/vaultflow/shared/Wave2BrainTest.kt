package com.vaultflow.shared

import com.vaultflow.shared.brain.PlanGrammar
import com.vaultflow.shared.brain.RoutingHints
import com.vaultflow.shared.brain.StaticPlanChecker
import com.vaultflow.shared.brain.ToolSignatures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Wave 2 (2026-12-26): positional step refs in the planner grammar + deterministic routing hints. Synthetic text. */
class Wave2BrainTest {
    private val gbnf = PlanGrammar.plannerGbnf(ToolSignatures.EXPOSED)

    @Test
    fun stepNumbersAllowedAtEachPosition() {
        assertNull(PlanGrammar.refNumbers(0))
        assertEquals("[1-1]", PlanGrammar.refNumbers(1))
        assertEquals("[1-9]", PlanGrammar.refNumbers(9))
        assertEquals("( [1-9] | \"1\" [0-1] )", PlanGrammar.refNumbers(11))
    }

    @Test
    fun firstStepCannotReferenceAnyStep() {
        val chr1 = gbnf.lines().single { it.startsWith("chr1 ::=") }
        assertFalse("\"\$s\"" in chr1, chr1)
        assertEquals("tail1 ::= \"\$\"", gbnf.lines().single { it.startsWith("tail1 ::=") })
    }

    @Test
    fun stepKReferencesOnlyEarlierSteps() {
        assertEquals("chr3 ::= plainchr | \"\$\" nons | \"\$s\" [1-2] nondigit", gbnf.lines().single { it.startsWith("chr3 ::=") })
        assertEquals("tail3 ::= \"\$\" | \"\$s\" [1-2]", gbnf.lines().single { it.startsWith("tail3 ::=") })
        val last = StaticPlanChecker.MAX_STEPS
        assertTrue(gbnf.lines().single { it.startsWith("chr$last ::=") }.contains("( [1-9] | \"1\" [0-1] )"))
    }

    @Test
    fun stepIdsArePositionalAndArgsUseTheirPositionsString() {
        val create3 = gbnf.lines().single { it.startsWith("step-create-item-3 ::=") }
        assertTrue("\"\\\"s3\\\"\"" in create3, create3)
        assertTrue(" str3 " in create3, create3)
        assertFalse(" str2 " in create3)
        assertTrue(gbnf.lines().single { it.startsWith("p1 ::=") }.contains("step-create-item-1"))
        // Every p<k> / str<k> / chr<k> / tail<k> rule that is referenced is defined.
        val defined = gbnf.lines().filter { "::=" in it }.map { it.substringBefore("::=").trim() }.toSet()
        for (k in 1..StaticPlanChecker.MAX_STEPS) {
            for (r in listOf("p$k", "str$k", "chr$k", "tail$k")) assertTrue(r in defined, r)
        }
        for (r in listOf("plainchr", "nons", "nondigit", "esc", "ws", "str")) assertTrue(r in defined, r)
        assertTrue(gbnf.length < 200_000, "grammar size ${gbnf.length}")
    }

    @Test
    fun routingHintsForTheQaModelGaps() {
        assertTrue(RoutingHints.hint("groceries task ayipoyindi, done ani mark cheyyi")!!.startsWith("update_item"))
        assertTrue(RoutingHints.hint("doodh wala kaam ho gaya")!!.startsWith("update_item"))
        assertTrue(RoutingHints.hint("remind me to call the plumber kal 5 baje")!!.startsWith("create_item"))
        assertTrue(RoutingHints.hint("repu 5 gantalaki plumber ki call cheyyali gurtu cheyyi")!!.startsWith("create_item"))
        assertTrue(RoutingHints.hint("what's my most urgent task?")!!.startsWith("list_day"))
        assertTrue(RoutingHints.hint("ee roju naa schedule enti")!!.startsWith("list_day"))
        assertTrue(RoutingHints.hint("aaj kya karna hai")!!.startsWith("list_day"))
        assertNull(RoutingHints.hint("cancel my reminder about the plumber"))
        assertFalse(RoutingHints.hint("stop reminding me about gym").orEmpty().startsWith("create_item"))
    }
}
