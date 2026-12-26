package com.vaultflow.shared.ui.widget

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.HabitUiModel
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.countdown

/**
 * What the home-screen widgets (phone) and the Desk "Today" strip show, derived purely from [VaultFlowUiState]
 * (the same projection the app renders) plus [WidgetLife] (life read models: water, meds, steps, screen time,
 * focus). Widgets never read tables or write state themselves: their buttons route to the runtime / LifeService /
 * ReminderEngine, which append events. Build with [WidgetSnapshotBuilder.build].
 */
data class WidgetSnapshot(
    val next: NextAction?,
    val doneToday: Int,
    val totalToday: Int,
    val nextBlock: AgendaRow?,
    val freeMinutesLeft: Int,
    val agenda: List<AgendaRow>,
    /** "Sat 26 Dec" (IST). */
    val dateLabel: String = "",
    /** "Now · Deep work" | "Free until 14:00" | "Free for the rest of today". */
    val headline: String = "",
    /** "until 11:00" | "then Gym" | null. */
    val headlineDetail: String? = null,
    /** Null when there are no active medications (or life data is not ready). */
    val meds: MedsLine? = null,
    /** Null while the life read models are not ready. */
    val water: WaterLine? = null,
    /** Health Connect steps today; null = no Health Connect data. */
    val steps: Int? = null,
    /** Null when there is no usage data today. */
    val screen: ScreenLine? = null,
    /** Desk WorkSensor focus minutes today; null while life data is not ready. */
    val focusMin: Int? = null,
    /** Up to [HABITS_MAX] habits, today's first. */
    val habits: List<HabitChip> = emptyList(),
    /** Latest energy check-in (1..5), if any. */
    val energy: Int? = null,
    /** Health profile daily step goal; null = not set. */
    val stepGoal: Int? = null,
) {
    /** 0..1 progress for the DayRing. */
    val progress: Float get() = if (totalToday == 0) 0f else doneToday.toFloat() / totalToday

    /** The habit the Tracker's one-tap check targets: the first habit due today and not yet done. */
    val topHabit: HabitChip? get() = habits.firstOrNull { it.today && !it.done }

    /** Stable key: widgets re-render only when this changes (not on every UI state emission). */
    val key: String
        get() = listOf(next?.id, next?.title, next?.dueAt, next?.hasReminder, doneToday, totalToday,
            nextBlock?.title, nextBlock?.time, freeMinutesLeft / 15, agenda.joinToString { it.id + it.time },
            dateLabel, headline, headlineDetail, meds, water, steps?.div(100), screen, focusMin, habits, energy).joinToString("|")

    companion object {
        const val AGENDA_MAX = 4
        const val HABITS_MAX = 3

        /** Tasks + plan only (no life data). */
        fun from(state: VaultFlowUiState, nowMs: Long): WidgetSnapshot = WidgetSnapshotBuilder.build(state, null, nowMs)

        /** "in 2h 05m" / "5m overdue". */
        fun dueLabel(dueAt: Long, nowMs: Long): String =
            if (dueAt >= nowMs) "in " + countdown(dueAt - nowMs) else countdown(nowMs - dueAt) + " overdue"

        /** Minutes from now to day end not covered by any remaining block / fixed event. */
        fun freeMinutes(dayEndMs: Long, nowMs: Long, spans: List<Pair<Long, Long>>): Int {
            if (dayEndMs <= nowMs) return 0
            var busy = 0L
            var cursor = nowMs
            for ((s, e) in spans.sortedBy { it.first }) {
                val start = maxOf(s, cursor)
                val end = minOf(e, dayEndMs)
                if (end > start) {
                    busy += end - start
                    cursor = end
                }
            }
            return ((dayEndMs - nowMs - busy) / 60_000L).toInt().coerceAtLeast(0)
        }

        /** "2h 05m" / "45m" / "0m". */
        fun hm(min: Int): String = if (min >= 60) "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m" else "${min}m"
    }
}

