package com.vaultflow.shared.guide

import kotlin.math.roundToInt

data class WorkLifePart(val name: String, val score: Int, val weight: Int, val detail: String)

/** Daily work-life score 0..100 (null when no part has data). [missing] = parts without data (excluded, weights renormalised). */
data class WorkLifeScoreView(val day: String, val score: Int?, val parts: List<WorkLifePart>, val missing: List<String>) {
    val headline: String get() = score?.let { "Work-life $it/100" } ?: "Work-life: not enough data yet"
}

/**
 * Pure work-life score (docs/plans/guide-agentic.md §5). Parts and weights:
 * work vs target (prorated by how much of the day has passed) 25 · after-hours minutes 20 · breaks (longest run) 15 ·
 * sleep vs target 15 · movement (steps vs prorated target) 15 · screen time vs prorated target 10.
 */
object WorkLifeScore {
    fun compute(day: String, w: GuideWellbeing, settings: GuideSettings, dayFraction: Double): WorkLifeScoreView {
        val f = dayFraction.coerceIn(0.05, 1.0)
        val parts = mutableListOf<WorkLifePart>()
        val missing = mutableListOf<String>()
        fun add(name: String, weight: Int, value: Int?, detail: String) {
            if (value == null) missing += name else parts += WorkLifePart(name, value.coerceIn(0, 100), weight, detail)
        }
        add("work", 25, w.workMin?.let { m ->
            val expected = settings.workTargetMin * f
            val ratio = if (expected <= 0) 1.0 else m / expected
            when {
                ratio < 0.75 -> (100 * ratio / 0.75).roundToInt()
                ratio <= 1.15 -> 100
                else -> (100 - (ratio - 1.15) * 200).roundToInt()
            }
        }, "${GuideText.dur((w.workMin ?: 0).toLong())} of ${GuideText.dur(settings.workTargetMin.toLong())}")
        add("after_hours", 20, w.afterHoursWorkMin?.let { 100 - it * 100 / 120 }, "${GuideText.dur((w.afterHoursWorkMin ?: 0).toLong())} after hours")
        add("breaks", 15, w.longestRunMin?.let { run ->
            when {
                run <= settings.breakEveryMin -> 100
                else -> 100 - (run - settings.breakEveryMin) * 100 / settings.breakEveryMin
            }
        }, "longest stretch ${GuideText.dur((w.longestRunMin ?: 0).toLong())}")
        add("sleep", 15, w.sleepMin?.let { s ->
            when {
                s > settings.sleepTargetMin + 120 -> 80
                else -> (100.0 * s / settings.sleepTargetMin).roundToInt()
            }
        }, "slept ${GuideText.dur(w.sleepMin ?: 0)}")
        add("movement", 15, w.steps?.let { (100.0 * it / (settings.stepsTarget * f)).roundToInt() }, "${w.steps ?: 0} steps")
        add("screen", 10, w.screenMin?.let { m ->
            val allowed = settings.screenTargetMin * f
            if (m <= allowed) 100 else (100 - (m - allowed) * 100 / settings.screenTargetMin).roundToInt()
        }, "screen ${GuideText.dur(w.screenMin ?: 0)}")
        val total = parts.sumOf { it.weight }
        val score = if (total == 0) null else (parts.sumOf { it.score * it.weight }.toDouble() / total).roundToInt()
        return WorkLifeScoreView(day, score, parts, missing)
    }
}
