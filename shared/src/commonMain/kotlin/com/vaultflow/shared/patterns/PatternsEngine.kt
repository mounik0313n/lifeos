package com.vaultflow.shared.patterns

import com.vaultflow.shared.engines.SlotTemplateDraft
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.round
import kotlin.math.sqrt

/** What accepting an insight's suggestion creates (EXISTING commands only: habit or ideal-week slot, both Undoable). */
sealed interface PatternActionSpec {
    val label: S

    /** `habit.created` via GoalsCommand.CreateHabit. [title] is localised at accept time. */
    data class Habit(override val label: S, val title: S, val schedule: String, val durationMin: Int) : PatternActionSpec

    /** `slot.template.added` via LifeService.addSlotTemplate. */
    data class Slot(override val label: S, val draft: SlotTemplateDraft) : PatternActionSpec
}

/**
 * One test that passed the gates. [args] are language-neutral (digits, "6h 10m", "₹450"); the sentence template is
 * [sentence] in the VfStrings table. [effect] = |Cohen's d| (means) or |Cohen's h| (rates) or the peak lift − 1.
 */
data class PatternFinding(
    val id: String,
    val sentence: S,
    val args: List<String>,
    val days: Int,
    val effect: Double,
    val action: PatternActionSpec? = null,
)

data class PatternReport(val dataDays: Int, val findings: List<PatternFinding>) {
    val learning: Boolean get() = dataDays < PatternsEngine.MIN_DAYS
}

/** A rendered insight (what the UI and the Guide show). */
data class Insight(
    val id: String,
    val sentence: String,
    /** "Based on 18 days". */
    val evidence: String,
    val strength: Double,
    val strong: Boolean,
    val suggestedAction: InsightAction?,
)

data class InsightAction(val label: String, val spec: PatternActionSpec)

fun PatternFinding.render(lang: UiLang): Insight = Insight(
    id = id,
    sentence = VfStrings.get(sentence, lang, *args.toTypedArray()),
    evidence = VfStrings.get(S.PAT_EVIDENCE, lang, days),
    strength = effect,
    strong = effect >= PatternsEngine.STRONG,
    suggestedAction = action?.let { InsightAction(VfStrings.get(it.label, lang), it) },
)

/**
 * PERSONAL PATTERNS (owner decision 2026-12-26; research doc §4). Pure and deterministic: same rows → same report.
 * No LLM, nothing leaves the device. A fixed set of two-group tests over [DayFeatures]; a test reports only when
 * - the window has ≥ [MIN_DAYS] days with any data, and each group has ≥ [MIN_GROUP] days,
 * - the effect size is at least medium ([MIN_EFFECT]: Cohen's d for means, Cohen's h for rates), and
 * - the raw difference clears a practical floor (e.g. 20 min of sleep, ₹200).
 * No significance test: with 14–28 days this is a habit mirror, not science, and the copy says so.
 * Sentences are neutral observations ("you slept X vs Y"); a suggestion is attached only when the direction makes
 * it sensible. Never medical advice.
 */
object PatternsEngine {
    const val MIN_DAYS = 14
    const val MIN_GROUP = 5
    const val MIN_EFFECT = 0.5
    const val STRONG = 0.8
    const val WINDOW_DAYS = 28

    val TEST_IDS = listOf(
        "workout_meetings", "sleep_late_screen", "deep_peak", "spend_late_nights", "meds_weekend", "mood_steps",
        "calls_focus", "sleep_focus", "late_meal_sleep", "email_focus", "screen_skill", "workout_mood",
    )

    fun analyze(rows: List<DayFeatures>): PatternReport {
        val data = rows.filter { it.hasData }
        if (data.size < MIN_DAYS) return PatternReport(data.size, emptyList())
        val found = listOfNotNull(
            workoutMeetings(data), sleepLateScreen(rows), deepPeak(data), spendLateNights(data), medsWeekend(data),
            moodSteps(data), callsFocus(data), sleepFocus(data), lateMealSleep(rows), emailFocus(data), screenSkill(data),
            workoutMood(data),
        )
        return PatternReport(data.size, found.sortedWith(compareByDescending<PatternFinding> { it.effect }.thenBy { it.id }))
    }

