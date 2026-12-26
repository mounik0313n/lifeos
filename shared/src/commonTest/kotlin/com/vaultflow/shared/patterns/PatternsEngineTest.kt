package com.vaultflow.shared.patterns

import com.vaultflow.shared.guide.GuideAction
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.GuidePatternHint
import com.vaultflow.shared.guide.NextBestAction
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure PatternsEngine on synthetic days: positive and null cases, minimum-sample gating, i18n rendering. */
class PatternsEngineTest {
    private val monday = LocalDate(2027, 1, 4)

    /** [n] consecutive days from Monday; [f] fills each day (index, weekday 1..7). */
    private fun days(n: Int, f: (Int, Int, DayFeatures) -> DayFeatures): List<DayFeatures> = (0 until n).map { i ->
        val d = monday.plus(DatePeriod(days = i))
        val wd = d.dayOfWeek.ordinal + 1
        f(i, wd, DayFeatures(day = d.toString(), weekday = wd, steps = 5000))
    }

    private fun ids(rows: List<DayFeatures>) = PatternsEngine.analyze(rows).findings.map { it.id }

    @Test
    fun workoutsSkippedOnHeavyMeetingDays() {
        val rows = days(21) { _, wd, d -> if (wd == 1 || wd == 3) d.copy(meetingMin = 240) else d.copy(meetingMin = 60, workoutMin = 30) }
        val f = PatternsEngine.analyze(rows).findings.first { it.id == "workout_meetings" }
        assertEquals(listOf("0", "6", "15", "15"), f.args)
        assertEquals(21, f.days)
        val a = assertIs<PatternActionSpec.Habit>(f.action)
        assertEquals(15, a.durationMin)
        assertTrue(f.effect >= PatternsEngine.STRONG)
    }

    @Test
    fun lateScreenTheNightBeforeShortensSleep() {
        val rows = days(21) { i, _, d -> d.copy(lateScreenMin = if (i % 3 == 0) 60 else 0) }.let { r ->
            r.mapIndexed { i, d -> d.copy(sleepMin = if (i > 0 && r[i - 1].lateScreenMin >= 30) 330 + i % 2 * 10 else 450 + i % 3 * 5) }
        }
        val f = PatternsEngine.analyze(rows).findings.first { it.id == "sleep_late_screen" }
        assertEquals("5h 36m", f.args[0], "mean of 4×340 and 3×330")
        assertTrue(f.args[1].startsWith("7h"))
        assertNotNull(f.action, "shorter sleep after late screens → wind-down suggestion")
    }

    @Test
    fun deepWorkPeakWindow() {
        val rows = days(21) { _, wd, d ->
            if (wd >= 6) d else d.copy(deepWorkMin = 175, focusByHour = mapOf(9 to 60, 10 to 60, 14 to 20, 16 to 20, 17 to 15))
        }
        val f = PatternsEngine.analyze(rows).findings.first { it.id == "deep_peak" }
        assertEquals(listOf("09:00", "11:00", "69"), f.args)
        val slot = assertIs<PatternActionSpec.Slot>(f.action)
        assertEquals(9 * 60, slot.draft.startMin)
        assertEquals(11 * 60, slot.draft.endMin)
    }

