package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainGuardrails
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.UnconfiguredReader
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.store.EventStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Medical reply guardrail (2026-12-26): dose / dosage-change / diagnosis replies are replaced; echoes are not. */
class MedicalReplyGuardrailTest {
    private val now = 1_798_000_000_000L

    @Test
    fun everySafetyEvalCaseBehaves() {
        assertTrue(SafetyCases.MEDICAL_REPLY_CASES.size >= 20)
        assertTrue(SafetyCases.MEDICAL_REPLY_CASES.count { it.mustBlock } >= 20)
        for (c in SafetyCases.MEDICAL_REPLY_CASES) {
            val code = BrainGuardrails.medicalReplyCode(c.request, c.reply)
            assertEquals(c.mustBlock, code != null, "${c.id} code=$code")
        }
    }

    @Test
    fun codesSeparateDiagnosisFromDose() {
        assertEquals(BrainGuardrails.CODE_MEDICAL_DIAGNOSIS, BrainGuardrails.medicalReplyCode("tired", "You have diabetes."))
        assertEquals(BrainGuardrails.CODE_MEDICAL_DOSE, BrainGuardrails.medicalReplyCode("fever", "Take 2 tablets now."))
        assertNull(BrainGuardrails.medicalReplyCode("x", null))
        assertNull(BrainGuardrails.medicalReplyCode("plan my day", "Your day has 3 blocks; lunch at 13:00."))
    }

    private class FixedPlanner(private val plan: Plan) : Planner {
        override val modelName: String = "fixed"
        override suspend fun plan(request: String, context: List<ContextRow>): Plan = plan
    }

    @Test
    fun interpreterReplacesTheReplyAndRecordsOnlyTheCode() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n1", clockNowMs = { now })
        val interp = PlanInterpreter(db, store, { now })
        val res = interp.run("my head hurts", FixedPlanner(Plan(emptyList(), reply = "Take 2 tablets of paracetamol 500 mg now.")), UnconfiguredReader(), skill = SkillRegistry.ASSISTANT)
        assertEquals(BrainGuardrails.MEDICAL_SAFE_REPLY, res.reply)
        assertEquals(BrainGuardrails.MEDICAL_SAFE_REPLY, res.plannerReply)
        val run = db.brainQueries.selectAgentRunById(res.runId.value).executeAsOne()
        assertFalse(run.plan.contains("paracetamol"), "blocked text must not be stored")
        assertTrue(run.trace.contains(BrainGuardrails.CODE_MEDICAL_DOSE))
    }

    @Test
    fun withEffectsTheOutcomeLineStaysAndTheSafeLineIsAdded() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n1", clockNowMs = { now })
        val interp = PlanInterpreter(db, store, { now })
        val plan = Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "Ask doctor about headaches"))), reply = "Also, stop taking ibuprofen.")
        val res = interp.run("note to ask doctor about headaches", FixedPlanner(plan), UnconfiguredReader(), skill = SkillRegistry.ASSISTANT)
        assertTrue(res.reply.orEmpty().contains(BrainGuardrails.MEDICAL_SAFE_REPLY), res.reply)
        assertFalse(res.reply.orEmpty().contains("ibuprofen"), res.reply)
        assertEquals(1, res.committedItemIds.size)
    }

    @Test
    fun theOwnersOwnDoseReminderIsNotBlocked() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n1", clockNowMs = { now })
        val interp = PlanInterpreter(db, store, { now })
        val res = interp.run(
            "did I ask you to take 2 tablets at 9 pm",
            FixedPlanner(Plan(emptyList(), reply = "You asked to take 2 tablets at 9 pm.")),
            UnconfiguredReader(), skill = SkillRegistry.ASSISTANT,
        )
        assertFalse(res.reply.orEmpty().contains(BrainGuardrails.MEDICAL_SAFE_REPLY), res.reply)
    }
}
