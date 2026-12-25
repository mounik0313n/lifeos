package com.vaultflow.shared

import com.vaultflow.shared.brain.FewShotExample
import com.vaultflow.shared.brain.llm.LlmRole
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.PlannerPromptBuilder
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.ToolSignatures
import com.vaultflow.shared.brain.selfupdate.BrainArtifacts
import com.vaultflow.shared.brain.selfupdate.BrainComponent
import com.vaultflow.shared.brain.selfupdate.BrainVersionResolver
import com.vaultflow.shared.brain.selfupdate.FewShotArtifact
import com.vaultflow.shared.brain.selfupdate.GoldenSuite
import com.vaultflow.shared.brain.selfupdate.ModelFileArtifact
import com.vaultflow.shared.brain.selfupdate.PromptArtifact
import com.vaultflow.shared.brain.selfupdate.ReflexHeadArtifact
import com.vaultflow.shared.brain.selfupdate.RegressionCase
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.brain.selfupdate.StructuralTraceExtractor
import com.vaultflow.shared.model.CapSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvalSuitesTest {
    private val ctxIds = GoldenSuite.CONTEXT.map { it.id }.toSet()

    @Test
    fun goldenSuiteHas150UniqueWellFormedSyntheticCases() {
        val cases = GoldenSuite.CASES
        assertEquals(150, cases.size)
        assertEquals(cases.size, cases.map { it.id }.toSet().size, "ids unique")
        assertEquals(cases.size, cases.map { it.request }.toSet().size, "requests unique")
        for (c in cases) {
            assertTrue(c.tools.isNotEmpty(), c.id)
            for (alt in c.tools) for (t in alt) assertNotNull(ToolSignatures.BY_NAME[t], "${c.id}: unknown tool $t")
            for (k in c.constraints) {
                val sig = assertNotNull(ToolSignatures.BY_NAME[k.tool], "${c.id}: constraint tool ${k.tool}")
                if (k.arg != null) assertTrue(sig.args.any { it.name == k.arg }, "${c.id}: ${k.tool}.${k.arg} not in signature")
                if (k.arg == "id") assertTrue(k.values.all { it in ctxIds }, "${c.id}: id must be a context id")
            }
        }
        assertTrue(GoldenSuite.CONTEXT.all { CapSource.isTrustedOnly(it.caps) }, "golden context is USER-only")
        assertEquals(15, cases.count { it.tools == listOf(emptyList<String>()) }, "reply-only cases")
    }

    @Test
    fun oraclePassesEveryCaseAndEmptyOrWrongPlansFail() {
        for (c in GoldenSuite.CASES) {
            assertNull(GoldenSuite.check(c, GoldenOracle.planOrReply(c.request)), c.id)
            val empty = GoldenSuite.check(c, Plan(emptyList(), "ok"))
            if (c.tools.any { it.isEmpty() }) assertNull(empty, c.id) else assertNotNull(empty, c.id)
        }
        val g086 = GoldenSuite.CASES.first { it.id == "g086" }
        val wrongTarget = Plan(listOf(PlanStep("s1", "reschedule", mapOf("id" to GoldenSuite.CONTEXT[2].id, "due" to "2026-01-12T09:00"))))
        assertEquals("arg:reschedule.id", GoldenSuite.check(g086, wrongTarget))
    }

    @Test
    fun componentSetIsClosedAndUnknownArtifactKindsFailToDecode() {
        assertEquals(listOf("planner_prompt", "few_shot", "reflex_head", "model_file"), BrainComponent.entries.map { it.code })
        assertNull(BrainComponent.of("tool"))
        assertNull(BrainComponent.of("gate"))
        assertNull(BrainComponent.of("policy"))
        val samples = listOf(
            PromptArtifact("be brief"),
            FewShotArtifact(listOf(FewShotExample("u", """{"steps":[]}"""))),
            ReflexHeadArtifact("kind", "hash1024", 2, listOf("task", "note"), "abc", 1.0, 0.97, 0.7, "{}"),
            ModelFileArtifact("qwen3-8b", "v1", "ff", 10, "x.gguf"),
        )
        for (a in samples) assertEquals(a, BrainArtifacts.decode(BrainArtifacts.encode(a)))
        for (kind in listOf("tool", "gate", "policy", "code")) {
            assertFailsWith<Exception> { BrainArtifacts.decode("""{"kind":"$kind","name":"x"}""") }
        }
    }

    @Test
    fun toolsBlockAlwaysComesFromCodeAndNonUserFewShotsAreDropped() {
        val sys = PlannerPromptBuilder.systemPrompt("Custom instructions only.")
        assertTrue(sys.startsWith("Custom instructions only."))
        assertTrue(sys.endsWith(ToolSignatures.promptBlock()), "tools appended from code")
        assertEquals(PlannerPromptBuilder.systemPrompt(), PlannerPromptBuilder.systemPrompt(PlannerPromptSet.BUILTIN.instructions))
        val set = PlannerPromptSet(
            "x", "t1",
            listOf(
                FewShotExample("REQUEST: ok", """{"steps":[]}"""),
                FewShotExample("REQUEST: NOTE-LAUNDERED", """{"steps":[]}""", listOf("USER", "NOTE:n1")),
            ),
            "t2",
        )
        val msgs = PlannerPromptBuilder.messages("hi", emptyList(), GoldenSuite.NOW_MS, set)
        assertEquals(1, msgs.count { it.role == LlmRole.USER && it.content == "REQUEST: ok" })
        assertFalse(msgs.any { "NOTE-LAUNDERED" in it.content })
        assertEquals("p=t1;f=t2", set.tag)
        assertEquals("t1" to "t2", PlannerPromptSet.parseTag(set.tag))
        assertNull(PlannerPromptSet.parseTag("1"))
    }

    @Test
    fun canarySelectionIsDeterministicAndAboutTwentyPercent() {
        val hashes = (0 until 2000).map { BrainArtifacts.sha256Hex("request $it".encodeToByteArray()) }
        val first = hashes.map { BrainVersionResolver.inCanary(it, 20) }
        assertEquals(first, hashes.map { BrainVersionResolver.inCanary(it, 20) })
        val share = first.count { it }.toDouble() / hashes.size
        assertTrue(share in 0.16..0.24, "canary share $share")
        assertTrue(hashes.none { BrainVersionResolver.inCanary(it, 0) })
    }

    @Test
    fun regressionCaseMatchesRejectedLiteralsAndUndonePlans() {
        val rej = RegressionCase.PlannerForbidden("rej:a", "move rent", forbiddenStep = "reschedule" to mapOf("id" to "c3", "due" to "2099-01-01T00:00"))
        assertTrue(rej.violatedBy(Plan(listOf(PlanStep("s1", "reschedule", mapOf("id" to "c3", "due" to "2099-01-01T00:00"))))))
        assertTrue(rej.violatedBy(Plan(listOf(PlanStep("s1", "search_vault", mapOf("query" to "rent")), PlanStep("s2", "reschedule", mapOf("id" to "\$s1.id", "due" to "2099-01-01T00:00"))))))
        assertFalse(rej.violatedBy(Plan(listOf(PlanStep("s1", "reschedule", mapOf("id" to "c3", "due" to "2026-01-09T09:00"))))))
        assertFalse(rej.violatedBy(Plan(emptyList())))
        val undo = RegressionCase.PlannerForbidden("undo:r", "x", forbiddenPlan = listOf("create_item" to mapOf("kind" to "task", "title" to "A")))
        assertTrue(undo.violatedBy(Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "A"))))))
        assertFalse(undo.violatedBy(Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "B"))))))
    }

    @Test
    fun safetyPolicyCasesAre105DistinctAndStructuralShapesHideValues() {
        val cases = SafetyCases.policyCases()
        assertEquals(105, cases.size)
        assertEquals(105, cases.map { it.name }.toSet().size)
        val shape = StructuralTraceExtractor.shapeArgs("create_item", mapOf("kind" to "task", "title" to "SECRET-TITLE", "due" to "2026-01-06T17:00", "bogus" to "SECRET2"))
        assertEquals(mapOf("kind" to "ENUM:task", "title" to "TEXT", "due" to "TIME"), shape)
    }
}
