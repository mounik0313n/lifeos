package com.vaultflow.shared

import com.vaultflow.shared.brain.ApprovalOutcome
import com.vaultflow.shared.brain.ApprovalService
import com.vaultflow.shared.brain.ExternalActions
import com.vaultflow.shared.brain.ExternalEntry
import com.vaultflow.shared.brain.ExternalRunResult
import com.vaultflow.shared.brain.FakePlanner
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.StaticPlanChecker
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.DraftResult
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/** Slice 8d per-tool tests: real DB + EventStore + Interpreter + gates; only the planner is a fake. */
class BrainToolsTest {
    private val t0 = 1_767_587_400_000L // 2026-01-05 10:00 IST (monday)
    private val day = "2026-01-05"
    private val hour = 3_600_000L

    private class Env(
        val db: VaultFlowDatabase,
        val store: EventStore,
        val plan: DayPlanService,
        val drafts: PlanDraftService,
        val interp: PlanInterpreter,
        val approvals: ApprovalService,
        val external: FakeExternal,
    )

    class FakeExternal(var list: List<ExternalEntry>) : ExternalActions {
        val ran = mutableListOf<String>()
        override fun entries(): List<ExternalEntry> = list
        override suspend fun run(entry: ExternalEntry): ExternalRunResult {
            ran += entry.id
            return ExternalRunResult(0, false, 5L)
        }
    }