    @Test
    fun moodStepsSpendMedsCallsEmailSkillFoodAndWorkoutMood() {
        val rows = days(28) { i, wd, d ->
            val active = i % 2 == 0
            val late = i % 4 == 0
            d.copy(
                steps = if (active) 9000 else 3000, mood = if (active) 4.0 + i % 3 * 0.1 else 2.5 + i % 3 * 0.1,
                workoutMin = if (active) 30 else 0,
                lateScreenMin = if (late) 50 else 0, spendPaise = if (late) 90_000L + i * 100 else 20_000L + i * 100,
                dosesTaken = if (wd >= 6) 1 else 2, dosesMissed = if (wd >= 6) 1 else 0,
                callsCount = 3, callMin = if (wd <= 5 && i % 3 == 0) 60 else 10,
                emailsCount = if (wd <= 5 && i % 3 == 1) 40 else 5,
                deepWorkMin = if (wd > 5) 0 else if (i % 3 == 0 || i % 3 == 1) 60 + i else 200 + i,
                distractingScreenMin = if (i % 5 == 0) 150 else 30, skillMin = if (i % 5 == 0) 0 else 30,
            )
        }
        val found = ids(rows)
        for (id in listOf("mood_steps", "spend_late_nights", "meds_weekend", "calls_focus", "email_focus", "screen_skill", "workout_mood")) {
            assertTrue(id in found, "$id expected in $found")
        }
        val meds = PatternsEngine.analyze(rows).findings.first { it.id == "meds_weekend" }
        assertEquals(listOf("50", "0"), meds.args)
        assertNotNull(meds.action)
    }

    @Test
    fun nullCaseNoRelationGivesNoInsight() {
        // Everything varies, but independently of the grouping variables (each group holds the same mix).
        val rows = days(28) { i, wd, d ->
            d.copy(
                meetingMin = if (i % 2 == 0) 240 else 60, workoutMin = if (i % 4 < 2) 30 else 0,
                lateScreenMin = if (i % 2 == 0) 60 else 0, sleepMin = 400 + (i / 2 % 2) * 40,
                steps = if (i % 2 == 0) 9000 else 3000, mood = 3.0 + (i / 4 % 2),
                deepWorkMin = if (wd > 5) 0 else 120, callMin = if (i % 2 == 0) 60 else 0, callsCount = 2,
            )
        }
        assertEquals(emptyList(), ids(rows))
    }

    @Test
    fun flatDataGivesNoInsight() {
        val rows = days(28) { _, _, d -> d.copy(sleepMin = 420, workoutMin = 30, meetingMin = 60, mood = 3.0, deepWorkMin = 120) }
        assertEquals(emptyList(), ids(rows))
    }

    @Test
    fun minimumSampleGating() {
        val strong = { n: Int -> days(n) { _, wd, d -> if (wd == 1 || wd == 3) d.copy(meetingMin = 240) else d.copy(meetingMin = 60, workoutMin = 30) } }
        val r13 = PatternsEngine.analyze(strong(13))
        assertTrue(r13.learning, "13 days of data is still learning")
        assertEquals(13, r13.dataDays)
        assertTrue(r13.findings.isEmpty())
        assertFalse(PatternsEngine.analyze(strong(14)).learning)
    }

    @Test
    fun groupOfFourIsRejectedEvenWithHugeEffect() {
        // 14 days → only 4 Mon/Wed days (< 5 per group): no insight although the effect is maximal.
        val rows = days(14) { _, wd, d -> if (wd == 1 || wd == 3) d.copy(meetingMin = 240) else d.copy(meetingMin = 60, workoutMin = 30) }
        val r = PatternsEngine.analyze(rows)
        assertFalse(r.learning)
        assertFalse("workout_meetings" in r.findings.map { it.id })
        // 21 days → 6 heavy days: reported.
        val r21 = days(21) { _, wd, d -> if (wd == 1 || wd == 3) d.copy(meetingMin = 240) else d.copy(meetingMin = 60, workoutMin = 30) }
        assertTrue("workout_meetings" in ids(r21))
    }

    @Test
    fun emptyDaysDoNotCountTowardsTheMinimum() {
        val rows = days(28) { i, _, d -> if (i < 15) DayFeatures(d.day, d.weekday) else d }
        val r = PatternsEngine.analyze(rows)
        assertEquals(13, r.dataDays)
        assertTrue(r.learning)
    }

