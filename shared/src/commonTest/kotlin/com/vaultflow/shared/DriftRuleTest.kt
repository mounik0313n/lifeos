package com.vaultflow.shared

import com.vaultflow.shared.engines.CurrentBlock
import com.vaultflow.shared.engines.DistractionClassifier
import com.vaultflow.shared.engines.DriftConfig
import com.vaultflow.shared.engines.DriftRule
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkTimeline
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure drift rule (budget, quiet hours, project gate, mutes, window) and timeline math. */
class DriftRuleTest {
    private val bucket = 300_000L
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))
    private val cfg = DriftConfig()
    private fun block(start: Long, end: Long, project: String? = "proj-1") = CurrentBlock("b1", "it1", "Write report", start, end, project)
    private fun act(at: Long, app: String, title: String?, secs: Int, hash: String? = null, repo: String? = null) =
        WorkActivity(at, app, title, hash, repo, null, secs)

    /** 12 minutes of YouTube in Chrome ending at [end]. */
    private fun youtube(end: Long) = listOf(
        act(end - 15 * 60_000L, "chrome", "Funny video - YouTube - Google Chrome", 120),
        act(end - 10 * 60_000L, "chrome", "Funny video - YouTube - Google Chrome", 300),
        act(end - 5 * 60_000L, "chrome", "Another - YouTube", 300),
    )

    private fun decide(
        now: Long,
        b: CurrentBlock? = block(ist(10), ist(11)),
        focus: Boolean = false,
        acts: List<WorkActivity> = youtube(ist(10, 20)),
        muted: Set<String> = emptySet(),
        used: Int = 0,
        last: Long? = null,
        c: DriftConfig = cfg,
    ) = DriftRule.decide(now, b, focus, acts, muted, used, last, c, bucket)

    @Test fun nudgesAfterTenMinutesOfDistractionDuringProjectBlock() {
        val d = decide(ist(10, 20))
        assertTrue(d.shouldNudge, d.reason)
        assertEquals("youtube", d.nudgeKey)
        assertEquals(720, d.distractionSeconds)
    }

    @Test fun belowThresholdDoesNotNudge() {
        val d = decide(ist(10, 20), acts = youtube(ist(10, 20)).drop(1).take(1))
        assertFalse(d.shouldNudge)
        assertEquals(DriftRule.REASON_BELOW, d.reason)
    }

    @Test fun noBlockOrNoProjectDoesNotNudgeUnlessFocusIsOn() {
        assertEquals(DriftRule.REASON_NO_BLOCK, decide(ist(10, 20), b = null).reason)
        assertEquals(DriftRule.REASON_NO_PROJECT, decide(ist(10, 20), b = block(ist(10), ist(11), project = null)).reason)
        assertTrue(decide(ist(10, 20), b = block(ist(10), ist(11), project = null), focus = true).shouldNudge)
    }

    @Test fun budgetOfThreePerDayIsEnforced() {
        assertTrue(decide(ist(10, 20), used = 2).shouldNudge)
        val d = decide(ist(10, 20), used = 3)
        assertFalse(d.shouldNudge)
        assertEquals(DriftRule.REASON_BUDGET, d.reason)
    }

    @Test fun quietHoursWrapMidnightInIst() {
        assertTrue(DriftRule.isQuietHours(ist(22, 30), cfg))
        assertTrue(DriftRule.isQuietHours(ist(23, 59), cfg))
        assertTrue(DriftRule.isQuietHours(ist(0, 0), cfg))
        assertTrue(DriftRule.isQuietHours(ist(6, 29), cfg))
        assertFalse(DriftRule.isQuietHours(ist(6, 30), cfg))
        assertFalse(DriftRule.isQuietHours(ist(22, 29), cfg))
        assertTrue(DriftRule.isQuietHours(ist(13, 0), cfg.copy(quietStartMin = 12 * 60, quietEndMin = 14 * 60)), "non-wrapping range")
        val late = decide(ist(23, 20), b = block(ist(23), ist(23, 50)), acts = youtube(ist(23, 20)))
        assertEquals(DriftRule.REASON_QUIET, late.reason)
    }

    @Test fun mutedKeyIsIgnoredAndOtherKeysStillCount() {
        assertFalse(decide(ist(10, 20), muted = setOf("youtube")).shouldNudge)
        val reddit = youtube(ist(10, 20)).map { it.copy(title = "r/kotlin - Reddit - Firefox", app = "firefox") }
        assertEquals("reddit", decide(ist(10, 20), acts = reddit, muted = setOf("youtube")).nudgeKey)
    }

    @Test fun windowNeverReachesBeforeBlockStartOrLastNudge() {
        // Block started 10:10 → only ~10 min of the 12 count; exactly at threshold → nudge.
        assertTrue(decide(ist(10, 20), b = block(ist(10, 10), ist(11))).shouldNudge)
        // Block started 10:12 → 8 min → no nudge.
        assertFalse(decide(ist(10, 20), b = block(ist(10, 12), ist(11))).shouldNudge)
        // Last nudge at 10:15 → only 5 min since → no nudge (natural cooldown).
        assertFalse(decide(ist(10, 20), last = ist(10, 15)).shouldNudge)
    }

    @Test fun classifierMatchesAppNamesAndBrowserTitlesOnly() {
        val c = cfg.copy(distractionKeys = setOf("youtube", "steam"))
        assertEquals("steam", DistractionClassifier.match(act(0, "steam.exe", "Library", 30), c))
        assertEquals("youtube", DistractionClassifier.match(act(0, "msedge", "YouTube", 30), c))
        assertNull(DistractionClassifier.match(act(0, "code", "youtube-dl notes", 30), c), "non-browser titles never match")
        assertNull(DistractionClassifier.match(act(0, "chrome", null, 30, hash = "ab"), c), "hashed titles cannot match")
    }

    @Test fun timelineMergesConsecutiveBucketsPerAppAndRepo() {
        val t = ist(9)
        val acts = listOf(
            act(t, "idea64", "lifeos - A.kt", 200, repo = "lifeos"),
            act(t, "idea64", "lifeos - B.kt", 100, repo = "lifeos"),
            act(t + bucket, "idea64", "lifeos - A.kt", 300, repo = "lifeos"),
            act(t + bucket, "chrome", "YouTube", 60),
            act(t + 3 * bucket, "idea64", "lifeos - A.kt", 300, repo = "lifeos"), // gap → new span
            act(t + 3 * bucket, "keepass", null, 30, hash = "0123456789abcdef"),
        )
        val spans = WorkTimeline.spans(acts, bucket, cfg)
        assertEquals(4, spans.size)
        val first = spans.first { it.app == "idea64" }
        assertEquals(t to t + 2 * bucket, first.startMs to first.endMs)
        assertEquals(600, first.seconds)
        assertEquals(listOf("lifeos - A.kt", "lifeos - B.kt"), first.titleLabels)
        assertEquals(60, spans.single { it.app == "chrome" }.distractionSeconds)
        val priv = spans.single { it.app == "keepass" }
        assertTrue(priv.hasPrivateTitles)
        assertEquals(listOf("#01234567"), priv.titleLabels)
    }

    @Test fun plannedVsActualAttributesBucketsToBlocks() {
        val b1 = CurrentBlock("b1", "i1", "Write report", ist(9), ist(9, 30), "proj")
        val b2 = CurrentBlock("b2", "i2", "Review", ist(9, 30), ist(10), null)
        val b3 = CurrentBlock("b3", "i3", "Later", ist(12), ist(12, 30), null)
        val acts = (0 until 6).map { act(ist(9) + it * bucket, "idea64", "lifeos", 300, repo = "lifeos") } +
            (0 until 6).map { act(ist(9, 30) + it * bucket, "chrome", "YouTube", 300) }
        val pva = WorkTimeline.plannedVsActual(listOf(b3, b2, b1), acts, bucket, cfg)
        assertEquals(listOf("b1", "b2", "b3"), pva.map { it.blockId })
        assertEquals("worked: lifeos (idea64)", pva[0].verdict)
        assertEquals(1800, pva[0].activeSeconds)
        assertEquals("mostly distraction", pva[1].verdict)
        assertEquals("no activity recorded", pva[2].verdict)
    }
}
