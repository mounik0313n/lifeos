package com.vaultflow.shared.skills

import com.vaultflow.shared.events.SkillPlanBlock
import com.vaultflow.shared.events.SkillTargetEntry
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.plus
import kotlin.math.roundToInt

/** Practice evidence for one skill (numbers + owner-configured names only). */
data class SkillEvidence(
    val loggedMinutes: Int = 0,
    val workMinutes: Int = 0,
    val habitMinutes: Int = 0,
    /** Done tasks naming the skill (estimate or 30 min each; skill-map-dynamic). */
    val taskMinutes: Int = 0,
    val minutes28d: Int = 0,
    val repos: List<String> = emptyList(),
    val goals: List<String> = emptyList(),
    val habitCheckins: Int = 0,
    val lastPracticeAt: Long? = null,
) {
    val totalMinutes: Int get() = loggedMinutes + workMinutes + habitMinutes + taskMinutes
}

data class SkillGap(
    val skill: String,
    val skillId: String?,
    val current: Int,
    val target: Int,
    val gap: Int,
    val evidenceLevel: Int,
    val minutes28d: Int,
    val stale: Boolean,
    val priority: Double,
)

data class SkillProgressWeek(val weekStart: String, val minutes: Int)

/** One "next step" (structured so the UI can say it in the owner's language; [SkillEngine.stepText] = English). */
data class SkillStep(val kind: Kind, val skill: String = "", val a: Int = 0) {
    enum class Kind { REVIEW_DRAFT, PRACTICE, PRACTICE_STALE, ADD_TARGET_SKILL, ADD_SUGGESTED, SET_TARGET, PLAN_WEEK, FIRST_SKILL, ALL_MET }
}

/**
 * Deterministic skill-map engine (owner decision 2026-12-26): gap analysis against the owner's target profile,
 * a weekly practice-plan DRAFT, progress over time and the "next 3 actions". No LLM, no I/O: every number here is
 * computed from the fold + evidence, so the Skills screen and the tests agree exactly.
 */
object SkillEngine {
    const val STALE_DAYS = 14
    const val BLOCK_MIN = 45
    const val MAX_BLOCKS = 14
    const val MAX_PLAN_SKILLS = 4
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** Evidence → suggested level: <1 h 0 · <10 h 1 · <50 h 2 · <150 h 3 · <400 h 4 · else 5. */
    fun evidenceLevel(totalMinutes: Int): Int = when {
        totalMinutes < 60 -> 0
        totalMinutes < 600 -> 1
        totalMinutes < 3_000 -> 2
        totalMinutes < 9_000 -> 3
        totalMinutes < 24_000 -> 4
        else -> 5
    }

    fun key(name: String): String = name.trim().lowercase()

    /**
     * Gap per target entry: `gap = max(0, target − current)`, `current` = max(the owner's own rating, the level the
     * evidence shows) (skill-map-dynamic; a target skill not in the map yet uses evidence keyed `key:<name>`). `priority = gap × (1.5 when no practice for [STALE_DAYS] days, else 1)`; sorted by
     * priority, then target, then name.
     */
    fun gaps(state: SkillState, evidence: Map<String, SkillEvidence>, nowMs: Long): List<SkillGap> {
        val target = state.target ?: return emptyList()
        val byName = state.skills.associateBy { key(it.name) }
        return target.targets.map { t ->
            val row = byName[key(t.skill)]
            val ev = row?.let { evidence[it.id] } ?: evidence[EVIDENCE_KEY_PREFIX + key(t.skill)] ?: SkillEvidence()
            val current = maxOf(row?.level ?: 0, evidenceLevel(ev.totalMinutes))
            val tgt = t.level.coerceIn(0, SkillFold.MAX_LEVEL)
            val gap = (tgt - current).coerceAtLeast(0)
            val stale = ev.lastPracticeAt == null || nowMs - ev.lastPracticeAt > STALE_DAYS * DAY_MS
            SkillGap(
                skill = row?.name ?: t.skill,
                skillId = row?.id,
                current = current,
                target = tgt,
                gap = gap,
                evidenceLevel = evidenceLevel(ev.totalMinutes),
                minutes28d = ev.minutes28d,
                stale = stale,
                priority = gap * (if (stale && gap > 0) 1.5 else 1.0),
            )
        }.sortedWith(compareByDescending<SkillGap> { it.priority }.thenByDescending { it.target }.thenBy { key(it.skill) })
    }

    /** Readiness for the target profile: Σ min(current, target) / Σ target, in percent (no targets → 0). */
    fun readinessPct(gaps: List<SkillGap>): Int {
        val total = gaps.sumOf { it.target }
        if (total == 0) return 0
        return ((gaps.sumOf { minOf(it.current, it.target) } * 100.0) / total).roundToInt()
    }

