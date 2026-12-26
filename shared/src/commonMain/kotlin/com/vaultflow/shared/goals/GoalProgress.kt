package com.vaultflow.shared.goals

/**
 * Goal progress (lane visual-revamp-rest, owner decision 2026-12-26): every goal shows a REAL, dynamic progress
 * value computed from the owner's own data, never a dead "0% · No projects yet".
 *
 * Deterministic and pure (no LLM, no I/O): [GoalProgressEngine.compute] reads a goal's words + target, picks ONE
 * source, and measures it over the last 7 IST days (with the 7 before for the week-over-week delta):
 * - sleep ("Sleep 7 hours")          → average nightly sleep vs the target (Health Connect / sleep data)
 * - focus ("Deep work 2h a day")     → average focused minutes vs the target (WorkSensor focus minutes)
 * - skill ("Practice Kotlin 30 min") → practice minutes (that skill when named, else all skills)
 * - fitness ("Gym 150 min a week")   → workout minutes
 * - steps ("10000 steps")            → average daily steps
 * - water ("8 glasses of water")     → average glasses
 * - tasks (a goal with projects)     → done / all tasks of its projects
 * - habits (habit title shares a word with the goal) → done / scheduled habit days
 * - none                             → no number; the row says how to make it measurable
 * An explicit metric word wins over tasks; tasks win over habits.
 */
enum class GoalSource { SLEEP, FOCUS, SKILL, FITNESS, STEPS, WATER, TASKS, HABITS, NONE }

/** One IST day of measured life data (oldest first in lists). Null = no data that day (not zero). */
data class GoalDay(
    val sleepMin: Int? = null,
    val focusMin: Int = 0,
    val skillMin: Int = 0,
    val skillMinBySkill: Map<String, Int> = emptyMap(),
    val workoutMin: Int = 0,
    val steps: Int? = null,
    val water: Int = 0,
)

/** One habit's last 14 days (oldest first): scheduled that day, done that day. */
data class GoalHabit(val title: String, val scheduled: List<Boolean>, val done: List<Boolean>)

data class GoalInput(
    val title: String,
    val area: String = "",
    val metric: String = "",
    val target: String = "",
    val period: String = "",
    val doneTasks: Int = 0,
    val totalTasks: Int = 0,
)

/** How [GoalProgress.value] / [GoalProgress.goal] read (the UI words come from VfStrings in the owner's language). */
enum class GoalPer {
    /** value = average per night with data, goal = per night (sleep). */
    NIGHT_AVG,
    /** value = average per day, goal = per day (steps, water, daily minutes). */
    DAY_AVG,
    /** value = sum of the last 7 days, goal = per week (weekly minutes). */
    WEEK_SUM,
    /** value = "done/total" tasks. */
    TASKS,
    /** value = "done/scheduled" habit days this week. */
    HABIT_DAYS,
    /** Not measurable yet. */
    NONE,
}

/**
 * [fraction] 0..1 (null = not measurable yet, or no data yet); [value] the number only ("6h 40m", "12/20", "7,400";
 * empty = no data yet); [goal] the target number only ("7h", "8,000"); [per] how both read; [deltaPts] this week
 * minus last week in percentage points (null when last week had no data); [week] one 0..1 value per day for the
 * mini bars (null = no data that day).
 */
data class GoalProgress(
    val source: GoalSource,
    val fraction: Float?,
    val value: String,
    val goal: String?,
    val per: GoalPer = GoalPer.NONE,
    val deltaPts: Int? = null,
    val week: List<Float?> = emptyList(),
) {
    val percent: Int? get() = fraction?.let { (it.coerceIn(0f, 1f) * 100 + 0.5f).toInt() }
}

object GoalProgressEngine {
    const val DAYS = 7

    private val SLEEP = listOf("sleep", "nidra", "నిద్ర", "नींद", "bed by", "bedtime")
    private val STEPS = listOf("steps", "step count", "అడుగులు", "कदम")
    private val WATER = listOf("water", "glasses", "neellu", "paani", "నీళ్ళు", "నీరు", "पानी")
    private val FOCUS = listOf("deep work", "focus", "focused", "coding hours", "work hours", "ఫోకస్", "फोकस")
    private val FITNESS = listOf("gym", "workout", "exercise", "run ", "running", "yoga", "fitness", "cardio", "walk", "వ్యాయామం", "व्यायाम")
    private val SKILL = listOf("practice", "learn", "study", "skill", "course", " read ", "నేర్చు", "सीख")
    private val STOP = setOf("with", "this", "that", "every", "daily", "week", "hours", "minutes", "more", "less", "than", "from", "into", "your", "each", "make")

