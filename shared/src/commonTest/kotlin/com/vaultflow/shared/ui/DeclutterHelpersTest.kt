package com.vaultflow.shared.ui

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure helpers behind the 2026-12-26 declutter (synthetic data): Plan agenda windowing, Inbox sections, Ask summary. */
class DeclutterHelpersTest {
    private val day = LocalDate(2026, 12, 25)
    private fun at(h: Int, m: Int = 0, d: LocalDate = day) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    private val plan = PlanUiState(
        dayStartMs = at(6, 30),
        dayEndMs = at(22, 30),
        blocks = listOf(
            PlanBlockUiModel("b1", "i1", "Gym", at(7), at(8), false, status = "done"),
            PlanBlockUiModel("b2", "i2", "Email", at(9), at(9, 30), false, status = "done"),
            PlanBlockUiModel("b3", "i3", "Call", at(10), at(10, 15), false), // missed, still planned
            PlanBlockUiModel("b4", "i4", "Write", at(13, 45), at(15, 15), true, status = "started"),
            PlanBlockUiModel("b5", "i5", "Invoice", at(16), at(16, 30), false),
        ),
        fixedEvents = listOf(FixedEventUiModel("f1", "Lunch", at(13, 30), at(14, 15))),
    )

    @Test
    fun agendaShowsFromTheCurrentHourWithEarlierCollapsed() {
        val v = PlanAgenda.view(plan, at(14, 10))
        assertEquals(listOf("b1", "b2", "b3"), v.earlier.map { it.id }, "ended before 14:00")
        assertEquals(2, v.earlierDone)
        assertEquals(1, v.earlierOpen)
        assertEquals(listOf("fixed:f1", "b4", "b5"), v.rows.map { it.id }, "lunch ends 14:15, after 14:00 → still shown")
        assertTrue(v.rows[1].isNow && v.rows[1].locked)
        assertTrue(v.rows[0].fixed && !v.rows[0].isNow, "fixed events are outlined, never the solid current row")
        assertNull(v.nowLineBefore, "a current block is already solid: no extra now line")
        assertEquals(90, v.rows[1].minutes)
    }

    @Test
    fun nowLineSitsBeforeTheFirstRowAheadWhenNothingIsCurrent() {
        val v = PlanAgenda.view(plan, at(15, 40)) // b4 started → still current
        assertNull(v.nowLineBefore)
        val idle = PlanAgenda.view(plan.copy(blocks = plan.blocks.map { if (it.id == "b4") it.copy(status = "done") else it }), at(15, 40))
        assertEquals(listOf("b4", "b5"), idle.rows.map { it.id }, "15:00 hour: b4 ends 15:15")
        assertEquals(1, idle.nowLineBefore, "the line goes before Invoice (16:00)")
        val noClock = PlanAgenda.view(plan, null)
        assertEquals(6, noClock.rows.size)
        assertTrue(noClock.earlier.isEmpty())
        assertEquals(at(14), PlanAgenda.hourStart(at(14, 59)), "IST hour (UTC+5:30)")
    }

    private fun item(id: String, due: Long?, status: String = "open", priority: Int = 0) =
        ItemUiModel(id, "task", "Synthetic $id", "", due, 0L, listOf(CapSource.USER), status = status, priority = priority)

    @Test
    fun inboxSectionsPutOverdueFirstInsideToday() {
        val now = at(12)
        val items = listOf(
            item("later", at(17)),
            item("someday", null),
            item("tomorrow", at(10, d = LocalDate(2026, 12, 26))),
            item("overdue2", at(11)),
            item("overdue1", at(9, d = LocalDate(2026, 12, 24))),
            item("done", at(8), status = "done"),
            item("next-week", at(9, d = LocalDate(2027, 1, 4))),
        )
        val s = inboxSections(items, now).toMap()
        assertEquals(listOf(InboxSection.TODAY, InboxSection.UPCOMING, InboxSection.SOMEDAY, InboxSection.DONE), inboxSections(items, now).map { it.first })
        assertEquals(listOf("overdue1", "overdue2", "later"), s.getValue(InboxSection.TODAY).map { it.id })
        assertEquals(listOf("tomorrow", "next-week"), s.getValue(InboxSection.UPCOMING).map { it.id })
        assertEquals(listOf("someday"), s.getValue(InboxSection.SOMEDAY).map { it.id })
        assertEquals(listOf("done"), s.getValue(InboxSection.DONE).map { it.id })
        assertTrue(inboxSections(emptyList(), now).isEmpty())
    }

    private fun step(outcome: String) = AskStepUi("s", "create_item", outcome, "CREATE", listOf("USER"), "")

    @Test
    fun askSummaryCountsDoneWaitingAndFailed() {
        val s = AskSummary.of(listOf(step("auto-committed"), step("auto-committed"), step("queued for approval"), step("read"), step("denied")))
        assertEquals(AskStepSummary(done = 2, waiting = 1, failed = 1), s)
        assertEquals("2 done · 1 waits for your OK · 1 not done", AskSummary.label(s, UiLang.EN))
        assertTrue(AskSummary.of(listOf(step("read"))).isEmpty, "reads are not counted")
        assertEquals("1 done", AskSummary.label(AskSummary.of(listOf(step("auto-committed"))), UiLang.EN))
    }
}