    /** Readiness at [atMs] using each skill's level history (progress over time). */
    fun readinessAt(state: SkillState, atMs: Long): Int {
        val target = state.target ?: return 0
        val byName = state.skills.associateBy { key(it.name) }
        val total = target.targets.sumOf { it.level.coerceIn(0, SkillFold.MAX_LEVEL) }
        if (total == 0) return 0
        val have = target.targets.sumOf { t ->
            val lvl = byName[key(t.skill)]?.levelHistory?.lastOrNull { it.first <= atMs }?.second ?: 0
            minOf(lvl, t.level.coerceIn(0, SkillFold.MAX_LEVEL))
        }
        return ((have * 100.0) / total).roundToInt()
    }

    /** Concrete practice step for the level the owner is moving up from. */
    fun actionFor(skill: String, current: Int): String = when (current) {
        0, 1 -> "learn the basics of $skill (one course module or tutorial, take notes)"
        2 -> "build a small feature that uses $skill"
        3 -> "go deeper on $skill (an advanced topic or the source), write a short summary"
        else -> "teach or review $skill (explain it in a note or review a real change)"
    }

    /**
     * Weekly learning plan DRAFT: `weeklyMinutes / 45` blocks (1..14) over the 7 days starting tomorrow (IST),
     * split over the top [MAX_PLAN_SKILLS] open gaps in proportion to priority (largest remainder, top gap ≥ 1).
     * Weekdays start at 19:00, weekends at 10:00; a second block on the same day starts 60 min later. Never commits.
     */
    fun proposeWeek(gaps: List<SkillGap>, weeklyMinutes: Int, nowMs: Long): Pair<String, List<SkillPlanBlock>> {
        val tomorrow = IstTime.toLocalDateTime(nowMs).date.plus(DatePeriod(days = 1))
        val open = gaps.filter { it.gap > 0 }.take(MAX_PLAN_SKILLS)
        if (open.isEmpty()) return tomorrow.toString() to emptyList()
        val n = (weeklyMinutes / BLOCK_MIN).coerceIn(1, MAX_BLOCKS)
        val weightSum = open.sumOf { it.priority }
        val exact = open.map { it.priority / weightSum * n }
        val alloc = exact.map { it.toInt() }.toMutableList()
        var left = n - alloc.sum()
        val order = exact.indices.sortedWith(compareByDescending<Int> { exact[it] - alloc[it] }.thenBy { it })
        var i = 0
        while (left > 0) {
            alloc[order[i % order.size]]++
            left--
            i++
        }
        if (alloc[0] == 0) {
            val donor = alloc.indices.last { alloc[it] > 0 }
            alloc[donor]--
            alloc[0]++
        }
        // Interleave skills: round-robin so the same skill is not stacked on one day.
        val queue = mutableListOf<SkillGap>()
        val remaining = alloc.toMutableList()
        while (remaining.any { it > 0 }) {
            for (k in open.indices) if (remaining[k] > 0) {
                queue += open[k]
                remaining[k]--
            }
        }
        val perDay = IntArray(7)
        val blocks = queue.mapIndexed { idx, g ->
            val d = idx % 7
            val day = tomorrow.plus(DatePeriod(days = d))
            val weekend = day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY
            val start = (if (weekend) 10 * 60 else 19 * 60) + perDay[d] * 60
            perDay[d]++
            SkillPlanBlock(skill = g.skill, day = day.toString(), startMin = start, minutes = BLOCK_MIN, action = actionFor(g.skill, g.current))
        }.sortedWith(compareBy<SkillPlanBlock> { it.day }.thenBy { it.startMin })
        return tomorrow.toString() to blocks
    }

    /** Practice minutes per IST week (Monday start) for the last [weeks] weeks, oldest first. */
    fun weeklyProgress(practice: List<PracticeRow>, nowMs: Long, weeks: Int = 8): List<SkillProgressWeek> {
        val today = IstTime.toLocalDateTime(nowMs).date
        val thisMonday = today.plus(DatePeriod(days = -(today.dayOfWeek.ordinal)))
        val starts = (weeks - 1 downTo 0).map { thisMonday.plus(DatePeriod(days = -7 * it)) }
        return starts.map { ws ->
            val we = ws.plus(DatePeriod(days = 7))
            SkillProgressWeek(ws.toString(), practice.filter { p -> IstTime.toLocalDateTime(p.at).date.let { it >= ws && it < we } }.sumOf { it.minutes })
        }
    }

