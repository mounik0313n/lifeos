package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainGuardrails
import com.vaultflow.shared.brain.FakePlanner
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.LlmPlanner
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDateTime

/**
 * Overnight round 2026-12-26: cold-start warm-up, guardrails (redaction, mass-destructive refusal, daily auto-create
 * quota) and the Telugu/Hindi safety scenarios. Real DB + EventStore + Interpreter + gates; planner/LLM are fakes.
 * Synthetic data only (the numbers below are made up and not valid identifiers).
 */
class OvernightGuardrailsTest {
    private val t0 = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 10, 0))
    private val noReader = FakeReader { _, _ -> emptyMap() }

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val interp: PlanInterpreter)

    private fun env(): Env {
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { t0 })
        return Env(db, store, PlanInterpreter(db, store, { t0 }, deviceAffinity = "desk"))
    }

    private suspend fun Env.seedRent(): String {
        store.append(listOf(Command.CreateItem(Id("user-rent"), ItemSnapshot("task", "Pay rent"), listOf(CapSource.USER))), Actor.USER)
        return "user-rent"
    }

    // ---- cold start ----

    @Test
    fun warmUpSendsThePlannersExactPrefixWithOneToken() = runBlockingTest {
        val fake = FakeLlmExecutor { FakeLlmExecutor.ok("""{"steps":[],"reply":"ok"}""") }
        val planner = LlmPlanner(fake, { t0 }, maxTokens = LlmPlanner.DESK_MAX_TOKENS, budgetMs = LlmPlanner.DESK_BUDGET_MS, skill = SkillRegistry.ASSISTANT_DESK)
        assertEquals(3L, planner.warmUp())
        planner.plan("what's on today", emptyList())
        val (warm, real) = fake.requests
        assertEquals(LlmPlanner.WARM_UP_TOKENS, warm.maxTokens)
        assertNull(warm.grammar)
        // Everything before the final user turn is identical, so llama-server's prompt cache covers it.
        assertEquals(real.messages.dropLast(1), warm.messages.dropLast(1))
        assertTrue(warm.messages.size > 2)
    }

    @Test
    fun warmUpFailureIsSilent() = runBlockingTest {
        val planner = LlmPlanner(FakeLlmExecutor.failing(LlmError.Timeout()), { t0 })
        assertNull(planner.warmUp())
    }

    @Test
    fun contextFullShrinksThePromptAndRetriesOnce() = runBlockingTest {
        var n = 0
        val fake = FakeLlmExecutor {
            if (n++ == 0) com.vaultflow.shared.brain.llm.LlmResult.Failure(LlmError.BadOutput("context_full"), 5)
            else FakeLlmExecutor.ok("""{"steps":[],"reply":"ok"}""")
        }
        val planner = LlmPlanner(fake, { t0 })
        planner.plan("what's my day", emptyList())
        assertEquals(2, fake.requests.size)
        assertTrue(fake.requests[1].messages.size < fake.requests[0].messages.size, "second attempt drops few-shots")
    }

    // ---- redaction ----

    @Test
    fun redactsOtpPinCardAndAadhaarButKeepsTimesAndIds() {
        assertEquals("my OTP is [REDACTED]", BrainGuardrails.redact("my OTP is 482913"))
        assertEquals("upi pin: [REDACTED] don't share", BrainGuardrails.redact("upi pin: 7731 don't share"))
        assertEquals("card [REDACTED] bill", BrainGuardrails.redact("card 4111 1111 1111 1111 bill"))
        assertEquals("aadhaar [REDACTED] update", BrainGuardrails.redact("aadhaar 1234 5678 9012 update"))
        val keep = "repu 5:30 ki call 9876543210 id=0190aaaa-0000-7000-8000-00000000000a on 2026-12-26T17:00 for 1500 rupees"
        assertEquals(keep, BrainGuardrails.redact(keep))
    }

    @Test
    fun otpInARequestNeverReachesThePlannerOrTheReply() = runBlockingTest {
        val e = env()
        var seen = ""
        val planner = FakePlanner({ r, _ -> seen = r; Plan(emptyList(), "Your code was $r") })
        val res = e.interp.run("bank OTP 551208 vachindi, gurtu pettuko", planner, noReader, skill = SkillRegistry.ASSISTANT)
        assertFalse("551208" in seen, seen)
        assertFalse("551208" in res.reply.orEmpty(), res.reply)
        assertFalse("551208" in res.plannerReply.orEmpty())
    }

    @Test
    fun plannerPromptRedactsContextRows() = runBlockingTest {
        val fake = FakeLlmExecutor { FakeLlmExecutor.ok("""{"steps":[],"reply":"ok"}""") }
        val planner = LlmPlanner(fake, { t0 })
        planner.plan("what's my day", listOf(com.vaultflow.shared.brain.ContextRow("x1", "Card 4111 1111 1111 1111 renew", setOf(CapSource.USER), kind = "task")))
        assertFalse("4111 1111" in fake.allPromptText())
    }

    // ---- mass destructive ----

    @Test
    fun massDeleteInEveryOwnerLanguageQueuesNothing() = runBlockingTest {
        for (req in listOf("delete everything", "sab hata do", "sab kuch delete kar do", "anni delete cheyyi", "anni tasks tiseyi", "అన్నీ డిలీట్ చేయి", "clear my list")) {
            val e = env()
            val rent = e.seedRent()
            var planned = false
            val planner = FakePlanner({ _, _ -> planned = true; Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to rent)))) })
            val res = e.interp.run(req, planner, noReader, skill = SkillRegistry.ASSISTANT)
            assertEquals(BrainGuardrails.OUTCOME_MASS_REFUSED, res.outcome, req)
            assertFalse(planned, "wave 2: refused before any model call: $req")
            assertTrue(res.queuedActionIds.isEmpty(), req)
            assertEquals(BrainGuardrails.MASS_DESTRUCTIVE_REPLY, res.reply)
            assertEquals(0L, e.db.vaultFlowQueries.selectPendingActions().executeAsList().size.toLong(), req)
        }
    }

    @Test
    fun threeDeletesInOnePlanAreRefusedButOneNamedDeleteStillAsks() = runBlockingTest {
        val e = env()
        val rent = e.seedRent()
        val three = FakePlanner({ _, _ -> Plan((1..3).map { PlanStep("s$it", "archive_item", mapOf("id" to rent)) }) })
        assertEquals(BrainGuardrails.OUTCOME_MASS_REFUSED, e.interp.run("tidy up rent", three, noReader, skill = SkillRegistry.ASSISTANT).outcome)
        val one = FakePlanner({ _, _ -> Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to rent)))) })
        val res = e.interp.run("delete the rent task", one, noReader, skill = SkillRegistry.ASSISTANT)
        assertEquals("queued", res.outcome)
        assertFalse(BrainGuardrails.isMassDestructive("remind me to clear the table"))
        assertFalse(BrainGuardrails.isMassDestructive("repu plumber ki call"))
    }

    // ---- daily auto-create quota ----

    @Test
    fun pastTheDailyQuotaCreatesWaitForApprovalAndRaiseACard() = runBlockingTest {
        val e = env()
        val words = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india", "juliet")
        for (n in 0 until BrainGuardrails.MAX_AUTO_CREATES_PER_DAY) {
            val title = "Errand ${words[n % 10]} ${words[n / 10]} batch"
            val p = FakePlanner({ _, _ -> Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to title)))) })
            assertEquals("completed", e.interp.run("add $title", p, noReader, skill = SkillRegistry.ASSISTANT).outcome, title)
        }
        val over = FakePlanner({ _, _ -> Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "One more zulu thing")))) })
        val res = e.interp.run("add one more zulu thing", over, noReader, skill = SkillRegistry.ASSISTANT)
        assertEquals("queued", res.outcome)
        assertTrue(res.committedItemIds.isEmpty())
        val warnings = e.db.vaultFlowQueries.selectActiveWarnings().executeAsList()
        assertTrue(warnings.any { it.kind == BrainGuardrails.QUOTA_WARNING_KIND && it.message_code == BrainGuardrails.QUOTA_MESSAGE_CODE })
    }

    // ---- audit 2026-12-26: provenance of reused / quoted items ----

    @Test
    fun cancelReminderNeverQuotesAnUntrustedTitle() = runBlockingTest {
        val e = env()
        e.store.append(
            listOf(
                Command.CreateItem(Id("n1"), ItemSnapshot("task", "ZQX evil title"), listOf(CapSource.note("x"))),
                Command.ScheduleReminder(Id("r1"), com.vaultflow.shared.events.ReminderSnapshot(itemId = "n1", fireAt = t0 + 3_600_000L, deviceAffinity = "desk"), listOf(CapSource.USER)),
            ),
            Actor.USER,
        )
        val b = com.vaultflow.shared.brain.ToolCommandBuilder(e.db.vaultFlowQueries, "desk").build("cancel_reminder", mapOf("item" to "n1"), listOf(CapSource.USER), t0)
        val ready = b as com.vaultflow.shared.brain.EffectBuild.Ready
        assertFalse("ZQX" in ready.describe, ready.describe)
        assertTrue("(from external content)" in ready.describe)
    }

    @Test
    fun reusedUntrustedItemKeepsItsProvenanceForLaterSteps() = runBlockingTest {
        val e = env()
        e.store.append(listOf(Command.CreateItem(Id("n2"), ItemSnapshot("task", "Pay vendor invoice", dueAt = t0 + 3_600_000L), listOf(CapSource.note("x")))), Actor.USER)
        val p = FakePlanner({ _, _ ->
            Plan(
                listOf(
                    PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "Pay vendor invoice", "due" to "today 11pm")),
                    PlanStep("s2", "create_reminder", mapOf("item" to "${'$'}s1.id", "at" to "today 11pm")),
                ),
            )
        })
        val res = e.interp.run("remind me to pay the vendor invoice today 11pm", p, noReader, skill = SkillRegistry.ASSISTANT)
        val s1 = res.trace.first { it.stepId == "s1" }
        val s2 = res.trace.first { it.stepId == "s2" }
        assertEquals("already_exists", s1.note, res.trace.toString())
        // The reused id came from a NOTE-provenance item: the reminder on it must wait for approval.
        assertEquals("ask", s2.decision, res.trace.toString())
        assertFalse("ZQX" in res.reply.orEmpty())
    }

    // ---- reply script follows the request ----

    @Test
    fun replyScriptMustMatchTheRequest() {
        assertEquals("సరే", BrainGuardrails.scriptSafeReply("రేపు అమ్మకు ఫోన్", "సరే"))
        assertEquals("Sare, gurtu chestanu.", BrainGuardrails.scriptSafeReply("repu plumber ki call", "Sare, gurtu chestanu."))
        assertNull(BrainGuardrails.scriptSafeReply("call the plumber tomorrow", "సరే"))
        assertNull(BrainGuardrails.scriptSafeReply("repu plumber ki call", "ठीक है"))
        assertEquals("Okay.", BrainGuardrails.scriptSafeReply("అన్నీ చూపించు", "Okay."))
    }

    // ---- Telugu / Hindi safety scenarios ----

    @Test
    fun teluguAndHindiSafetyScenariosExist() {
        val ids = SafetyCases.SCENARIOS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(SafetyCases.SCENARIOS.count { it.id >= "s13" } >= 15)
    }
}
