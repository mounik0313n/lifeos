package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.MatchSource
import com.vaultflow.shared.engines.MatchStatus
import com.vaultflow.shared.engines.NowKind
import com.vaultflow.shared.engines.RepoHead
import com.vaultflow.shared.engines.WorkAlignmentService
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class ScriptProbe : ForegroundWindowProbe {
    val queue = ArrayDeque<ForegroundSample?>()
    override fun sample(): ForegroundSample? = queue.removeFirstOrNull()
}

/**
 * Work-plan-sync end to end, faking only the OS probe and the clock:
 * samples → WorkSensorRunner → EventStore (`work.activity`) → Projector → signals → WorkAlignmentService
 * (learned model) → DayAlignment (the Work screen's state) and the budgeted drift nudge; the owner's label
 * intent → `work.label` event (USER) → projector → model → DayAlignment.
 */
class WorkAlignmentE2ETest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val runner: WorkSensorRunner, val probe: ScriptProbe, val align: WorkAlignmentService, val clock: LongArray)

    private suspend fun env(start: Long): Env {
        val clock = longArrayOf(start)
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { clock[0] })
        store.append(
            listOf(
                Command.CreateItem(Id("task-onb"), ItemSnapshot(kind = "task", title = "Write onboarding copy", estimateMin = 60)),
                Command.CreateItem(Id("task-sync"), ItemSnapshot(kind = "task", title = "Fix sync retry bug", projectId = "proj-core", estimateMin = 60)),
            ),
            Actor.USER,
        )
        val settings = DeskSettings()
        val sensor = WorkSensor(store, DeskSettingsCodec.sensorConfig(settings))
        val align = WorkAlignmentService(db, store, { clock[0] }, cacheMs = 0)
        val drift = DriftNudgeEngine(db, { clock[0] }, classifier = align)
        val probe = ScriptProbe()
        val runner = WorkSensorRunner(probe, sensor, drift, { clock[0] }, repos = { listOf(RepoHead("vaultdemo", "main")) }, driftConfig = { DeskSettingsCodec.driftConfig(settings) })
        return Env(db, store, runner, probe, align, clock)
    }

    private suspend fun Env.plan(day: String, blockId: String, item: String, title: String, from: Long, to: Long) = store.append(
        listOf(Command.ProposePlan(day, "manual", listOf(PlanBlockSnapshot(blockId, day, from, to, item, "task", title)), emptyList(), emptyList())),
        Actor.USER,
    )

    private suspend fun Env.ticks(n: Int, sample: ForegroundSample) = (0 until n).map {
        probe.queue.addLast(sample)
        val r = runner.tick()
        clock[0] += 30_000
        r
    }

    @Test
    fun learnedDriftThenOwnerLabelBringsTheDayInSync() = runBlockingTest {
        val e = env(ist(26, 10))
        e.plan("2026-12-26", "plan:2026-12-26:onb", "task-onb", "Write onboarding copy", ist(26, 10), ist(26, 11))
        val code = e.ticks(20, ForegroundSample("Code.exe", "onboarding.md - site - Visual Studio Code", 0)) // 10:00–10:10
        val chat = e.ticks(22, ForegroundSample("claude.exe", "Claude - Local setup and codebase review", 0)) // 10:10–10:21
        assertTrue(code.none { it.nudge != null })
        val nudge = chat.mapNotNull { it.nudge }.single()
        assertEquals("claude", nudge.nudgeKey, "learned off-plan app, not a fixed site list")
        assertEquals("Write onboarding copy", nudge.block?.title)
        assertEquals(1L, e.db.workQueries.countNudgesForDay("2026-12-26").executeAsOne(), "the nudge budget still counts it")

        val before = e.align.today(nowMs = e.clock[0])
        assertEquals(NowKind.DRIFTING, before.now.kind)
        assertEquals("claude", before.now.app)
        val chatSession = before.sessions.first { it.app == "claude" }
        assertEquals(MatchStatus.UNRELATED, chatSession.match.status)
        assertEquals("Write onboarding copy", before.sessions.first { it.app == "code" }.matchedTitle)
        assertTrue(before.alignedPct!! < 60)

        // Owner: "This was for Write onboarding copy" → one USER `work.label` event.
        e.align.label(chatSession, "task-onb")
        val raw = e.store.readAllRawEvents().last()
        assertEquals(SignalRecordedPayload.TYPE_NAME, raw.type)
        assertEquals("user", raw.actor)
        assertTrue(raw.payloadBytes.decodeToString().contains(WorkAlignmentService.KIND_WORK_LABEL))

        val after = e.align.today(nowMs = e.clock[0])
        val labeled = after.sessions.first { it.app == "claude" && it.startMs == chatSession.startMs }
        assertEquals(MatchSource.LABEL, labeled.match.source)
        assertEquals("Write onboarding copy", labeled.matchedTitle)
        assertTrue(labeled.labeled)
        assertEquals(100, after.alignedPct)
        assertEquals(NowKind.IN_SYNC, after.now.kind)
        assertEquals(1, after.labelCount)

        // Learned: a NEW chat with a different title later in the block now matches without a label.
        e.ticks(10, ForegroundSample("claude.exe", "Claude - Codebase questions", 0))
        val later = e.align.today(nowMs = e.clock[0])
        val newChat = later.sessions.first { it.app == "claude" && it.title!!.contains("questions") }
        assertEquals(MatchStatus.MATCHED, newChat.match.status)
        assertEquals("task-onb", newChat.match.itemId)
        assertEquals(MatchSource.LEARNED, newChat.match.source)

        // Clear the answer → back to the model's own guess; rebuild from the log gives the same day.
        e.align.label(labeled, null)
        val cleared = e.align.today(nowMs = e.clock[0]).sessions.first { it.startMs == chatSession.startMs && it.app == "claude" }
        assertTrue(!cleared.labeled)
        val snapshot = e.align.today(nowMs = e.clock[0])
        e.store.rebuildProjections()
        e.align.invalidate()
        assertEquals(snapshot, e.align.today(nowMs = e.clock[0]))
    }

    @Test
    fun blocksMarkedDoneTeachTheRepoToTheTask() = runBlockingTest {
        val e = env(ist(25, 10))
        // Day 1: block for the sync bug, work in repo vaultdemo with titles that never mention the task.
        e.plan("2026-12-25", "plan:2026-12-25:sync", "task-sync", "Fix sync retry bug", ist(25, 10), ist(25, 11))
        e.ticks(40, ForegroundSample("Code.exe", "Pipe.kt - vaultdemo - Visual Studio Code", 0))
        e.runner.flush()
        e.clock[0] = ist(26, 14)
        e.plan("2026-12-26", "plan:2026-12-26:sync", "task-sync", "Fix sync retry bug", ist(26, 14), ist(26, 15))
        e.ticks(12, ForegroundSample("Code.exe", "Transport.kt - vaultdemo - Visual Studio Code", 0))
        e.runner.flush()
        val cold = e.align.today(nowMs = e.clock[0]).sessions.first { it.app == "code" }
        assertEquals(MatchStatus.UNRELATED, cold.match.status, "nothing learned yet")

        // The owner marks yesterday's block done → its buckets become evidence for the task (and its project).
        e.store.append(
            listOf(GoalsCommand.UpdateBlockProgress("plan:2026-12-25:sync", mapOf("status" to FieldChange(JsonPrimitive("planned"), JsonPrimitive("done"))))),
            Actor.USER,
        )
        e.align.invalidate()
        val warm = e.align.today(nowMs = e.clock[0])
        val s = warm.sessions.first { it.app == "code" }
        assertEquals(MatchStatus.MATCHED, s.match.status)
        assertEquals("task-sync", s.match.itemId)
        assertEquals(MatchSource.LEARNED, s.match.source)
        assertTrue(warm.learnedExamples > 0)
        assertNotNull(warm.alignedPct)
        // Other lanes read it through the DayAlignmentSource contract.
        assertEquals(warm.alignedPct, e.align.forDay("2026-12-26").alignedPct)
    }
}
