package com.vaultflow.shared.ui.widget

import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.countdown

/**
 * What the home-screen widgets show, derived purely from [VaultFlowUiState] (the same projection
 * the app renders). Widgets never read tables or write state themselves: their buttons route to
 * the runtime / ReminderEngine, which append events.
 */
data class WidgetSnapshot(
    val next: NextAction?,
    val doneToday: Int,
    val totalToday: Int,
    val nextBlock: AgendaRow?,
    val freeMinutesLeft: Int,
    val agenda: List<AgendaRow>,
) {
    /** 0..1 progress for the DayRing. */
    val progress: Float get() = if (totalToday == 0) 0f else doneToday.toFloat() / totalToday

    /** Stable key: widgets re-render only when this changes (not on every UI state emission). */
    val key: String
        get() = listOf(next?.id, next?.title, next?.dueAt, next?.hasReminder, doneToday, totalToday,
            nextBlock?.title, nextBlock?.time, freeMinutesLeft / 15, agenda.joinToString { it.id + it.time }).joinToString("|")

    companion object {
        const val AGENDA_MAX = 4

        fun from(state: VaultFlowUiState, nowMs: Long): WidgetSnapshot {
            val open = state.nowItems.filter { it.status != "done" && !it.isPending }
            val hero = open.firstOrNull()
            val next = hero?.let {
                NextAction(
                    id = it.id,
                    title = it.title,
                    dueAt = it.dueAt,
                    dueLabel = it.dueAt?.let { due -> dueLabel(due, nowMs) },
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
            }.take(AGENDA_MAX)
            val free = freeMinutes(plan.dayEndMs, nowMs, timed.map { it.third })
            val total = state.nowItems.size
            return WidgetSnapshot(
                next = next,
                doneToday = state.nowItems.count { it.status == "done" },
                totalToday = total,
                nextBlock = rows.firstOrNull(),
                freeMinutesLeft = free,
                agenda = agenda,
            )
        }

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
    }
}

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
