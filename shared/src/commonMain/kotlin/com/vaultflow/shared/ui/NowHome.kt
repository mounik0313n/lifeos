package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings

/**
 * The home ("Now") cards (owner 2026-12-26 declutter: one question, "What should I do now?"): the solid Next card,
 * one Today card (timeline + tasks), Habits and Health (with the energy check-in). Desk adds a small Focus tile under
 * the Next card. How they pack into rows is [NowHome.rows]; Goals live in Life ("More for today" links them).
 */
enum class HomeCard { NEXT, SCHEDULE, HABITS, HEALTH, FOCUS }

/** One bento cell: [card] spanning [span] of the row's columns. */
data class BentoCell(val card: HomeCard, val span: Int)

/** One row of the home timeline card (plan block or calendar / fixed event), IST. */
data class HomeScheduleRow(
    val id: String,
    val title: String,
    val startAt: Long,
    val endAt: Long,
    /** "task" | "habit" | "event". */
    val kind: String,
    /** Plan block status (planned / started / done / skipped); null for fixed events. */
    val status: String?,
    /** The plan block id (Done tick); null for fixed events. */
    val blockId: String?,
    val isNow: Boolean,
    /** The item the block schedules (so the Today card never lists the same task twice). */
    val itemId: String? = null,
) {
    val done: Boolean get() = status == "done" || status == "skipped"
}

/**
 * One row of the merged home Today card: a plan block / fixed event ([blockId] / time set) or an open task that has
 * no block today ([taskId]; [startAt] = its due time, null = any time).
 */
data class HomeTodayRow(
    val id: String,
    val title: String,
    val startAt: Long?,
    val isNow: Boolean,
    val done: Boolean,
    val blockId: String? = null,
    val taskId: String? = null,
    val overdue: Boolean = false,
    val pending: Boolean = false,
)

/** "Next up in 25 min": the next block / event that starts after now. */
data class HomeNextUp(val title: String, val startAt: Long, val minutesAway: Int)

/** A goal on the home Goals card: progress = share of its projects with no open tasks (same rule as the Goals tab). */
data class HomeGoal(val id: String, val title: String, val done: Int, val total: Int) {
    val fraction: Float get() = if (total == 0) 0f else done.toFloat() / total
    val percent: Int get() = (fraction * 100).toInt()
}

/**
 * Pure helpers for the home bento (owner 2026-12-26: "Welcome back" mosaic + Life OS dashboard). Everything here
 * derives from [VaultFlowUiState] (read models) and the IST clock; nothing writes.
 */
object NowHome {
    const val TASKS_MAX = 4
    const val HABITS_MAX = 3
    const val GOALS_MAX = 3
    const val SCHEDULE_MAX = 5
    const val TODAY_MAX = 5

    /** IST hour → greeting: 04–11 morning, 12–16 afternoon, otherwise evening. */
    fun greetingKey(nowMs: Long): S = when (IstTime.toLocalDateTime(nowMs).hour) {
        in 4..11 -> S.HOME_GOOD_MORNING
        in 12..16 -> S.HOME_GOOD_AFTERNOON
        else -> S.HOME_GOOD_EVENING
    }

    /**
     * "Good afternoon, Asha" (name only when the profile has one and, on the phone, the line stays short); no clock
     * yet → "Welcome back".
     */
    fun greeting(nowMs: Long?, name: String, lang: UiLang, compact: Boolean = false): String {
        val base = nowMs?.let { VfStrings.get(greetingKey(it), lang) } ?: VfStrings.get(S.HOME_WELCOME, lang)
        val first = name.trim().substringBefore(' ')
        if (first.isEmpty()) return base
        val withName = "$base, $first"
        return if (compact && withName.length > PHONE_GREETING_MAX) base else withName
    }

    private const val PHONE_GREETING_MAX = 22

    /** Plan blocks (tasks + habits) done / total today. */
    fun progress(plan: PlanUiState): Pair<Int, Int> = plan.blocks.count { it.status == "done" } to plan.blocks.size