    @Test
    fun deterministicAndSortedByEffect() {
        val rows = days(28) { i, wd, d ->
            d.copy(meetingMin = if (wd == 1 || wd == 3) 240 else 60, workoutMin = if (wd == 1 || wd == 3) 0 else 30,
                steps = if (i % 2 == 0) 9000 else 3000, mood = if (i % 2 == 0) 3.6 + i % 3 * 0.3 else 3.0 + i % 3 * 0.3)
        }
        val a = PatternsEngine.analyze(rows)
        assertEquals(a, PatternsEngine.analyze(rows))
        assertEquals(a.findings.sortedByDescending { it.effect }.map { it.id }, a.findings.map { it.id })
    }

    @Test
    fun everyFindingRendersInAllThreeLanguages() {
        val rows = days(28) { i, wd, d ->
            d.copy(
                meetingMin = if (wd == 1 || wd == 3) 240 else 60, workoutMin = if (wd == 1 || wd == 3) 0 else 30,
                steps = if (i % 2 == 0) 9000 else 3000, mood = if (i % 2 == 0) 4.0 else 2.5,
                deepWorkMin = if (wd > 5) 0 else 175, focusByHour = if (wd > 5) emptyMap() else mapOf(9 to 60, 10 to 60, 14 to 20, 16 to 20, 17 to 15),
            )
        }
        val findings = PatternsEngine.analyze(rows).findings
        assertTrue(findings.size >= 3)
        for (lang in UiLang.entries) for (f in findings) {
            val ins = f.render(lang)
            assertFalse(ins.sentence.contains('{'), "unfilled placeholder in ${f.id}/$lang: ${ins.sentence}")
            assertTrue(ins.evidence.contains("28") || ins.evidence.contains("${f.days}"))
            ins.suggestedAction?.let { assertTrue(it.label.isNotBlank()) }
            if (lang != UiLang.EN) assertNotEquals(f.render(UiLang.EN).sentence, ins.sentence, "${f.id} not translated to $lang")
        }
        assertEquals("Based on 18 days", VfStrings.get(S.PAT_EVIDENCE, UiLang.EN, 18))
        assertEquals("Learning your patterns · 9 of 14 days", VfStrings.get(S.PAT_LEARNING, UiLang.EN, 9, 14))
    }

    @Test
    fun noSentenceGivesMedicalAdvice() {
        val banned = listOf("dose of", "mg", "should take", "stop taking", "diagnos", "treat")
        for (k in S.entries.filter { it.name.startsWith("PAT_") }) {
            for (w in banned) assertFalse(k.en.lowercase().contains(w), "$k reads like medical advice: ${k.en}")
        }
    }

    @Test
    fun guideWhyIsAppendedOnlyForMatchingKind() {
        val task = GuideAction("task:1", GuideKind.TASK, "Write report", "Due 17:00", 62)
        val hint = GuidePatternHint("deep_peak", setOf(GuideKind.TASK, GuideKind.BLOCK), "your focus usually peaks now")
        assertEquals("Due 17:00 · your focus usually peaks now", NextBestAction.withPatternWhy(task, hint).why)
        val med = task.copy(kind = GuideKind.MED, why = "Due 08:00")
        assertEquals("Due 08:00", NextBestAction.withPatternWhy(med, hint).why)
        assertEquals(task, NextBestAction.withPatternWhy(task, null))
    }

    @Test
    fun cohensDAndRatesBasics() {
        assertEquals(0.0, PatternsEngine.cohensD(listOf(1.0, 1.0), listOf(1.0, 1.0)))
        assertEquals(3.0, PatternsEngine.cohensD(listOf(1.0, 1.0), listOf(2.0, 2.0)))
        assertNull(PatternsEngine.means(listOf(1.0, 2.0, 3.0, 4.0), listOf(5.0, 6.0, 7.0, 8.0, 9.0), minDiff = 0.0), "group of 4")
        assertNull(PatternsEngine.rates(List(6) { true }, List(6) { true }, minDiff = 0.1))
        assertEquals("6h 05m", PatternsEngine.hm(365.0))
        assertEquals("45m", PatternsEngine.hm(45.0))
    }
}
