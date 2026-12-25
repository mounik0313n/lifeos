package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.MorningPackBuilder
import com.vaultflow.shared.night.MorningPackKind
import com.vaultflow.shared.night.PackEntryKind
import com.vaultflow.shared.store.DbOpenFailedException
import com.vaultflow.shared.store.NowRanking
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA 2026-12-25 fixes end to end (docs/plans/desk-ux-fix.md): submitCapture → CaptureHandler → EventStore →
 * Projector → items/reminders → refreshState → uiState (ranked Now), and the Morning Pack over the real plan.
 * Only the clock is faked (2026-12-25 is a Friday). Synthetic text only.
 */
class DeskUxFixE2ETest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))

    private suspend fun runtime(node: String, clock: () -> Long): VaultFlowRuntime {
        val rt = VaultFlowRuntime(nodeId = node, ioDispatcher = Dispatchers.Unconfined, clockNowMs = clock, openDatabase = { createTestDatabase() })
        rt.start()
        rt.awaitReady()
        return rt
    }

    @Test
    fun noteKeepsDateTextAndGetsNoDueOrReminder() = runBlockingTest {
        val rt = runtime("n_uxnote1") { ist(25, 10) }
        val raw = "note: landlord said the geyser will be fixed by Jan 5 and rent stays the same"
        val h = rt.submitCapture(raw)
        val db = rt.awaitReady().database
        val row = db.vaultFlowQueries.selectItemById(h.itemId.value).executeAsOne()
        assertEquals("note", row.kind)
        assertEquals(raw, row.title)
        assertNull(row.due_at)
        assertTrue(db.vaultFlowQueries.selectActiveReminders().executeAsList().none { it.item_id == h.itemId.value })
        assertTrue(rt.uiState.value.nowItems.none { it.id == h.itemId.value }, "notes are not actions: not in Now")
        assertTrue(rt.uiState.value.inboxItems.any { it.id == h.itemId.value })
    }

    @Test
    fun pastTimeTodayRollsForwardWithAReminder() = runBlockingTest {
        val rt = runtime("n_uxpast1") { ist(25, 18) }
        val h = rt.submitCapture("call the bank today 5pm")
        val db = rt.awaitReady().database
        val row = db.vaultFlowQueries.selectItemById(h.itemId.value).executeAsOne()
        assertEquals(ist(26, 17), row.due_at)
        val rem = db.vaultFlowQueries.selectActiveReminders().executeAsList().single { it.item_id == h.itemId.value }
        assertEquals(ist(26, 17), rem.fire_at)
    }

    @Test
    fun pastTenseKalCreatesNoDueDate() = runBlockingTest {
        val rt = runtime("n_uxkal01") { ist(25, 10) }
        val h = rt.submitCapture("kal kya kiya maine")
        assertNull(rt.awaitReady().database.vaultFlowQueries.selectItemById(h.itemId.value).executeAsOne().due_at)
    }

    @Test
    fun nowIsRankedAndCappedWhileInboxKeepsEverything() = runBlockingTest {
        var now = ist(25, 18)
        val rt = runtime("n_uxnow01") { now }
        val fillers = (1..12).map {
            now += 1_000L // distinct updated_at so "newest first" is well-defined
            rt.submitCapture("filler task $it").itemId.value
        }
        val overdue = rt.submitCapture("submit form today 6:30pm").itemId.value
        val today = rt.submitCapture("pay rent today 9pm").itemId.value
        rt.submitCapture("note: wifi password is on the router")
        rt.submitCapture("renew insurance next friday")
        now = ist(25, 19) // the 18:30 task is now overdue
        rt.refreshStateAwait()
        val s = rt.uiState.value
        assertEquals(NowRanking.CAP, s.nowItems.size)
        assertEquals(listOf(overdue, today), s.nowItems.take(2).map { it.id })
        assertEquals(fillers.last(), s.nowItems[2].id, "then the newest undated task")
        assertEquals(14 - NowRanking.CAP, s.nowMoreCount, "12 fillers + overdue + today; note and next-week excluded")
        assertEquals(16, s.inboxItems.size)
    }

    @Test
    fun morningPackUsesTodaysCommittedPlanNotAStaleDraft() = runBlockingTest {
        var now = ist(25, 6, 20)
        val rt = runtime("n_uxpack1") { now }
        val db = rt.awaitReady().database
        val packs = MorningPackBuilder(db)
        // 06:20 dead-man lite pack, built before anything exists: "Nothing to plan yet".
        packs.build(IstTime.toLocalDateTime(now).date, MorningPackKind.LITE, now)
        assertTrue(packs.load(IstTime.toLocalDateTime(now).date, now)!!.entries.any { it.title == "Nothing to plan yet" })

        rt.submitCapture("Write weekly review")
        rt.submitCapture("Prepare slides for standup")
        now = ist(25, 15)
        rt.ensureTodayPlanned()
        val blocks = rt.uiState.value.plan.blocks
        assertTrue(blocks.isNotEmpty(), "plan has blocks")

        // The stored pack still says "Nothing to plan yet" — load() must show the live plan instead.
        val view = assertNotNull(packs.load(IstTime.toLocalDateTime(now).date, now))
        assertFalse(view.entries.any { it.title == "Nothing to plan yet" }, "${view.entries}")
        val planLines = view.entries.filter { it.kind == PackEntryKind.PLAN_TODAY }
        assertTrue(planLines.isNotEmpty())
        val ahead = blocks.filter { it.endAt > now }.map { it.title }
        assertEquals(ahead.take(MorningPackBuilder.MAX_BLOCKS), planLines.map { it.title })
        assertTrue(view.entries.none { it.kind == PackEntryKind.PLAN_PREVIEW })

        // A fresh lite build at 15:00 also uses the committed blocks, never a 06:30 draft.
        val rebuilt = packs.build(IstTime.toLocalDateTime(now).date, MorningPackKind.LITE, now)
        assertTrue(rebuilt.none { it.kind == PackEntryKind.PLAN_PREVIEW })
        assertTrue(rebuilt.any { it.kind == PackEntryKind.PLAN_TODAY })
        // And the runtime state shows the same live plan.
        rt.refreshStateAwait()
        rt.uiState.value.morningPack?.let { pack -> assertTrue(pack.entries.none { it.title == "Nothing to plan yet" }) }
    }

    @Test
    fun awaitReadyFailsFastWhenTheDbCannotOpen() = runBlockingTest {
        val rt = VaultFlowRuntime(
            nodeId = "n_uxfail1",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { ist(25, 10) },
            openDatabase = { error("simulated open failure") },
        )
        rt.start()
        val outcome = withTimeoutOrNull(5_000) { runCatching { rt.awaitReady() } }
        assertNotNull(outcome, "awaitReady() must not hang")
        assertTrue(outcome.exceptionOrNull() is DbOpenFailedException)
        assertNotNull(rt.uiState.value.dbError)
    }
}