    /** Which source measures [g] (for the UI label and the tests). */
    fun sourceOf(g: GoalInput): GoalSource {
        val t = " " + listOf(g.title, g.metric, g.target).joinToString(" ").lowercase() + " "
        val area = g.area.trim().lowercase()
        // Activity goals with projects but no time target ("Run a half marathon · 30 km per week") follow their tasks.
        val timed = minutesTarget(t) != null || g.totalTasks == 0
        return when {
            SLEEP.any { it in t } -> GoalSource.SLEEP
            STEPS.any { it in t } -> GoalSource.STEPS
            WATER.any { it in t } -> GoalSource.WATER
            FOCUS.any { it in t } && timed -> GoalSource.FOCUS
            (FITNESS.any { it in t } || area == "fitness") && timed -> GoalSource.FITNESS
            (SKILL.any { it in t } || area == "skills" || area == "learning") && timed -> GoalSource.SKILL
            g.totalTasks > 0 -> GoalSource.TASKS
            area == "work" -> GoalSource.FOCUS
            else -> GoalSource.HABITS
        }
    }

    /**
     * [days] = the last 14 IST days, oldest first (today last); fewer is fine (the delta then needs 8+ days).
     * [habits] = every active habit; only those sharing a word with the goal count for [GoalSource.HABITS].
     */
    fun compute(g: GoalInput, days: List<GoalDay>, habits: List<GoalHabit> = emptyList()): GoalProgress {
        val source = sourceOf(g)
        val text = listOf(g.title, g.metric, g.target).joinToString(" ").lowercase()
        val weekly = isWeekly(text + " " + g.period.lowercase())
        val cur = days.takeLast(DAYS)
        val prev = days.dropLast(DAYS).takeLast(DAYS)
        return when (source) {
            GoalSource.SLEEP -> daily(source, minutesTarget(text) ?: 420.0, cur, prev, { it.sleepMin?.toDouble() }, ::hm, GoalPer.NIGHT_AVG)
            GoalSource.STEPS -> daily(source, countTarget(text, listOf("steps", "step")) ?: 8000.0, cur, prev, { it.steps?.toDouble() }, { group(it.toLong()) }, GoalPer.DAY_AVG)
            GoalSource.WATER -> daily(source, countTarget(text, listOf("glasses", "glass", "water")) ?: 8.0, cur, prev, { it.water.takeIf { w -> w > 0 }?.toDouble() }, { oneDecimal(it) }, GoalPer.DAY_AVG)
            GoalSource.FOCUS -> minutes(source, minutesTarget(text) ?: if (weekly) 600.0 else 120.0, weekly, cur, prev) { it.focusMin }
            GoalSource.FITNESS -> minutes(source, minutesTarget(text) ?: if (weekly || minutesTarget(text) == null) 150.0 else 30.0, weekly || minutesTarget(text) == null, cur, prev) { it.workoutMin }
            GoalSource.SKILL -> {
                val skill = namedSkill(text, days)
                minutes(source, minutesTarget(text) ?: if (weekly) 150.0 else 30.0, weekly, cur, prev) { d -> skill?.let { d.skillMinBySkill[it] ?: 0 } ?: d.skillMin }
            }
            GoalSource.TASKS -> GoalProgress(
                source, if (g.totalTasks == 0) 0f else g.doneTasks.toFloat() / g.totalTasks, "${g.doneTasks}/${g.totalTasks}", null, GoalPer.TASKS,
            )
            GoalSource.HABITS -> habitsProgress(g, habits)
            GoalSource.NONE -> GoalProgress(source, null, "—", null)
        }
    }

    // ---------------- per source ----------------

    /** Average per day with data vs a daily target (sleep, steps, water). */
    private fun daily(
        source: GoalSource,
        target: Double,
        cur: List<GoalDay>,
        prev: List<GoalDay>,
        pick: (GoalDay) -> Double?,
        fmt: (Double) -> String,
        per: GoalPer,
    ): GoalProgress {
        val vals = cur.map(pick)
        val known = vals.filterNotNull().filter { it > 0 }
        val avg = if (known.isEmpty()) null else known.average()
        val prevKnown = prev.map(pick).filterNotNull().filter { it > 0 }
        val prevAvg = if (prevKnown.isEmpty()) null else prevKnown.average()
        val f = avg?.let { frac(it, target) }
        return GoalProgress(
            source, f,
            avg?.let(fmt) ?: "",
            fmt(target),
            per,
            delta(f, prevAvg?.let { frac(it, target) }),
            vals.map { v -> v?.let { frac(it, target) } },
        )
    }

    /** Minutes: weekly target = 7-day sum; daily target = average per day (every day counts, 0 included). */
    private fun minutes(source: GoalSource, target: Double, weekly: Boolean, cur: List<GoalDay>, prev: List<GoalDay>, pick: (GoalDay) -> Int): GoalProgress {
        val vals = cur.map(pick)
        val sum = vals.sum().toDouble()
        val prevSum = prev.map(pick).sum().toDouble()
        val f = if (weekly) frac(sum, target) else frac(sum / DAYS, target)
        val pf = if (prev.isEmpty()) null else if (weekly) frac(prevSum, target) else frac(prevSum / DAYS, target)
        val perDay = if (weekly) target / DAYS else target
        return GoalProgress(
            source, f,
            if (weekly) hm(sum) else hm(sum / DAYS),
            hm(target),
            if (weekly) GoalPer.WEEK_SUM else GoalPer.DAY_AVG,
            delta(f, pf),
            vals.map { frac(it.toDouble(), perDay) },
        )
    }

