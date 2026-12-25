package com.vaultflow.shared.qa

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Desk QA reproductions (docs/qa/desk-qa-2026-12-25.md). QA-01..05 FAILED on main @ f7d426b and are fixed
 * (docs/plans/desk-ux-fix.md); they now run as regression tests. Synthetic text only.
 */
class DeskQaReproTest {
    private val ist: ZoneId = ZoneId.of("Asia/Kolkata")
    private val parser = DateParser()

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, ist).toInstant().toEpochMilli()

    private fun hourMinute(ms: Long): Pair<Int, Int> =
        java.time.Instant.ofEpochMilli(ms).atZone(ist).let { it.hour to it.minute }

    @Test
    fun tonightAt8IsEightPm() {
        val (title, r) = parser.parseAndStrip("Buy groceries tonight at 8", at(2026, 12, 25, 18, 0))
        assertNotNull(r)
        assertEquals(20 to 0, hourMinute(r.epochMs))
        assertEquals("Buy groceries", title)
    }

    @Test
    fun kalAsYesterdayIsNotADueDate() {
        assertNull(parser.parse("kal kya kiya maine", at(2026, 12, 25, 10, 0)))
    }

    @Test
    fun pastTimeTodayIsNotSilentlyAccepted() {
        val now = at(2026, 12, 25, 18, 0)
        val r = parser.parse("call the bank today 5pm", now)
        assertNotNull(r)
        assertTrue(r.epochMs > now, "explicit time today already passed: should roll forward or be flagged, got a past due")
    }

    @Test
    fun noteKeepsItsDateText() {
        val (title, _) = parser.parseAndStrip("note: landlord said the geyser will be fixed by Jan 5 and rent stays the same", at(2026, 12, 25, 10, 0))
        assertTrue(title.contains("Jan 5"), "title lost the date: '$title'")
    }

    @Test
    fun awaitReadyDoesNotHangWhenDbOpenFails() {
        val rt = VaultFlowRuntime(
            nodeId = "qadesk",
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { error("simulated open failure (locked / wrong key)") },
            appLabel = "DESK",
            deviceAffinity = "desk",
        )
        rt.start()
        val finished = runBlocking {
            withTimeoutOrNull(5_000) { runCatching { rt.awaitReady() } }
        }
        assertNotNull(finished, "awaitReady() still suspended 5 s after the DB open failed")
    }

    @Test
    fun kalAfterMidnightIsTheComingDay() {
        // Fixed (docs/plans/desk-ux-fix.md §2): before 04:00 IST, 'kal' = the day about to start (the 26th), as people say it.
        val r = parser.parse("kal 5 baje plumber", at(2026, 12, 26, 0, 30))
        assertNotNull(r)
        assertEquals(17 to 0, hourMinute(r.epochMs))
        assertEquals(26, java.time.Instant.ofEpochMilli(r.epochMs).atZone(ist).dayOfMonth)
        assertFalse(r.epochMs < at(2026, 12, 26, 0, 30))
    }
}