/** Life read-model inputs for [WidgetSnapshotBuilder] (read by `life/WidgetLifeReader`; synthetic in tests). */
data class WidgetLife(
    val waterGlasses: Int = 0,
    val waterTarget: Int? = null,
    /** Health Connect daily steps; null = no Health Connect data. */
    val steps: Int? = null,
    /** Minutes per app category today; empty = no usage data. */
    val screenMinByCategory: Map<String, Int> = emptyMap(),
    /** Owner-set daily limits per category (minutes). */
    val screenLimits: Map<String, Int> = emptyMap(),
    val focusMin: Int = 0,
    /** Health profile daily step goal (home Health ring); null = not set. */
    val stepGoal: Int? = null,
    /** Active medication slots from 24 h ago to 24 h ahead; [WidgetDose.marked] = already taken or skipped. */
    val doses: List<WidgetDose> = emptyList(),
)

data class WidgetDose(val medId: String, val slotAt: Long, val marked: Boolean)

/**
 * Medication line. [dueMedId]/[dueSlotAt] = the dose "Med taken" records (earliest unmarked slot from 24 h ago up
 * to 60 min ahead, the same window LifeService accepts). Labels carry times only, never medicine names.
 */
data class MedsLine(
    val dueMedId: String?,
    val dueSlotAt: Long?,
    /** "Due 08:00" | "Next 21:00" | "All taken". */
    val label: String,
    val takenToday: Int,
    val scheduledToday: Int,
    /** The due dose is more than 30 minutes late. */
    val late: Boolean,
)

data class WaterLine(val glasses: Int, val target: Int?) {
    val label: String get() = if (target != null) "$glasses/$target" else "$glasses"
}

/** Screen time today; [category]/[usedMin]/[limitMin] = the category closest to (or over) its limit. */
data class ScreenLine(val totalMin: Int, val category: String?, val usedMin: Int, val limitMin: Int?, val over: Boolean) {
    val label: String get() = WidgetSnapshot.hm(totalMin)
    val limitLabel: String? get() = limitMin?.let { "${category.orEmpty()} $usedMin/${it}m".trim() }
}

data class HabitChip(val id: String, val title: String, val today: Boolean, val done: Boolean, val streak: Int)

data class NextAction(
    val id: String,
    val title: String,
    val dueAt: Long?,
    val dueLabel: String?,
    val overdue: Boolean,
    /** Snooze 10m is offered only when the item has an active reminder (it snoozes that reminder). */
    val hasReminder: Boolean,
)

data class AgendaRow(val id: String, val title: String, val time: String, val isNow: Boolean)

/** The ONE pure builder behind every widget and the Desk Today strip. */
object WidgetSnapshotBuilder {
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR

