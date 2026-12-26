package com.vaultflow.shared

import com.vaultflow.shared.engines.AlignTask
import com.vaultflow.shared.engines.AlignTargets
import com.vaultflow.shared.engines.AlignmentClassifier
import com.vaultflow.shared.engines.AlignmentExample
import com.vaultflow.shared.engines.AlignmentFeatures
import com.vaultflow.shared.engines.AlignmentModel
import com.vaultflow.shared.engines.CurrentBlock
import com.vaultflow.shared.engines.DayAlignmentCalc
import com.vaultflow.shared.engines.DriftConfig
import com.vaultflow.shared.engines.DriftRule
import com.vaultflow.shared.engines.LaneKind
import com.vaultflow.shared.engines.MatchSource
import com.vaultflow.shared.engines.MatchStatus
import com.vaultflow.shared.engines.NowKind
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkLabel
import com.vaultflow.shared.engines.WorkLabelData
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure AlignmentModel / classifier / day maths on synthetic buckets and tasks (lane work-plan-sync). */
class WorkAlignmentModelTest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))
    private val bucket = 300_000L

    private val onboarding = AlignTask("t-onb", "Write onboarding copy", "p-beta", "Saathi beta", planned = true)
    private val syncBug = AlignTask("t-sync", "Fix sync retry bug", "p-core", "Core engine", planned = true)
    private val tasks = listOf(onboarding, syncBug)

    private fun act(at: Long, app: String, title: String?, repo: String? = null, secs: Int = 300, hash: String? = null) =
        WorkActivity(at, app, if (hash != null) null else title, hash, repo, null, secs)

    @Test
    fun similarityFallbackMatchesTitlesToTasks() {
        val m = AlignmentClassifier.classify(act(ist(26, 10), "code", "onboarding-screens.md - site - Visual Studio Code"), tasks, AlignmentModel.EMPTY, emptyList())
        assertEquals(MatchStatus.MATCHED, m.status)
        assertEquals("t-onb", m.itemId)
        assertEquals(MatchSource.SIMILAR, m.source)
        val sync = AlignmentClassifier.classify(act(ist(26, 10), "code", "SyncRetry.kt"), tasks, AlignmentModel.EMPTY, emptyList())
        assertEquals("t-sync", sync.itemId)
        val cats = AlignmentClassifier.classify(act(ist(26, 10), "brave", "Funny cats compilation"), tasks, AlignmentModel.EMPTY, emptyList())
        assertEquals(MatchStatus.UNRELATED, cats.status)
    }

    @Test
    fun learningFromLabelsImprovesMatches() {
        // Cold start: an assistant chat about "local setup" has no word in common with either task.
        val today = act(ist(26, 11), "claude", "Claude - Local setup and codebase review")
        assertEquals(MatchStatus.UNRELATED, AlignmentClassifier.classify(today, tasks, AlignmentModel.EMPTY, emptyList()).status)

        // Yesterday the owner said a similar chat was for the sync bug.
        val label = WorkLabelData("claude", null, "Claude - Codebase review of sync", null, ist(25, 15), ist(25, 15, 30), WorkLabelData.ITEM, "t-sync", "p-core")
        val model = AlignmentModel.train(
            listOf(AlignmentExample(AlignmentFeatures.ofLabel(label, ist(25, 16)), listOf(AlignTargets.item("t-sync"), AlignTargets.project("p-core")), 4.0)),
            labelCount = 1,
        )
        val learned = AlignmentClassifier.classify(today, tasks, model, emptyList())
        assertEquals(MatchStatus.MATCHED, learned.status)
        assertEquals("t-sync", learned.itemId)
        assertEquals(MatchSource.LEARNED, learned.source)
        assertTrue(learned.score > AlignmentClassifier.MATCH_MIN)

        // "Not work" labels teach the other side.
        val yt = WorkLabelData("brave", null, "Cricket highlights - YouTube", null, ist(25, 12), ist(25, 12, 20), WorkLabelData.NOT_WORK)
        val m2 = AlignmentModel.train(listOf(AlignmentExample(AlignmentFeatures.ofLabel(yt, ist(25, 13)), listOf(AlignTargets.NOT_WORK), 4.0)))
        val later = AlignmentClassifier.classify(act(ist(26, 12), "brave", "Match highlights - YouTube"), tasks, m2, emptyList())
        assertEquals(MatchStatus.NOT_WORK, later.status)
    }

    @Test
    fun doneBlockEvidenceTransfersThroughTheProject() {
        // Past done blocks of another task in project p-core ran in repo "engine".
        val other = AlignTask("t-old", "Refactor queue", "p-core", "Core engine")
        val ev = (0 until 6).map { i ->
            AlignmentExample(AlignmentFeatures.of(act(ist(24, 10, i * 5), "code", "Queue.kt", repo = "engine")), listOf(AlignTargets.item(other.id), AlignTargets.project("p-core")), 0.5)
        }
        val model = AlignmentModel.train(ev)
        val m = AlignmentClassifier.classify(act(ist(26, 10), "code", "Main.kt", repo = "engine"), tasks, model, emptyList())
        assertEquals(MatchStatus.MATCHED, m.status)
        assertEquals("t-sync", m.itemId, "same project → today's task of that project")
        assertEquals("p-core", m.projectId)
    }

    @Test
    fun exactLabelWinsAndClearUndoesIt() {
        val a = act(ist(26, 11), "claude", "Claude - chat")
        val l1 = WorkLabel("l1", ist(26, 12), WorkLabelData("claude", null, "Claude - chat", null, ist(26, 11), ist(26, 11, 5), WorkLabelData.ITEM, "t-onb", "p-beta"))
        val m = AlignmentClassifier.classify(a, tasks, AlignmentModel.EMPTY, listOf(l1))
        assertEquals("t-onb" to MatchSource.LABEL, m.itemId to m.source)
        val clear = WorkLabel("l2", ist(26, 13), l1.data.copy(target = WorkLabelData.CLEAR, itemId = null, projectId = null))
        assertEquals(MatchStatus.UNRELATED, AlignmentClassifier.classify(a, tasks, AlignmentModel.EMPTY, listOf(l1, clear)).status)
    }

    @Test
    fun privateAppsContributeNoTitleWords() {
        val f = AlignmentFeatures.of(act(ist(26, 9), "vfbank", null, hash = "ab".repeat(32)))
        assertTrue(f.keys.none { it.startsWith("tok:") })
        assertTrue(f.keys.any { it.startsWith("hash:") })
        assertTrue(AlignmentFeatures.tokens("Write onboarding copy").contains("onboard"))
        assertFalse(AlignmentFeatures.tokens("Google Chrome").isNotEmpty())
    }

    @Test
    fun dayMathAlignedShareWhereTimeWentAndNow() {
        val block = CurrentBlock("b1", "t-onb", "Write onboarding copy", ist(26, 10), ist(26, 11), "p-beta")
        val acts = listOf(
            act(ist(26, 10), "code", "onboarding.md - site"),
            act(ist(26, 10, 5), "code", "onboarding.md - site"),
            act(ist(26, 10, 10), "brave", "Cricket score"),
            act(ist(26, 10, 15), "brave", "Cricket score"),
            act(ist(26, 10, 20), "brave", "Cricket score"),
            act(ist(26, 10, 25), "code", "SyncRetry.kt"),
        )
        val now = ist(26, 10, 30)
        val d = DayAlignmentCalc.compute("2026-12-26", now, bucket, listOf(block), emptySet(), tasks, acts, AlignmentModel.EMPTY, emptyList())
        assertEquals(1800, d.plannedActiveSeconds)
        assertEquals(600, d.alignedSeconds)
        assertEquals(33, d.alignedPct)
        assertEquals(900, d.focusSeconds)
        assertEquals(900, d.offPlanSeconds)
        assertEquals("brave", d.topOffPlanApps.first().app)
        assertEquals(listOf("t-onb" to 600, "t-sync" to 300), d.perTask.map { it.itemId to it.seconds })
        assertEquals(3600, d.perTask.first().plannedSeconds)
        assertEquals(listOf(LaneKind.ON_PLAN, LaneKind.OFF_PLAN, LaneKind.OTHER_WORK), d.segments.map { it.kind })
        assertEquals(NowKind.DRIFTING, d.now.kind)
        assertEquals("brave", d.now.app)
        assertEquals(10, d.now.minutes)
        // Sessions are labelable rows, newest first; titles only for non-private apps.
        assertEquals(listOf("code", "brave", "code"), d.sessions.map { it.app })
        assertEquals("Write onboarding copy", d.sessions.last().matchedTitle)

        val inSync = DayAlignmentCalc.compute("2026-12-26", ist(26, 10, 10), bucket, listOf(block), emptySet(), tasks, acts.take(2), AlignmentModel.EMPTY, emptyList())
        assertEquals(NowKind.IN_SYNC, inSync.now.kind)
        assertEquals(100, inSync.alignedPct)
    }

    @Test
    fun learnedDriftKeyReplacesFixedListsButKeepsTheBudget() {
        val block = CurrentBlock("b1", "t-onb", "Write onboarding copy", ist(26, 10), ist(26, 11), null)
        val acts = (0 until 3).map { act(ist(26, 10, it * 5), "claude", "Claude - chat") }
        val classify = { a: WorkActivity ->
            val m = AlignmentClassifier.classify(a, tasks, AlignmentModel.EMPTY, emptyList(), context = block)
            if (m.isWork) null else a.app
        }
        val d = DriftRule.decide(ist(26, 10, 14), block, false, acts, emptySet(), 0, null, DriftConfig(), bucket, classify)
        assertTrue(d.shouldNudge, d.reason)
        assertEquals("claude", d.nudgeKey)
        // Fixed lists would never have flagged "claude", and a task block without a project still counts.
        val fixed = DriftRule.decide(ist(26, 10, 14), block, false, acts, emptySet(), 0, null, DriftConfig(), bucket)
        assertFalse(fixed.shouldNudge)
        val spent = DriftRule.decide(ist(26, 10, 14), block, false, acts, emptySet(), 3, null, DriftConfig(), bucket, classify)
        assertEquals(DriftRule.REASON_BUDGET, spent.reason)
        val muted = DriftRule.decide(ist(26, 10, 14), block, false, acts, setOf("claude"), 0, null, DriftConfig(), bucket, classify)
        assertFalse(muted.shouldNudge)
        assertNull(muted.nudgeKey)
    }
}