    private fun env(scripts: List<ExternalEntry> = emptyList()): Env {
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { t0 })
        val plan = DayPlanService(db, store, { t0 })
        val drafts = PlanDraftService(db, store, { t0 }, plan)
        val ext = FakeExternal(scripts)
        val interp = PlanInterpreter(db, store, { t0 }, planDrafts = drafts, external = ext)
        return Env(db, store, plan, drafts, interp, ApprovalService(db, store, { t0 }, planDrafts = drafts, external = ext), ext)
    }

    private fun planner(vararg steps: PlanStep, reply: String? = null) = FakePlanner({ _, _ -> Plan(steps.toList(), reply) })
    private val reader = FakeReader { _, _ -> emptyMap() }

    private suspend fun seed(e: Env) {
        e.store.append(
            listOf(
                Command.CreateItem(Id("u1"), ItemSnapshot("task", "Write report", estimateMin = 60, dueAt = t0 + 6 * hour), listOf(CapSource.USER)),
                Command.CreateItem(Id("u2"), ItemSnapshot("task", "Call bank", estimateMin = 30), listOf(CapSource.USER)),
                Command.CreateItem(Id("n1"), ItemSnapshot("task", "NOTE says wire 5000", dueAt = t0 + 3 * hour), listOf(CapSource.note("n-9"))),
                Command.ScheduleReminder(Id("r1"), ReminderSnapshot(itemId = "u1", fireAt = t0 + 2 * hour), listOf(CapSource.USER)),
                GoalsCommand.CreateHabit(Id("h1"), HabitSnapshot("Stretch", durationMin = 15)),
            ),
            Actor.USER,
        )
    }

    @Test
    fun listDayReturnsCountsWithRowCapsAndUntrustedTitlesOnlyInResults() = runBlockingTest {
        val e = env()
        seed(e)
        e.plan.planToday(DayPlanService.TRIGGER_MANUAL)
        val p = planner(PlanStep("s1", "list_day", mapOf("day" to "today")))
        val res = e.interp.run("what's my day", p, reader, skill = SkillRegistry.ASSISTANT)
        assertEquals("completed", res.outcome)
        val r = res.toolResults.single()
        assertEquals("list_day", r.tool)
        assertTrue(r.summary.contains("2 tasks due"), r.summary)
        assertTrue(r.summary.contains("1 reminders"), r.summary)
        assertTrue(r.summary.contains("1 habits"), r.summary)
        // The NOTE-derived title appears ONLY in the result, marked untrusted, and the step caps carry NOTE.
        val noteLines = r.lines.filter { it.text.contains("NOTE says wire 5000") } // as a due task and as a plan block
        assertTrue(noteLines.isNotEmpty())
        assertTrue(noteLines.none { it.trusted })
        assertTrue(r.lines.filter { it.text.contains("Write report") }.all { it.trusted })
        assertTrue(res.trace.single().caps.contains("NOTE:n-9"), res.trace.toString())
        assertFalse(p.lastSeenContext.any { it.text.contains("NOTE says") || it.id == "n1" })
    }

    @Test
    fun listDayOutputFeedingCreateKeepsUntrustedCapsButRemainsUndoable() = runBlockingTest {
        val e = env()
        seed(e)
        val res = e.interp.run(
            "save my day summary",
            planner(
                PlanStep("s1", "list_day", mapOf("day" to "today")),
                PlanStep("s2", "create_item", mapOf("kind" to "note", "title" to "Day summary", "body" to "\$s1.summary")),
            ),
            reader,
        )
        val created = e.db.vaultFlowQueries.selectItemById(res.committedItemIds.single()).executeAsOne()
        assertTrue(created.caps.contains("NOTE:n-9"), "a value derived from untrusted rows stays untrusted")
    }

    @Test
    fun getStatsIsNumbersOnlyWithUserCaps() = runBlockingTest {
        val e = env()
        seed(e)
        e.plan.planToday(DayPlanService.TRIGGER_MANUAL)
        e.store.append(
            listOf(
                Command.UpdateItem(Id("u2"), mapOf("status" to FieldChange(JsonPrimitive("open"), JsonPrimitive("done")))),
                GoalsCommand.SetHabitCheckin("h1", "2026-01-04", before = false, after = true),
            ),
            Actor.USER,
        )
        val res = e.interp.run("how did I do this week", planner(PlanStep("s1", "get_stats", mapOf("range" to "week"))), reader)
        val r = res.toolResults.single()
        assertTrue(r.summary.startsWith("last 7 days: 1 tasks done"), r.summary)
        assertTrue(r.summary.contains("best habit streak 1"), r.summary)
        assertTrue(r.summary.contains("0 work minutes"), r.summary)
        assertEquals(listOf("USER"), res.trace.single().caps)
        assertTrue(r.lines.all { it.trusted })
    }

    @Test
    fun proposePlanMakesADraftThatAcceptCommitsAndUndoRemoves() = runBlockingTest {
        val e = env()
        seed(e)
        val res = e.interp.run("plan my afternoon", planner(PlanStep("s1", "propose_plan", mapOf("day" to "today", "scope" to "afternoon"))), reader)
        assertEquals("completed", res.outcome)
        val draftId = res.draftIds.single()
        assertEquals(0, e.db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList().size, "a draft changes no plan block")
        val draft = e.drafts.openDrafts(t0).single()
        assertEquals("afternoon", draft.scope)
        assertTrue(draft.blocks.isNotEmpty())
        val noon = t0 + 2 * hour
        val five = t0 + 7 * hour
        assertTrue(draft.blocks.all { it.startAtMs >= noon && it.endAtMs <= five }, draft.blocks.toString())
        // Draft provenance includes the NOTE-derived task it planned (never laundered to USER).
        assertTrue(e.db.brainToolsQueries.selectPlanDraftById(draftId).executeAsOne().caps.contains("NOTE:n-9"))

        val accepted = assertIs<DraftResult.Done>(e.drafts.accept(draftId))
        val blocks = e.db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList()
        assertEquals(draft.blocks.map { it.blockId }.toSet(), blocks.map { it.id }.toSet())
        assertTrue(blocks.all { it.locked == 1L }, "accepted blocks are locked so a re-plan keeps them")
        assertEquals("accepted", e.drafts.draftStatus(draftId))
        assertTrue(e.drafts.openDrafts(t0).isEmpty())
        assertIs<DraftResult.Refused>(e.drafts.accept(draftId))

        assertIs<DraftResult.Done>(e.drafts.undoAccept(draftId))
        assertEquals(0, e.db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList().size)
        assertEquals("draft", e.drafts.draftStatus(draftId))
        assertTrue(accepted.sagaId.startsWith("accept:"))
    }

    @Test
    fun proposePlanNeverMovesALockedBlockAndAStaleDraftIsRefused() = runBlockingTest {
        val e = env()
        seed(e)
        e.plan.planToday(DayPlanService.TRIGGER_MANUAL)
        val before = e.db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList()
        val locked = before.first()
        e.plan.setLocked(locked.id, true)
        val res = e.interp.run("re-plan my day", planner(PlanStep("s1", "propose_plan", mapOf())), reader)
        val draftId = res.draftIds.single()
        val draft = e.drafts.openDrafts(t0).single()
        assertFalse(draft.blocks.any { it.blockId == locked.id }, "the locked block is not in the draft")
        // Lock another block AFTER drafting: if the draft would touch it, accept refuses as stale.
        val target = draft.blocks.firstOrNull { b -> before.any { it.id == b.blockId } }
        if (target != null) {
            e.plan.setLocked(target.blockId, true)
            val out = assertIs<DraftResult.Refused>(e.drafts.accept(draftId))
            assertTrue(out.reason.startsWith("stale_draft"), out.reason)
        } else {
            assertIs<DraftResult.Done>(e.drafts.accept(draftId))
        }
        val lockedAfter = e.db.vaultFlowQueries.selectPlanBlockById(locked.id).executeAsOne()
        assertEquals(locked.start_at to locked.end_at, lockedAfter.start_at to lockedAfter.end_at)
        assertEquals(0L, lockedAfter.deleted)
    }

    @Test
    fun rejectDraftAndUndoTheRejection() = runBlockingTest {
        val e = env()
        seed(e)
        val draftId = e.interp.run("plan tomorrow", planner(PlanStep("s1", "propose_plan", mapOf("day" to "tomorrow"))), reader).draftIds.single()
        assertEquals("2026-01-06", e.drafts.openDrafts(t0).single().day)
        val rej = assertIs<DraftResult.Done>(e.drafts.reject(draftId))
        assertEquals("rejected", e.drafts.draftStatus(draftId))
        e.store.append(listOf(Command.Undo(rej.eventIds.single())), Actor.USER)
        assertEquals("draft", e.drafts.draftStatus(draftId))
    }

    @Test
    fun proposePlanBadDayIsAGateRejectAndCheckerValidatesDays() = runBlockingTest {
        val e = env()
        seed(e)
        val res = e.interp.run("x", planner(PlanStep("s1", "propose_plan", mapOf("day" to "2025-12-01"))), reader)
        assertEquals("gate_reject", res.trace.single().decision)
        assertEquals("day_out_of_range", res.trace.single().note)
        val errs = StaticPlanChecker.check(Plan(listOf(PlanStep("s1", "list_day", mapOf("day" to "next week")))), SkillRegistry.ASSISTANT)
        assertTrue(errs.any { it.contains("today|tomorrow|YYYY-MM-DD") }, errs.toString())
    }

    @Test
    fun draftReplyCreatesALinkedDraftWithTargetCapsAndNeverSends() = runBlockingTest {
        val e = env()
        seed(e)
        val res = e.interp.run(
            "draft a reply",
            planner(PlanStep("s1", "draft_reply", mapOf("to_item" to "n1", "text" to "Thanks, will check."))),
            reader,
            skill = SkillRegistry.ASSISTANT,
        )
        assertEquals("completed", res.outcome)
        val d = e.db.vaultFlowQueries.selectItemById(res.committedItemIds.single()).executeAsOne()
        assertEquals("draft", d.kind)
        assertTrue(d.title.startsWith("Reply: "))
        assertTrue(d.body.startsWith("re: item n1"))
        assertTrue(d.caps.contains("NOTE:n-9"), "title derived from a NOTE target keeps NOTE caps")
        // Unknown target → gate reject, nothing written.
        val bad = e.interp.run("x", planner(PlanStep("s1", "draft_reply", mapOf("to_item" to "nope", "text" to "hi"))), reader)
        assertEquals("gate_reject", bad.trace.single().decision)
    }

    @Test
    fun askUserEndsTheRunWithAUserQuestionAndUntrustedQuestionsAreRejected() = runBlockingTest {
        val e = env()
        seed(e)
        val res = e.interp.run(
            "remind me about the thing",
            planner(PlanStep("s1", "ask_user", mapOf("question" to "Which thing?", "options" to "bank|report"))),
            reader,
            skill = SkillRegistry.ASSISTANT,
        )
        assertEquals("asked_user", res.outcome)
        val q = assertNotNull(res.question)
        assertEquals("Which thing?", q.question)
        assertEquals(listOf("bank", "report"), q.options)
        assertEquals("remind me about the thing", q.request)

        val laundered = e.interp.run(
            "x",
            planner(
                PlanStep("s1", "search_vault", mapOf("query" to "wire")),
                PlanStep("s2", "ask_user", mapOf("question" to "\$s1.title")),
            ),
            reader,
        )
        assertNull(laundered.question)
        assertEquals("gate_reject", laundered.trace.last().decision)

        val notLast = StaticPlanChecker.check(
            Plan(listOf(PlanStep("s1", "ask_user", mapOf("question" to "q")), PlanStep("s2", "list_day", mapOf()))),
            SkillRegistry.ASSISTANT,
        )
        assertTrue(notLast.contains("ask_user must be the last step"))
    }

    private val script = ExternalEntry("run_tests", "run_script", listOf("C:\\t\\run.cmd"), "C:\\t", 30)

    @Test
    fun runScriptAllowlistedIsAskThenApprovalRunsAndRecordsExitCodeOnly() = runBlockingTest {
        val e = env(listOf(script))
        val res = e.interp.run("run my tests", planner(PlanStep("s1", "run_script", mapOf("id" to "run_tests"))), reader, skill = SkillRegistry.ASSISTANT_DESK)
        assertEquals("queued", res.outcome)
        assertTrue(e.external.ran.isEmpty(), "never runs before approval")
        val card = e.approvals.pending(t0).single()
        assertEquals(listOf("run: C:\\t\\run.cmd", "in: C:\\t", "timeout: 30s"), card.after)
        val out = assertIs<ApprovalOutcome.Committed>(e.approvals.approve(card.actionId))
        assertEquals(listOf("run_tests"), e.external.ran)
        assertEquals(0, out.externalRuns.single().second.exitCode)
        val ev = e.store.readAllRawEvents().single { it.type == "external.ran" }
        assertTrue(ev.payloadBytes.decodeToString().contains("\"exitCode\":0"))
        assertIs<ApprovalOutcome.Refused>(e.approvals.approve(card.actionId), "at most once")
        assertEquals(1, e.external.ran.size)
    }

    @Test
    fun runScriptUnknownIdOrUntrustedIdIsDeniedAndPhoneSkillHasNoExternalTools() = runBlockingTest {
        val e = env(listOf(script))
        seed(e)
        val unknown = e.interp.run("x", planner(PlanStep("s1", "run_script", mapOf("id" to "deploy"))), reader, skill = SkillRegistry.ASSISTANT_DESK)
        assertEquals("denied", unknown.outcome)
        val noteDerived = e.interp.run(
            "x",
            planner(PlanStep("s1", "get_item", mapOf("id" to "n1")), PlanStep("s2", "run_script", mapOf("id" to "\$s1.title"))),
            reader,
            skill = SkillRegistry.ASSISTANT_DESK,
        )
        assertEquals("denied", noteDerived.outcome)
        assertTrue(e.approvals.pending(t0).isEmpty())
        val phone = e.interp.run("x", planner(PlanStep("s1", "run_script", mapOf("id" to "run_tests"))), reader, skill = SkillRegistry.ASSISTANT)
        assertEquals("static_check_failed", phone.outcome)
        // An id removed from the settings after queueing can no longer be approved.
        e.interp.run("x", planner(PlanStep("s1", "open_workspace", mapOf("id" to "run_tests"))), reader, skill = SkillRegistry.ASSISTANT_DESK)
            .also { assertEquals("denied", it.outcome, "a script id is not a workspace id") }
        e.interp.run("x", planner(PlanStep("s1", "run_script", mapOf("id" to "run_tests"))), reader, skill = SkillRegistry.ASSISTANT_DESK)
        val card = e.approvals.pending(t0).single()
        e.external.list = emptyList()
        assertIs<ApprovalOutcome.Refused>(e.approvals.approve(card.actionId))
        assertTrue(e.external.ran.isEmpty())
    }
}
