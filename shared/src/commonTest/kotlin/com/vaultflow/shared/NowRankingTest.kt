package com.vaultflow.shared

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.NightVerdict
import com.vaultflow.shared.store.NowBlock
import com.vaultflow.shared.store.NowRanking
import com.vaultflow.shared.ui.ItemUiModel
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** QA §3 Now ranking (pure) + QA §5 night verdict. Synthetic items, fixed clock (Fri 2026-12-25 15:00 IST). */
class NowRankingTest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))
    private val now = ist(25, 15)
    private fun item(id: String, due: Long? = null, upd: Long = ist(25, 9), prio: Int = 0, kind: String = "task", status: String = "open") =
        ItemUiModel(id, kind, id, "", due, upd, listOf(CapSource.USER), status = status, priority = prio)

    @Test
    fun tiersAreOverdueTodayBlockPriorityRecent() {
        val items = listOf(
            item("recent-old", upd = ist(24, 9)),
            item("recent-new", upd = ist(25, 14)),
            item("prio", prio = 3),
            item("block-next"),
            item("today-late", due = ist(25, 21)),
            item("today-soon", due = ist(25, 16)),
            item("overdue-new", due = ist(25, 14)),
            item("overdue-old", due = ist(24, 10)),
        )
        val blocks = listOf(NowBlock("block-next", ist(25, 16), ist(25, 17)), NowBlock("block-done", ist(25, 9), ist(25, 10)))
        val out = NowRanking.rank(items, blocks, now, cap = 10)
        assertEquals(
            listOf("overdue-old", "overdue-new", "today-soon", "today-late", "block-next", "prio", "recent-new", "recent-old"),
            out.items.map { it.id },
        )
        assertEquals(0, out.moreCount)
    }

    @Test
    fun capsAtSevenAndCountsTheRest() {
        val items = (1..20).map { item("t$it", upd = ist(25, 9) + it * 60_000L) }
        val out = NowRanking.rank(items, emptyList(), now)
        assertEquals(NowRanking.CAP, out.items.size)
        assertEquals(13, out.moreCount)
        assertEquals("t20", out.items.first().id) // newest first within "recent"
    }

    @Test
    fun excludesDoneNotesAndLaterDays() {
        val items = listOf(
            item("done", status = "done"),
            item("note", kind = "note"),
            item("next-week", due = ist(30, 10)),
            item("keep"),
        )
        assertEquals(listOf("keep"), NowRanking.rank(items, emptyList(), now).items.map { it.id })
    }

    @Test
    fun currentBlockBeatsNextBlockAndLaterDayTaskInBlockIsKept() {
        val items = listOf(item("next"), item("current", due = ist(27, 10)))
        val blocks = listOf(NowBlock("next", ist(25, 16), ist(25, 17)), NowBlock("current", ist(25, 14, 30), ist(25, 15, 30)))
        assertEquals(listOf("current", "next"), NowRanking.rank(items, blocks, now).items.map { it.id })
    }

    @Test
    fun nightVerdictIsPartialWhileStepsAreMissing() {
        val partial = NightVerdict.of(true, mapOf("A1" to "done", "F" to "not_implemented", "A2" to "unavailable"))
        assertEquals(NightVerdict.PARTIAL, partial.label)
        assertEquals(listOf("A2:unavailable", "F:not_implemented"), partial.missingSteps)
        assertEquals(NightVerdict.PASS, NightVerdict.of(true, mapOf("A1" to "done")).label)
        assertEquals(NightVerdict.FAIL, NightVerdict.of(false, mapOf("A1" to "done", "F" to "not_implemented")).label)
        assertTrue(NightVerdict.of(true, emptyMap()).missingSteps.isEmpty())
    }
}
