package com.vaultflow.shared.memory

import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus

/**
 * Memory rows offered to the Planner context (ARCHITECTURE §5 [2], §12): recent active episodes and
 * active facts, each with its OWN caps. They are only candidates: `PlannerContextBuilder.build` keeps a
 * row only when its provenance is entirely USER, so anything summarized by the Reader (`READER:*`) or
 * derived from a note / notification / OCR never reaches the Planner prompt (§20 laundering).
 */
object MemoryContextRows {
    const val EPISODE_DAYS = 14
    const val MAX_ROWS = 20

    fun rows(database: VaultFlowDatabase, nowMs: Long): List<ContextRow> {
        val m = database.memoryQueries
        val since = IstTime.toLocalDateTime(nowMs).date.plus(DatePeriod(days = -EPISODE_DAYS)).toString()
        val episodes = m.selectActiveEpisodesSinceDay(since).executeAsList().sortedByDescending { it.day }.take(MAX_ROWS).map {
            ContextRow(it.id, it.summary, EventCodec.decodeCaps(it.caps).toSet(), kind = "episode", detail = it.day)
        }
        val facts = m.selectActiveFacts().executeAsList().take(MAX_ROWS).map {
            ContextRow(it.id, "${it.subject} ${it.predicate} ${it.object_}", EventCodec.decodeCaps(it.caps).toSet(), kind = "fact")
        }
        return episodes + facts
    }
}
