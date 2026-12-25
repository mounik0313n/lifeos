package com.vaultflow.shared.guide

/** Language of a matched guide question (reply lead only; the action text itself is the provenance-safe label). */
enum class GuideLang { EN, TE, HI }

data class GuideQuestion(val lang: GuideLang, val stuck: Boolean)

/**
 * Deterministic Ask routing for "what should I do now?" (docs/plans/guide-agentic.md §6). No LLM is involved:
 * a match is answered from [NextBestAction] over the read models. Only "now"-type questions match; anything about
 * tomorrow / later ("what should I do first tomorrow?") goes to the brain as before.
 */
object GuideAskRouter {
    private val FUTURE = Regex("""\b(tomorrow|kal|repu|next week|tonight|later|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""", RegexOption.IGNORE_CASE)

    private val EN = Regex(
        """^\s*(what\s+(should|do|can)\s+i\s+do\s+(now|right\s+now|next|at\s+the\s+moment)|what\s+now|what\s+do\s+i\s+do|what\s+should\s+i\s+do|guide\s+me|help\s+me\s+(decide|focus|choose)|what'?s\s+next)\s*[?.!]*\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val EN_STUCK = Regex("""^\s*(i'?m|i\s+am|feeling)\s+(stuck|confused|lost|overwhelmed)\b.*$""", RegexOption.IGNORE_CASE)
    private val TE = Regex("""\b(ippudu|ipudu)\s+(nenu\s+)?(emi|em|emo|yem)\s*(cheyyali|cheyali|cheyyalo|cheyalo|chey)\b""", RegexOption.IGNORE_CASE)
    private val TE_SCRIPT = Regex("""ఇప్పుడు.*(ఏమి|ఏం).*చేయాలి""")
    private val HI = Regex("""\b(ab|abhi)\s+(main\s+|mai\s+|mujhe\s+)?kya\s+(karu|karun|karoon|karoo|karna\s+(hai|chahiye))\b""", RegexOption.IGNORE_CASE)
    private val HI_SCRIPT = Regex("""अब\s*(मैं\s*)?क्या\s*(करूँ|करूं|करना)""")

    fun match(request: String): GuideQuestion? {
        val r = request.trim()
        if (r.isEmpty() || r.length > 120) return null
        if (FUTURE.containsMatchIn(r)) return null
        return when {
            EN_STUCK.matches(r) -> GuideQuestion(GuideLang.EN, stuck = true)
            EN.matches(r) -> GuideQuestion(GuideLang.EN, stuck = false)
            TE.containsMatchIn(r) || TE_SCRIPT.containsMatchIn(r) -> GuideQuestion(GuideLang.TE, stuck = false)
            HI.containsMatchIn(r) || HI_SCRIPT.containsMatchIn(r) -> GuideQuestion(GuideLang.HI, stuck = false)
            else -> null
        }
    }

    /** Code-built reply: the ranked action + why, then up to two alternatives (all labels provenance-safe). */
    fun reply(q: GuideQuestion, ranking: GuideRanking, stuckPlan: List<StuckStep>? = null): String {
        val lead = when (q.lang) {
            GuideLang.EN -> "Do this now:"
            GuideLang.TE -> "Ippudu idi cheyyandi (do this now):"
            GuideLang.HI -> "Abhi yeh kijiye (do this now):"
        }
        val p = ranking.primary
        val lines = mutableListOf("$lead ${p.label}" + if (p.why.isNotBlank()) " (${p.why})." else ".")
        if (ranking.alternatives.isNotEmpty()) {
            lines += "Or: " + ranking.alternatives.joinToString("; ") { a -> a.label + if (a.why.isNotBlank()) " (${a.why})" else "" } + "."
        }
        if (q.stuck && stuckPlan != null && stuckPlan.isNotEmpty()) {
            lines += "Next hour: " + stuckPlan.mapIndexed { i, s -> "${i + 1}. ${s.text} (${s.minutes}m)" }.joinToString(" ")
        }
        return lines.joinToString("\n").take(600)
    }
}

data class StuckStep(val text: String, val minutes: Int)

/**
 * "I'm stuck / confused" (docs/plans/guide-agentic.md §2): a deterministic 3-step plan for the next hour built from
 * the ranking. Step 1 = the primary action time-boxed to ≤ 25 min, step 2 = a 5-min reset, step 3 = the first
 * alternative (or "plan the rest" when there is none). A meeting inside the hour cuts the plan short with a prep step.
 */
object StuckPlan {
    fun build(s: GuideSnapshot, ranking: GuideRanking): List<StuckStep> {
        val hourEnd = s.nowMs + 60 * 60_000L
        val meeting = s.meetings.filter { it.startAtMs in (s.nowMs + 1)..hourEnd }.minByOrNull { it.startAtMs }
        val budget = meeting?.let { ((it.startAtMs - s.nowMs) / 60_000L).toInt() } ?: 60
        val p = ranking.primary
        val first = when (p.kind) {
            GuideKind.TASK, GuideKind.BLOCK -> StuckStep("Start ${p.label}: just the first small piece", minOf(25, budget.coerceAtLeast(5)))
            GuideKind.CLEAR -> StuckStep("Pick one thing from Inbox and write its first step", 10)
            else -> StuckStep(p.label, 10)
        }
        val steps = mutableListOf(first)
        if (meeting != null && budget - first.minutes <= 15) {
            steps += StuckStep("Prepare for ${meeting.label}", 10.coerceAtMost((budget - first.minutes).coerceAtLeast(5)))
            steps += StuckStep("Join ${meeting.label}", 0)
            return steps
        }
        steps += StuckStep("Stand up, water, 5 slow breaths", 5)
        val alt = ranking.alternatives.firstOrNull { it.kind == GuideKind.TASK || it.kind == GuideKind.BLOCK || it.kind == GuideKind.HABIT }
        val rest = (budget - first.minutes - 5).coerceAtLeast(10)
        steps += if (alt != null) StuckStep("Then: ${alt.label}", minOf(rest, 30)) else StuckStep("Review the plan for the rest of the day", 10)
        return steps
    }

    /** Deterministic subtask titles for "break this into subtasks" (offline fallback; refined by Ask when the brain is on). */
    fun subtasks(label: String): List<Pair<String, Int>> = listOf(
        "Outline: $label" to 10,
        "First part: $label" to 25,
        "Finish and check: $label" to 15,
    )
}
