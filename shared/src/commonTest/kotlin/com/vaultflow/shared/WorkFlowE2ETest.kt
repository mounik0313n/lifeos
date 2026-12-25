package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.DriftRule
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.RepoHead
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.engines.WorkTimelineService
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Scripted OS boundary: returns the queued samples in order, then null (no window). */
private class FakeProbe : ForegroundWindowProbe {
    val queue = ArrayDeque<ForegroundSample?>()
    override fun sample(): ForegroundSample? = queue.removeFirstOrNull()
}

/**
 * Slice 6 end to end through the REAL path, faking only the OS probe and the clock:
 * fake foreground samples → WorkSensorRunner → WorkSensor → EventStore.append (`signal.recorded`)
 * → Projector → `signals` → WorkTimelineService (timeline + planned vs actual) and
 * DriftNudgeEngine (decision + `local_nudges` budget, quiet hours, mutes).
 */
class WorkFlowE2ETest {
    private fun ist(h: Int, m: Int = 0, s: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m, s))
    private val secretTitle = "Synthetic Private Statement 4242"

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val runner: WorkSensorRunner, val probe: FakeProbe, val sensor: WorkSensor, val drift: DriftNudgeEngine, val clock: LongArray)

    private suspend fun env(start: Long, settings: DeskSettings = DeskSettings(privateApps = listOf("vfbank"))): Env {
        val clock = longArrayOf(start)
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { clock[0] })
        // A project task with a plan block 10:00–11:30, all through events.
        store.append(
            listOf(
                Command.CreateItem(Id("task-1"), ItemSnapshot(kind = "task", title = "Ship sensor", projectId = "proj-vf", estimateMin = 90)),
                Command.ProposePlan(
                    day = "2026-12-25",
                    trigger = "manual",
                    blocks = listOf(PlanBlockSnapshot("plan:2026-12-25:task-1", "2026-12-25", ist(10), ist(11, 30), "task-1", "task", "Ship sensor")),
                    supersededBlockIds = emptyList(),
                    notToday = emptyList(),
                ),
            ),
            Actor.USER,
        )
        val sensor = WorkSensor(store, DeskSettingsCodec.sensorConfig(settings))
        val drift = DriftNudgeEngine(db) { clock[0] }
        val probe = FakeProbe()
        val runner = WorkSensorRunner(
            probe = probe,
            sensor = sensor,
            drift = drift,
            clockNowMs = { clock[0] },
            repos = { listOf(RepoHead("vaultdemo", "main")) },
            driftConfig = { DeskSettingsCodec.driftConfig(settings) },
        )
        return Env(db, store, runner, probe, sensor, drift, clock)
    }

    /** Runs [n] ticks of 30 s with the same sample; returns all decisions. */
    private suspend fun Env.ticks(n: Int, sample: ForegroundSample?) = (0 until n).map {
        probe.queue.addLast(sample)
        val r = runner.tick()
        clock[0] += 30_000
        r
    }

    @Test
    fun samplesBecomeSignalsTimelineAndOneBudgetedNudge() = runBlockingTest {
        val e = env(ist(10, 0))
        // 10:00–10:10 IDE in the repo, 10:10–10:12 private app, 10:12–10:25 YouTube in Chrome.
        val ide = e.ticks(20, ForegroundSample("Code.exe", "Main.kt - vaultdemo - Visual Studio Code", 1_000))
        val priv = e.ticks(4, ForegroundSample("vfbank.exe", secretTitle, 0))
        val yt = e.ticks(26, ForegroundSample("chrome.exe", "Cats - YouTube - Google Chrome", 0))
        assertTrue((ide + priv).none { it.nudge != null })
        val nudges = yt.mapIndexedNotNull { i, r -> r.nudge?.let { i to it } }
        assertEquals(1, nudges.size, "exactly one nudge (later ticks only count time after it)")
        val (idx, n) = nudges.single()
        assertEquals("youtube", n.nudgeKey)
        assertTrue(n.distractionSeconds >= 600)
        assertEquals(19, idx, "nudge on the 20th YouTube sample (20 × 30 s = 10 min)")
        assertEquals(1L, e.db.workQueries.countNudgesForDay("2026-12-25").executeAsOne())

        // Signals read model: one row per (bucket, app, title, repo); repo matched from the title.
        val rows = e.db.workQueries.selectAllSignals().executeAsList()
        val data = rows.map { EventCodec.json.decodeFromString(WorkActivityData.serializer(), it.data_) }
        assertTrue(data.filter { it.app == "code" }.all { it.repo == "vaultdemo" && it.branch == "main" })
        assertEquals(600, data.filter { it.app == "code" }.sumOf { it.seconds })
        val bank = data.filter { it.app == "vfbank" }
        assertTrue(bank.isNotEmpty() && bank.all { it.title == null && it.titleHash?.length == 64 && it.repo == null })
        // The private title must not exist anywhere in the immutable event log.
        assertFalse(e.store.readAllRawEvents().any { it.payloadBytes.decodeToString().contains(secretTitle) })

        // Timeline (projected signals + live open bucket) and planned vs actual.
        val view = WorkTimelineService(e.db) { e.clock[0] }
            .today(DeskSettingsCodec.driftConfig(DeskSettings()), e.sensor.config.bucketMs, e.sensor.openActivities())
        assertEquals("2026-12-25", view.day)
        val code = view.spans.single { it.app == "code" }
        assertEquals(ist(10) to ist(10, 10), code.startMs to code.endMs)
        assertEquals(600, code.seconds)
        assertTrue(view.spans.single { it.app == "vfbank" }.titleLabels.single().startsWith("#"))
        assertEquals(780, view.spans.filter { it.app == "chrome" }.sumOf { it.distractionSeconds })
        val pva = view.plannedVsActual.single()
        assertEquals("Ship sensor", pva.plannedTitle)
        assertEquals("proj-vf", pva.plannedProjectId)
        assertEquals(780, pva.distractionSeconds)
        assertEquals(1500, pva.activeSeconds)

        // Rebuild from the log: signals identical, local budget untouched.
        val before = e.db.workQueries.selectAllSignals().executeAsList()
        e.store.rebuildProjections()
        assertEquals(before, e.db.workQueries.selectAllSignals().executeAsList())
        assertEquals(1L, e.db.workQueries.countNudgesForDay("2026-12-25").executeAsOne())
    }

    @Test
    fun budgetCapsAtThreeAndMuteStopsSuggestions() = runBlockingTest {
        val e = env(ist(10, 0))
        val yt = ForegroundSample("msedge.exe", "Clip - YouTube - Edge", 0)
        val all = e.ticks(170, yt) // 85 minutes of YouTube inside the block
        val nudges = all.mapNotNull { it.nudge }
        assertEquals(3, nudges.size, "≤ 3 nudges per day")
        assertEquals(DriftRule.REASON_BUDGET, all.last().decision.reason)

        val f = env(ist(10, 0))
        f.drift.mute("YouTube")
        val muted = f.ticks(40, yt)
        assertTrue(muted.none { it.nudge != null })
        assertEquals(setOf("youtube"), f.drift.mutedKeys())
        f.drift.unmute("youtube")
        val after = f.ticks(1, yt)
        assertNotNull(after.single().nudge, "unmuted → the trailing 15 min count again")
    }

    @Test
    fun quietHoursAndIdleAndNoWindowNeverNudge() = runBlockingTest {
        val e = env(ist(10, 0))
        // Idle (> 2 min since last input) YouTube is not activity at all.
        val idle = e.ticks(30, ForegroundSample("chrome.exe", "YouTube", 600_000))
        assertTrue(idle.none { it.nudge != null })
        // No foreground window: stale bucket still gets closed; nothing invented.
        e.ticks(12, null)
        assertTrue(e.db.workQueries.selectAllSignals().executeAsList().isEmpty())

        // Same scenario inside a late block during quiet hours (23:00 IST).
        val q = env(ist(23, 0))
        q.store.append(
            listOf(
                Command.ProposePlan(
                    "2026-12-25", "manual",
                    listOf(PlanBlockSnapshot("plan:2026-12-25:task-1", "2026-12-25", ist(23), ist(23, 50), "task-1", "task", "Ship sensor")),
                    emptyList(), emptyList(),
                ),
            ),
            Actor.USER,
        )
        val late = q.ticks(30, ForegroundSample("chrome.exe", "YouTube", 0))
        assertTrue(late.none { it.nudge != null })
        assertEquals(DriftRule.REASON_QUIET, late.last().decision.reason)
    }
}