    fun build(state: VaultFlowUiState, life: WidgetLife?, nowMs: Long): WidgetSnapshot {
        val open = state.nowItems.filter { it.status != "done" && !it.isPending }
        val next = open.firstOrNull()?.let {
            NextAction(
                id = it.id,
                title = it.title,
                dueAt = it.dueAt,
                dueLabel = it.dueAt?.let { due -> WidgetSnapshot.dueLabel(due, nowMs) },
                overdue = it.dueAt != null && it.dueAt < nowMs,
                hasReminder = it.hasReminder,
            )
        }
        val plan = state.plan
        val blocks = plan.blocks.filter { it.status != "done" && it.status != "skipped" }
        val timed = (blocks.map { Triple(it.id, it.title.ifEmpty { "(untitled)" }, it.startAt to it.endAt) } +
            plan.fixedEvents.map { Triple(it.id, it.title, it.startAt to it.endAt) })
            .filter { it.third.second > nowMs }
            .sortedBy { it.third.first }
        val rows = timed.map { (id, title, span) ->
            AgendaRow(id, title, if (span.first <= nowMs) "now" else IstFormatter.formatTime(span.first), span.first <= nowMs)
        }
        // Agenda: plan rows first; if there is no plan, fall back to the next timed tasks.
        val agenda = rows.ifEmpty {
            open.filter { it.dueAt != null && it.dueAt >= nowMs }.sortedBy { it.dueAt }
                .map { AgendaRow(it.id, it.title, IstFormatter.formatTime(it.dueAt!!), false) }
        }.take(WidgetSnapshot.AGENDA_MAX)
        val current = timed.firstOrNull { it.third.first <= nowMs }
        val upcoming = timed.firstOrNull { it.third.first > nowMs }
        val (headline, detail) = when {
            current != null -> "Now · ${current.second}" to "until " + IstFormatter.formatTime(current.third.second)
            upcoming != null -> "Free until " + IstFormatter.formatTime(upcoming.third.first) to "then ${upcoming.second}"
            else -> "Free for the rest of today" to null
        }
        return WidgetSnapshot(
            next = next,
            doneToday = state.nowItems.count { it.status == "done" },
            totalToday = state.nowItems.size,
            nextBlock = rows.firstOrNull(),
            freeMinutesLeft = WidgetSnapshot.freeMinutes(plan.dayEndMs, nowMs, timed.map { it.third }),
            agenda = agenda,
            dateLabel = HumanFormat.dayLabel(nowMs),
            headline = headline,
            headlineDetail = detail,
            meds = life?.let { meds(it.doses, nowMs) },
            water = life?.let { WaterLine(it.waterGlasses, it.waterTarget) },
            steps = life?.steps,
            screen = life?.let { screen(it.screenMinByCategory, it.screenLimits) },
            focusMin = life?.focusMin,
            habits = habits(state.goals.habits),
            energy = plan.latestEnergy,
            stepGoal = life?.stepGoal,
        )
    }

    /** Due dose (earliest unmarked in [now − 24 h, now + 60 min]), else the next upcoming one, else "All taken". */
    fun meds(doses: List<WidgetDose>, nowMs: Long): MedsLine? {
        if (doses.isEmpty()) return null
        val todayStart = com.vaultflow.shared.life.MedSchedule.dayStartMs(IstTime.toLocalDateTime(nowMs).date)
        val today = doses.filter { it.slotAt in todayStart until todayStart + DAY }
        val taken = today.count { it.marked }
        val due = doses.filter { !it.marked && it.slotAt in (nowMs - DAY)..(nowMs + HOUR) }.minByOrNull { it.slotAt }
        if (due != null) {
            return MedsLine(due.medId, due.slotAt, "Due " + IstFormatter.formatTime(due.slotAt), taken, today.size, due.slotAt < nowMs - 30 * 60_000L)
        }
        val upcoming = doses.filter { !it.marked && it.slotAt > nowMs }.minByOrNull { it.slotAt }
        return MedsLine(null, null, upcoming?.let { "Next " + IstFormatter.formatTime(it.slotAt) } ?: "All taken", taken, today.size, false)
    }

    fun screen(byCategory: Map<String, Int>, limits: Map<String, Int>): ScreenLine? {
        val total = byCategory.values.sum()
        if (total == 0 && byCategory.isEmpty()) return null
        val worst = limits.filterValues { it > 0 }.maxByOrNull { (cat, lim) -> (byCategory[cat] ?: 0).toDouble() / lim }
        val used = worst?.let { byCategory[it.key] ?: 0 } ?: 0
        return ScreenLine(total, worst?.key, used, worst?.value, worst != null && used > worst.value)
    }

    fun habits(all: List<HabitUiModel>): List<HabitChip> =
        all.filter { !it.archived }
            .sortedBy { if (it.scheduledToday) 0 else 1 } // stable: keeps the Goals order within each group
            .take(WidgetSnapshot.HABITS_MAX)
            .map { HabitChip(it.id, it.title, it.scheduledToday, it.doneToday, it.streak) }

}
