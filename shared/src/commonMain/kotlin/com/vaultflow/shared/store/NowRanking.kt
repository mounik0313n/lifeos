package com.vaultflow.shared.store

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.ItemUiModel

/** A plan block as Now ranking sees it (item id + time window). */
data class NowBlock(val itemId: String?, val startAtMs: Long, val endAtMs: Long)

/** Ranked Now list: the first [NowRanking.CAP] actionable items plus how many more wait in Inbox. */
data class NowList(val items: List<ItemUiModel>, val moreCount: Int)

/**
 * "Now means now" (QA 2026-12-25, docs/plans/desk-ux-fix.md §3). Pure and deterministic: same inputs → same list.
 *
 * Candidates: not done, not a note (notes are reference, not actions), and not due on a LATER day
 * (those live in Inbox / Plan). Tiers, best first:
 * 1. overdue (due ≤ now), oldest due first
 * 2. due later today, soonest first
 * 3. linked to the current or the next plan block today, by block start
 * 4. high priority (≥ [HIGH_PRIORITY]), priority desc then newest
 * 5. everything else undated, newest first
 * Ties break by id so the order is stable.
 */
object NowRanking {
    const val CAP = 7
    const val HIGH_PRIORITY = 2

    fun rank(items: List<ItemUiModel>, blocks: List<NowBlock>, nowMs: Long, cap: Int = CAP): NowList {
        val today = IstTime.toLocalDateTime(nowMs).date
        fun dueToday(ms: Long) = IstTime.toLocalDateTime(ms).date == today
        // Current block (now inside it) first, then the next one that starts after now.
        val blockOrder = blocks.filter { it.itemId != null && it.endAtMs > nowMs }
            .sortedWith(compareBy<NowBlock> { if (it.startAtMs <= nowMs) 0 else 1 }.thenBy { it.startAtMs })
            .take(2)
        val blockRank = blockOrder.mapIndexed { i, b -> checkNotNull(b.itemId) to i }.toMap()

        data class Ranked(val item: ItemUiModel, val tier: Int, val k1: Long, val k2: Long)
        val ranked = items.asSequence()
            .filter { it.status != DayPlanService.STATUS_DONE && it.kind != KIND_NOTE }
            .mapNotNull { item ->
                val due = item.dueAt
                when {
                    due != null && due <= nowMs -> Ranked(item, 0, due, 0)
                    due != null && dueToday(due) -> Ranked(item, 1, due, 0)
                    item.id in blockRank -> Ranked(item, 2, blockRank.getValue(item.id).toLong(), 0)
                    due != null -> null // due on a later day: Inbox / Plan, not Now
                    item.priority >= HIGH_PRIORITY -> Ranked(item, 3, -item.priority.toLong(), -item.updatedAt)
                    else -> Ranked(item, 4, -item.updatedAt, 0)
                }
            }
            .sortedWith(compareBy<Ranked>({ it.tier }, { it.k1 }, { it.k2 }, { it.item.id }))
            .toList()
        return NowList(ranked.take(cap).map { it.item }, (ranked.size - cap).coerceAtLeast(0))
    }

    private const val KIND_NOTE = "note"
}