    /** Today's plan blocks + fixed events by start; [nowMs] marks the current one. */
    fun schedule(plan: PlanUiState, nowMs: Long?): List<HomeScheduleRow> =
        (plan.blocks.map { HomeScheduleRow(it.id, it.title.ifEmpty { "(untitled)" }, it.startAt, it.endAt, it.kind, it.status, it.id, false, it.itemId) } +
            plan.fixedEvents.map { HomeScheduleRow(it.id, it.title, it.startAt, it.endAt, "event", null, null, false) })
            .sortedWith(compareBy<HomeScheduleRow> { it.startAt }.thenBy { it.id })
            .map { it.copy(isNow = nowMs != null && nowMs in it.startAt until it.endAt && !it.done) }

    /**
     * The timeline card's rows: the current row and what is still ahead (at most [max]); when fewer are left, the
     * most recent finished rows fill in above so the card shows where the day stands.
     */
    fun scheduleWindow(rows: List<HomeScheduleRow>, nowMs: Long?, max: Int = SCHEDULE_MAX): List<HomeScheduleRow> {
        if (nowMs == null) return rows.take(max)
        val firstAhead = rows.indexOfFirst { it.endAt > nowMs }.let { if (it < 0) rows.size else it }
        val start = (minOf(firstAhead, rows.size - max)).coerceAtLeast(0)
        return rows.drop(start).take(max)
    }

    /** The next block / event that starts after [nowMs] (not done / skipped). */
    fun nextUp(rows: List<HomeScheduleRow>, nowMs: Long): HomeNextUp? =
        rows.firstOrNull { it.startAt > nowMs && !it.done }?.let { HomeNextUp(it.title, it.startAt, ((it.startAt - nowMs + 59_999) / 60_000L).toInt()) }

    /** "in 25 min" / "in 1h 20m". */
    fun inLabel(minutes: Int, lang: UiLang): String = VfStrings.get(S.HOME_IN, lang, minutesLabel(minutes))

    /** "25 min" / "1h 20m". */
    fun minutesLabel(minutes: Int): String = if (minutes >= 60) "${minutes / 60}h ${(minutes % 60).toString().padStart(2, '0')}m" else "$minutes min"