    /**
     * "Next 3 steps": deterministic, from the draft, the gaps and the suggestions (USER names + numbers only).
     * Order: review a waiting draft → the top open gaps → the strongest suggestion → pick a target → fallback.
     */
    fun nextSteps(state: SkillState, gaps: List<SkillGap>, hasTarget: Boolean = state.target != null, suggestions: List<SkillSuggestion> = emptyList()): List<SkillStep> {
        val out = mutableListOf<SkillStep>()
        state.latestDraft?.let { out += SkillStep(SkillStep.Kind.REVIEW_DRAFT, a = it.blocks.size) }
        val byName = state.skills.associateBy { key(it.name) }
        for (g in gaps.filter { it.gap > 0 }) {
            if (out.size >= 2) break
            out += when {
                g.skillId == null && key(g.skill) !in byName -> SkillStep(SkillStep.Kind.ADD_TARGET_SKILL, g.skill, g.target)
                g.stale -> SkillStep(SkillStep.Kind.PRACTICE_STALE, g.skill, BLOCK_MIN)
                else -> SkillStep(SkillStep.Kind.PRACTICE, g.skill, BLOCK_MIN)
            }
        }
        suggestions.firstOrNull()?.let { if (out.size < 3) out += SkillStep(SkillStep.Kind.ADD_SUGGESTED, it.name, it.minutes30d) }
        if (out.size < 3 && !hasTarget) out += SkillStep(SkillStep.Kind.SET_TARGET)
        if (out.size < 3 && hasTarget && state.latestDraft == null && gaps.any { it.gap > 0 }) out += SkillStep(SkillStep.Kind.PLAN_WEEK)
        if (out.isEmpty()) out += SkillStep(if (state.skills.isEmpty()) SkillStep.Kind.FIRST_SKILL else SkillStep.Kind.ALL_MET)
        return out.take(3)
    }

    /** English text of a step (tests, MCP, logs of USER names + numbers). The UI uses its own strings. */
    fun stepText(s: SkillStep): String = when (s.kind) {
        SkillStep.Kind.REVIEW_DRAFT -> "Review this week's practice plan (${s.a} blocks) and accept it"
        SkillStep.Kind.PRACTICE -> "Practice ${s.skill} for ${s.a} min: ${actionFor(s.skill, 2)}"
        SkillStep.Kind.PRACTICE_STALE -> "Practice ${s.skill} for ${s.a} min (not practised for $STALE_DAYS+ days)"
        SkillStep.Kind.ADD_TARGET_SKILL -> "Add ${s.skill} to your skills (target ${s.a})"
        SkillStep.Kind.ADD_SUGGESTED -> "Add ${s.skill}: ${s.a} min from your own work in 30 days"
        SkillStep.Kind.SET_TARGET -> "Type a target or add a goal like 'Practice Kotlin 20 minutes a day'"
        SkillStep.Kind.PLAN_WEEK -> "Plan this week's practice"
        SkillStep.Kind.FIRST_SKILL -> "Add your first skill and rate it 0-5"
        SkillStep.Kind.ALL_MET -> "All targets met: raise a target"
    }

    /** Back-compat: the steps as English sentences. */
    fun nextActions(state: SkillState, gaps: List<SkillGap>): List<String> = nextSteps(state, gaps).map(::stepText)

    const val EVIDENCE_KEY_PREFIX = "key:"

    /** Built-in target profiles the owner can pick (then edit). */
    val PRESETS: List<SkillTargetProfile> = listOf(
        SkillTargetProfile(
            "Senior Android engineer",
            listOf(
                SkillTargetEntry("Kotlin", 5), SkillTargetEntry("Coroutines & Flow", 4), SkillTargetEntry("Jetpack Compose", 4),
                SkillTargetEntry("Android architecture", 4), SkillTargetEntry("Testing", 4), SkillTargetEntry("System design", 4),
                SkillTargetEntry("Gradle & build", 3), SkillTargetEntry("Performance", 3),
            ),
        ),
        SkillTargetProfile(
            "Kotlin Multiplatform engineer",
            listOf(
                SkillTargetEntry("Kotlin", 5), SkillTargetEntry("Kotlin Multiplatform", 4), SkillTargetEntry("Compose Multiplatform", 4),
                SkillTargetEntry("SQL & SQLDelight", 3), SkillTargetEntry("Testing", 4), SkillTargetEntry("Gradle & build", 4),
            ),
        ),
        SkillTargetProfile(
            "On-device ML engineer",
            listOf(
                SkillTargetEntry("Kotlin", 4), SkillTargetEntry("LLM inference", 4), SkillTargetEntry("Prompt & eval design", 4),
                SkillTargetEntry("Security & privacy", 4), SkillTargetEntry("System design", 4), SkillTargetEntry("Python", 3),
            ),
        ),
    )

    /** Default evidence keywords for a skill name: its words of 3+ letters, lower-case. */
    fun defaultKeywords(name: String): List<String> =
        name.lowercase().split(Regex("[^a-z0-9+#]+")).filter { it.length >= 3 && it != "and" }.distinct()

    fun matches(keywords: List<String>, text: String): Boolean {
        val t = text.lowercase()
        return keywords.any { it.isNotBlank() && t.contains(it) }
    }
}