    private fun habitsProgress(g: GoalInput, habits: List<GoalHabit>): GoalProgress {
        val words = words(g.title + " " + g.metric)
        val linked = habits.filter { h -> words(h.title).any { it in words } }
        if (linked.isEmpty()) return GoalProgress(GoalSource.NONE, null, "—", null)
        /** (done, scheduled) per day for the [DAYS] days ending [fromEnd] days before today. */
        fun window(fromEnd: Int): List<Pair<Int, Int>> = (0 until DAYS).map { i ->
            var s = 0
            var d = 0
            for (h in linked) {
                val idx = h.scheduled.size - fromEnd - DAYS + i
                if (idx >= 0 && h.scheduled.getOrElse(idx) { false }) {
                    s++
                    if (h.done.getOrElse(idx) { false }) d++
                }
            }
            d to s
        }
        fun rate(w: List<Pair<Int, Int>>): Float? = w.sumOf { it.second }.takeIf { it > 0 }?.let { s -> w.sumOf { it.first }.toFloat() / s }
        val cur = window(0)
        val prevAvailable = linked.any { it.scheduled.size > DAYS }
        val f = rate(cur)
        return GoalProgress(
            GoalSource.HABITS, f ?: 0f, "${cur.sumOf { it.first }}/${cur.sumOf { it.second }}", null, GoalPer.HABIT_DAYS,
            delta(f, if (prevAvailable) rate(window(DAYS)) else null),
            cur.map { (d, s) -> if (s == 0) null else d.toFloat() / s },
        )
    }

    // ---------------- parsing ----------------

    /** "7 hours", "7h", "7.5 hrs", "2h 30m", "90 min", "1 గంట", "2 घंटे" → minutes; null when no duration. */
    fun minutesTarget(text: String): Double? {
        val t = text.lowercase()
        val hm = Regex("""(\d+(?:\.\d+)?)\s*h(?:ours?|rs?|r)?\s*(\d+)\s*m""").find(t)
        if (hm != null) return hm.groupValues[1].toDouble() * 60 + hm.groupValues[2].toDouble()
        Regex("""(\d+(?:\.\d+)?)\s*(?:hours?|hrs?|h\b|గంట|घंट)""").find(t)?.let { return it.groupValues[1].toDouble() * 60 }
        Regex("""(\d+(?:\.\d+)?)\s*(?:minutes?|mins?|m\b|నిమి|मिनट)""").find(t)?.let { return it.groupValues[1].toDouble() }
        return null
    }

    /** A bare count next to one of [units] ("10000 steps", "10k steps", "8 glasses"); null when none. */
    fun countTarget(text: String, units: List<String>): Double? {
        val t = text.lowercase().replace(",", "")
        for (u in units) {
            Regex("""(\d+(?:\.\d+)?)\s*(k)?\s*$u""").find(t)?.let { m ->
                val n = m.groupValues[1].toDouble()
                return if (m.groupValues[2] == "k") n * 1000 else n
            }
        }
        return Regex("""\b(\d{1,6})\b""").find(t)?.groupValues?.get(1)?.toDouble()?.takeIf { it > 0 }
    }

    fun isWeekly(text: String): Boolean = Regex("""\b(a|per|each|every|this|/)\s*week|weekly|/\s*wk|వారానికి|हफ़्ते|हफ्ते""").containsMatchIn(text)

    /** The logged skill key the goal names ("Practice Kotlin" → "kotlin"), or null = all skills. */
    private fun namedSkill(text: String, days: List<GoalDay>): String? {
        val keys = days.flatMap { it.skillMinBySkill.keys }.toSet()
        return keys.firstOrNull { k -> k.isNotBlank() && k.lowercase().replace('-', ' ') in text }
    }

    private fun words(s: String): Set<String> =
        s.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 4 && it !in STOP }.toSet()

    // ---------------- numbers ----------------

    private fun frac(v: Double, target: Double): Float = if (target <= 0) 0f else (v / target).coerceIn(0.0, 1.0).toFloat()

    private fun delta(cur: Float?, prev: Float?): Int? =
        if (cur == null || prev == null) null else ((cur - prev) * 100).let { kotlin.math.round(it).toInt() }

    private fun oneDecimal(v: Double): String = (kotlin.math.round(v * 10) / 10.0).let { if (it == kotlin.math.floor(it)) it.toInt().toString() else it.toString() }

    /** 400 → "6h 40m", 45 → "45m", 120 → "2h". */
    fun hm(min: Double): String {
        val m = kotlin.math.round(min).toInt()
        return when {
            m < 60 -> "${m}m"
            m % 60 == 0 -> "${m / 60}h"
            else -> "${m / 60}h ${m % 60}m"
        }
    }

    private fun group(n: Long): String {
        val s = n.toString()
        val out = StringBuilder()
        for ((i, ch) in s.withIndex()) {
            if (i > 0 && (s.length - i) % 3 == 0) out.append(',')
            out.append(ch)
        }
        return out.toString()
    }
}