    /** "3 of 7 done · next: Design review 4:00 PM" (only the parts that exist; null when there is nothing). */
    fun daySummary(plan: PlanUiState, nowMs: Long?, lang: UiLang): String? {
        val (done, total) = progress(plan)
        val parts = mutableListOf<String>()
        if (total > 0) parts += VfStrings.get(S.HOME_DONE_OF, lang, done, total)
        if (nowMs != null) nextUp(schedule(plan, nowMs), nowMs)?.let { parts += VfStrings.get(S.HOME_NEXT_AT, lang, it.title, time12(it.startAt)) }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** "4:00 PM" (IST). */
    fun time12(epochMs: Long): String = IstTime.toLocalDateTime(epochMs).let { HumanFormat.clock12(it.hour, it.minute) }

    /** The Tasks card: open tasks in Now-ranking order, without [excludeId] (the Next card's), at most [max]. */
    fun topTasks(nowItems: List<ItemUiModel>, excludeId: String?, max: Int = TASKS_MAX): List<ItemUiModel> =
        nowItems.filter { it.status != "done" && it.kind != "note" && it.id != excludeId }.take(max)

    /** Habits card: live habits, today's first (stable), at most [max]. */
    fun habits(all: List<HabitUiModel>, max: Int = HABITS_MAX): List<HabitUiModel> =
        all.filter { !it.archived }.sortedBy { if (it.scheduledToday) 0 else 1 }.take(max)

    /** Best current streak among the shown habits (the card's pill), 0 = none. */
    fun bestStreak(habits: List<HabitUiModel>): Int = habits.maxOfOrNull { it.streak } ?: 0

    /** Week-grid cell [i] (0 = Monday) of [h]: done / not done, null = not a scheduled day (or unknown). */
    fun weekDone(h: HabitUiModel, i: Int): Boolean? = h.week.getOrNull(i)?.let { if (it.scheduled || it.done) it.done else null }

    /** Index (0 = Monday) of the IST weekday of [nowMs]. */
    fun weekdayIndex(nowMs: Long): Int = IstTime.toLocalDateTime(nowMs).date.dayOfWeek.ordinal

    /** Goals card: live goals with project progress, at most [max]. */
    fun goals(state: GoalsUiState, max: Int = GOALS_MAX): List<HomeGoal> =
        state.goals.filter { !it.archived }.take(max).map { g ->
            val projects = state.projects.filter { it.goalId == g.id && !it.archived }
            HomeGoal(g.id, g.title, projects.count { it.openTasks == 0 }, projects.size)
        }

    /**
     * The merged Today card: the current block / event and what is still ahead ([scheduleWindow]), then open tasks
     * that have no block today (Now ranking order), at most [max] rows. [excludeId] = the Next card's task: neither
     * its block nor the task itself is listed again.
     */
    fun todayRows(plan: PlanUiState, nowItems: List<ItemUiModel>, excludeId: String?, nowMs: Long?, max: Int = TODAY_MAX): List<HomeTodayRow> {
        val all = schedule(plan, nowMs)
        // The Next card's task is never repeated below it (each task appears exactly once on Now).
        val shown = if (excludeId == null) all else all.filter { it.itemId != excludeId }
        val sched = scheduleWindow(shown, nowMs, max).map { HomeTodayRow(it.id, it.title, it.startAt, it.isNow, it.done, blockId = it.blockId) }
        val planned = all.mapNotNull { it.itemId }.toSet()
        val tasks = topTasks(nowItems, excludeId, max = max).filter { it.id !in planned }.map {
            HomeTodayRow(
                "task:" + it.id, it.title, it.dueAt, isNow = false, done = false, taskId = it.id,
                overdue = it.dueAt != null && nowMs != null && it.dueAt < nowMs, pending = it.isPending,
            )
        }
        return (sched + tasks).take(max)
    }

    /** Columns for the home grid at [widthDp] of content: phone 2 · 3 (1024 px) · 4 at 1280 px and wider. */
    fun columns(widthDp: Float): Int = when {
        widthDp < 640f -> 2
        widthDp < 960f -> 3
        else -> 4
    }

    /**
     * Row templates per column count (cards missing from a row hand their span to their neighbour). Focus is not a
     * cell: on Desk it is a small tile under the Next card (the hero row).
     */
    private val templates: Map<Int, List<List<BentoCell>>> = mapOf(
        2 to listOf(
            listOf(BentoCell(HomeCard.NEXT, 2)),
            listOf(BentoCell(HomeCard.SCHEDULE, 2)),
            listOf(BentoCell(HomeCard.HABITS, 2)),
            listOf(BentoCell(HomeCard.HEALTH, 2)),
        ),
        3 to listOf(
            listOf(BentoCell(HomeCard.NEXT, 1), BentoCell(HomeCard.SCHEDULE, 2)),
            listOf(BentoCell(HomeCard.HABITS, 2), BentoCell(HomeCard.HEALTH, 1)),
        ),
        4 to listOf(
            listOf(BentoCell(HomeCard.NEXT, 2), BentoCell(HomeCard.SCHEDULE, 2)),
            listOf(BentoCell(HomeCard.HABITS, 2), BentoCell(HomeCard.HEALTH, 2)),
        ),
    )

    /**
     * The bento rows for [columns] with only the [present] cards. A missing card's span goes to the card before it
     * in the row (or after, when it was first), so every row fills the full width; empty rows are dropped.
     */
    fun rows(columns: Int, present: Set<HomeCard>): List<List<BentoCell>> {
        val t = templates[columns] ?: templates.getValue(if (columns < 2) 2 else 4)
        return t.mapNotNull { row ->
            val kept = row.filter { it.card in present }.toMutableList()
            if (kept.isEmpty()) return@mapNotNull null
            val missing = row.sumOf { it.span } - kept.sumOf { it.span }
            if (missing > 0) {
                // Give the span to the widest-benefiting neighbour: the card that sat just before the first gap.
                val firstGap = row.indexOfFirst { it.card !in present }
                val receiver = row.take(firstGap).lastOrNull { it.card in present } ?: kept.first()
                val i = kept.indexOfFirst { it.card == receiver.card }
                kept[i] = kept[i].copy(span = kept[i].span + missing)
            }
            kept
        }
    }
}