    // ---------------------------------------------------------------- the tests

    private fun workoutMeetings(data: List<DayFeatures>): PatternFinding? {
        val planned = data.filter { it.workoutPlanned }
        val pool = if (planned.size >= MIN_DAYS) planned else data
        val (a, b) = pool.partition { it.meetingMin > 180 }
        val r = rates(a.map { it.workoutMin > 0 }, b.map { it.workoutMin > 0 }, minDiff = 0.25) ?: return null
        val action = if (r.rateA < r.rateB) PatternActionSpec.Habit(S.PAT_ACT_SHORT_WORKOUT, S.PAT_H_SHORT_WORKOUT, "daily", 15) else null
        return PatternFinding("workout_meetings", S.PAT_WORKOUT_MEETINGS, listOf("${r.hitsA}", "${r.nA}", "${r.hitsB}", "${r.nB}"), r.nA + r.nB, r.h, action)
    }

    /** Sleep on day i (the night ending that morning) after late screen time on day i − 1. */
    private fun sleepLateScreen(rows: List<DayFeatures>): PatternFinding? {
        val pairs = rows.zipWithNext().filter { (p, d) -> d.sleepMin != null && p.hasData }
        val g = means(pairs.filter { it.first.lateScreenMin >= 30 }.map { it.second.sleepMin!!.toDouble() },
            pairs.filter { it.first.lateScreenMin < 30 }.map { it.second.sleepMin!!.toDouble() }, minDiff = 20.0) ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_WIND_DOWN, S.PAT_H_WIND_DOWN, "daily", 10) else null
        return PatternFinding("sleep_late_screen", S.PAT_SLEEP_LATE_SCREEN, listOf(hm(g.meanA), hm(g.meanB)), g.n, g.d, action)
    }

    /** Best 2-hour window of Desk focus (WorkSensor timeline). */
    private fun deepPeak(data: List<DayFeatures>): PatternFinding? {
        val days = data.filter { it.focusByHour.values.sum() >= 30 }
        if (days.size < MIN_GROUP * 2) return null
        val perHour = IntArray(24)
        days.forEach { d -> d.focusByHour.forEach { (h, m) -> if (h in 0..23) perHour[h] += m } }
        val total = perHour.sum()
        val active = perHour.count { it > 0 }
        if (total < 300 || active < 4) return null
        val best = (6..21).maxWithOrNull(compareBy<Int> { perHour[it] + perHour[it + 1] }.thenByDescending { it }) ?: return null
        val share = (perHour[best] + perHour[best + 1]).toDouble() / total
        val lift = share / (2.0 / active)
        if (share < 0.35 || lift < 1.5) return null
        val from = hh(best)
        val to = hh(best + 2)
        val action = PatternActionSpec.Slot(S.PAT_ACT_PROTECT_PEAK, SlotTemplateDraft("work", "Deep work", listOf("MO", "TU", "WE", "TH", "FR"), best * 60, (best + 2) * 60))
        return PatternFinding("deep_peak", S.PAT_DEEP_PEAK, listOf(from, to, "${round(share * 100).toInt()}"), days.size, lift - 1.0, action)
    }

    private fun spendLateNights(data: List<DayFeatures>): PatternFinding? {
        if (data.count { it.spendPaise > 0 } < MIN_GROUP) return null
        val g = means(data.filter { it.lateScreenMin >= 30 }.map { it.spendPaise / 100.0 }, data.filter { it.lateScreenMin < 30 }.map { it.spendPaise / 100.0 }, minDiff = 200.0)
            ?: return null
        return PatternFinding("spend_late_nights", S.PAT_SPEND_LATE, listOf(rupees(g.meanA), rupees(g.meanB)), g.n, g.d)
    }

    private fun medsWeekend(data: List<DayFeatures>): PatternFinding? {
        val dosed = data.filter { it.dosesTaken + it.dosesMissed > 0 }
        fun rate(d: DayFeatures) = d.dosesMissed.toDouble() / (d.dosesTaken + d.dosesMissed)
        val g = means(dosed.filter { it.weekday >= 6 }.map(::rate), dosed.filter { it.weekday <= 5 }.map(::rate), minDiff = 0.2) ?: return null
        val action = if (g.meanA > g.meanB) PatternActionSpec.Habit(S.PAT_ACT_WEEKEND_DOSE, S.PAT_H_WEEKEND_DOSE, "sat,sun", 5) else null
        return PatternFinding("meds_weekend", S.PAT_MEDS_WEEKEND, listOf(pct(g.meanA), pct(g.meanB)), g.n, g.d, action)
    }

    private fun moodSteps(data: List<DayFeatures>): PatternFinding? {
        val rows = data.filter { it.mood != null && it.steps != null }
        val g = means(rows.filter { it.steps!! >= 7000 }.map { it.mood!! }, rows.filter { it.steps!! < 7000 }.map { it.mood!! }, minDiff = 0.5) ?: return null
        val action = if (g.meanA > g.meanB) PatternActionSpec.Habit(S.PAT_ACT_WALK, S.PAT_H_WALK, "daily", 10) else null
        return PatternFinding("mood_steps", S.PAT_MOOD_STEPS, listOf(one(g.meanA), one(g.meanB)), g.n, g.d, action)
    }

    /** Weekdays only: weekends have fewer calls AND less work, which would fake a link. */
    private fun callsFocus(data: List<DayFeatures>): PatternFinding? {
        val wd = data.filter { it.weekday <= 5 }
        if (wd.none { it.callsCount > 0 }) return null
        val g = means(wd.filter { it.callMin >= 45 }.map { it.deepWorkMin.toDouble() }, wd.filter { it.callMin < 45 }.map { it.deepWorkMin.toDouble() }, minDiff = 30.0) ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_BATCH_CALLS, S.PAT_H_BATCH_CALLS, "weekdays", 15) else null
        return PatternFinding("calls_focus", S.PAT_CALLS_FOCUS, listOf(hm(g.meanA), hm(g.meanB)), g.n, g.d, action)
    }

    private fun sleepFocus(data: List<DayFeatures>): PatternFinding? {
        val wd = data.filter { it.weekday <= 5 && it.sleepMin != null }
        val g = means(wd.filter { it.sleepMin!! < 360 }.map { it.deepWorkMin.toDouble() }, wd.filter { it.sleepMin!! >= 360 }.map { it.deepWorkMin.toDouble() }, minDiff = 30.0) ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_LIGHTS_OUT, S.PAT_H_LIGHTS_OUT, "daily", 5) else null
        return PatternFinding("sleep_focus", S.PAT_SLEEP_FOCUS, listOf(hm(g.meanA), hm(g.meanB)), g.n, g.d, action)
    }

    private fun lateMealSleep(rows: List<DayFeatures>): PatternFinding? {
        val pairs = rows.zipWithNext().filter { (p, d) -> p.foodItems > 0 && d.sleepMin != null }
        val g = means(pairs.filter { it.first.lateMeals > 0 }.map { it.second.sleepMin!!.toDouble() }, pairs.filter { it.first.lateMeals == 0 }.map { it.second.sleepMin!!.toDouble() }, minDiff = 20.0)
            ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_EARLY_DINNER, S.PAT_H_EARLY_DINNER, "daily", 5) else null
        return PatternFinding("late_meal_sleep", S.PAT_LATE_MEAL_SLEEP, listOf(hm(g.meanA), hm(g.meanB)), g.n, g.d, action)
    }

    private fun emailFocus(data: List<DayFeatures>): PatternFinding? {
        val wd = data.filter { it.weekday <= 5 }
        if (wd.none { it.emailsCount > 0 }) return null
        val g = means(wd.filter { it.emailsCount >= EMAIL_BUSY }.map { it.deepWorkMin.toDouble() }, wd.filter { it.emailsCount < EMAIL_BUSY }.map { it.deepWorkMin.toDouble() }, minDiff = 30.0)
            ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_MAIL_TWICE, S.PAT_H_MAIL_TWICE, "weekdays", 10) else null
        return PatternFinding("email_focus", S.PAT_EMAIL_FOCUS, listOf("$EMAIL_BUSY", hm(g.meanA), hm(g.meanB)), g.n, g.d, action)
    }

    private fun screenSkill(data: List<DayFeatures>): PatternFinding? {
        if (data.none { it.skillMin > 0 }) return null
        val g = means(data.filter { it.distractingScreenMin >= 120 }.map { it.skillMin.toDouble() }, data.filter { it.distractingScreenMin < 120 }.map { it.skillMin.toDouble() }, minDiff = 10.0)
            ?: return null
        val action = if (g.meanA < g.meanB) PatternActionSpec.Habit(S.PAT_ACT_PRACTICE_FIRST, S.PAT_H_PRACTICE_FIRST, "daily", 20) else null
        return PatternFinding("screen_skill", S.PAT_SCREEN_SKILL, listOf("${round(g.meanA).toInt()}", "${round(g.meanB).toInt()}"), g.n, g.d, action)
    }

    private fun workoutMood(data: List<DayFeatures>): PatternFinding? {
        val rows = data.filter { it.mood != null }
        val g = means(rows.filter { it.workoutMin > 0 }.map { it.mood!! }, rows.filter { it.workoutMin == 0 }.map { it.mood!! }, minDiff = 0.5) ?: return null
        return PatternFinding("workout_mood", S.PAT_WORKOUT_MOOD, listOf(one(g.meanA), one(g.meanB)), g.n, g.d)
    }

    // ---------------------------------------------------------------- statistics

    data class MeanGroups(val meanA: Double, val meanB: Double, val n: Int, val d: Double)

    data class RateGroups(val hitsA: Int, val nA: Int, val hitsB: Int, val nB: Int, val h: Double) {
        val rateA: Double get() = hitsA.toDouble() / nA
        val rateB: Double get() = hitsB.toDouble() / nB
    }

    /** Two-group means with the sample gate, |Cohen's d| ≥ [MIN_EFFECT] and |meanA − meanB| ≥ [minDiff]; else null. */
    fun means(a: List<Double>, b: List<Double>, minDiff: Double): MeanGroups? {
        if (a.size < MIN_GROUP || b.size < MIN_GROUP) return null
        val ma = a.average()
        val mb = b.average()
        if (abs(ma - mb) < minDiff) return null
        val d = cohensD(a, b)
        if (d < MIN_EFFECT) return null
        return MeanGroups(ma, mb, a.size + b.size, d)
    }

    /** |d| with the pooled sample SD; identical constant groups that differ count as a large effect (capped at 3). */
    fun cohensD(a: List<Double>, b: List<Double>): Double {
        val ma = a.average()
        val mb = b.average()
        val va = a.sumOf { (it - ma) * (it - ma) } / (a.size - 1)
        val vb = b.sumOf { (it - mb) * (it - mb) } / (b.size - 1)
        val pooled = sqrt(((a.size - 1) * va + (b.size - 1) * vb) / (a.size + b.size - 2))
        if (pooled == 0.0) return if (ma == mb) 0.0 else 3.0
        return minOf(abs(ma - mb) / pooled, 3.0)
    }

    fun rates(a: List<Boolean>, b: List<Boolean>, minDiff: Double): RateGroups? {
        if (a.size < MIN_GROUP || b.size < MIN_GROUP) return null
        val r = RateGroups(a.count { it }, a.size, b.count { it }, b.size, 0.0)
        if (abs(r.rateA - r.rateB) < minDiff) return null
        val h = abs(2 * asin(sqrt(r.rateA)) - 2 * asin(sqrt(r.rateB)))
        if (h < MIN_EFFECT) return null
        return r.copy(h = h)
    }

    // ---------------------------------------------------------------- formatting (language-neutral)

    fun hm(min: Double): String {
        val m = round(min).toInt().coerceAtLeast(0)
        return if (m >= 60) "${m / 60}h ${(m % 60).toString().padStart(2, '0')}m" else "${m}m"
    }

    private fun hh(h: Int) = "${(h % 24).toString().padStart(2, '0')}:00"
    private fun pct(r: Double) = "${round(r * 100).toInt()}"
    private fun one(x: Double) = (round(x * 10) / 10).toString()
    private fun rupees(x: Double) = "₹${round(x).toLong()}"

    private const val EMAIL_BUSY = 25
}
