package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** One row of the Plan agenda: a plan block ([blockId]) or a fixed calendar event ([fixedId]). */
data class AgendaRow(
    val id: String,
    val title: String,
    val startAt: Long,
    val endAt: Long,
    val blockId: String? = null,
    val fixedId: String? = null,
    /** planned / started / done / skipped; null for fixed events. */
    val status: String? = null,
    val locked: Boolean = false,
    val kind: String = "task",
    val overdue: Boolean = false,
    /** The current block (solid accent). Fixed events are never "now" (they stay outlined). */
    val isNow: Boolean = false,
) {
    val done: Boolean get() = status == "done" || status == "skipped"
    val fixed: Boolean get() = fixedId != null
    val minutes: Int get() = ((endAt - startAt) / 60_000L).toInt()
}

/**
 * The agenda view: [rows] from the current IST hour to the end of the day; [earlier] = rows that ended before this
 * hour (collapsed as "Earlier · N done"); [nowLineBefore] = index in [rows] where the "now" line goes (null = no line:
 * a current block is already solid accent, or there is no clock).
 */
data class PlanAgendaView(val earlier: List<AgendaRow>, val rows: List<AgendaRow>, val nowLineBefore: Int?) {
    val earlierDone: Int get() = earlier.count { it.done }
    val earlierOpen: Int get() = earlier.size - earlierDone
}

/** Pure agenda windowing for Plan (owner 2026-12-26 declutter: "What does my day look like?"). Display only. */
object PlanAgenda {
    fun rows(plan: PlanUiState, nowMs: Long?): List<AgendaRow> {
        val blocks = plan.blocks.map { b ->
            val done = b.status == "done" || b.status == "skipped"
            AgendaRow(
                b.id, b.title.ifEmpty { "(untitled)" }, b.startAt, b.endAt, blockId = b.id, status = b.status, locked = b.locked, kind = b.kind, overdue = b.overdue,
                isNow = !done && (b.status == "started" || (nowMs != null && nowMs in b.startAt until b.endAt)),
            )
        }
        val fixed = plan.fixedEvents.map { AgendaRow("fixed:" + it.id, it.title, it.startAt, it.endAt, fixedId = it.id, kind = "event") }
        return (blocks + fixed).sortedWith(compareBy<AgendaRow> { it.startAt }.thenBy { it.id })
    }

    /** Start of the IST hour of [nowMs]. */
    fun hourStart(nowMs: Long): Long {
        val t = IstTime.toLocalDateTime(nowMs)
        return IstTime.toEpochMs(LocalDateTime(t.date, LocalTime(t.hour, 0)))
    }

    fun view(plan: PlanUiState, nowMs: Long?): PlanAgendaView {
        val all = rows(plan, nowMs)
        if (nowMs == null) return PlanAgendaView(emptyList(), all, null)
        val cutoff = hourStart(nowMs)
        val (earlier, rest) = all.partition { it.endAt <= cutoff && !it.isNow }
        val inDay = plan.dayEndMs <= plan.dayStartMs || nowMs in plan.dayStartMs..plan.dayEndMs
        val line = if (rest.any { it.isNow } || !inDay) null else rest.indexOfFirst { it.startAt >= nowMs }.let { if (it < 0) rest.size else it }
        return PlanAgendaView(earlier, rest, line)
    }
}
