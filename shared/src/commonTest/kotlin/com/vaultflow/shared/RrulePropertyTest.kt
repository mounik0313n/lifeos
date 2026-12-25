package com.vaultflow.shared

import com.vaultflow.shared.engines.Rrule
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Audit fix 2026-12-25: INTERVAL / COUNT / UNTIL / MONTHLY / YEARLY, all in IST (synthetic dates). */
class RrulePropertyTest {
    private fun ist(y: Int, m: Int, d: Int, h: Int = 9, min: Int = 0) = IstTime.toEpochMs(LocalDateTime(LocalDate(y, m, d), LocalTime(h, min)))
    private fun local(ms: Long) = IstTime.toLocalDateTime(ms)

    @Test
    fun goldenCases() {
        val a = ist(2027, 1, 4) // Monday 09:00 IST
        assertEquals(ist(2027, 1, 6), Rrule.nextOccurrence("FREQ=DAILY;INTERVAL=2", a, a))
        assertEquals(ist(2027, 1, 18), Rrule.nextOccurrence("FREQ=WEEKLY;INTERVAL=2", a, a))
        // Bi-weekly Mon+Wed: Wed of week 0, then Mon of week 2.
        assertEquals(ist(2027, 1, 6), Rrule.nextOccurrence("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE", a, a))
        assertEquals(ist(2027, 1, 18), Rrule.nextOccurrence("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE", ist(2027, 1, 6), ist(2027, 1, 6)))
        // Monthly on the 31st skips months without one.
        assertEquals(ist(2027, 3, 31), Rrule.nextOccurrence("FREQ=MONTHLY", ist(2027, 1, 31), ist(2027, 1, 31)))
        assertEquals(ist(2027, 4, 4), Rrule.nextOccurrence("FREQ=MONTHLY;INTERVAL=3", a, a))
        // Yearly on 29 Feb: next leap year.
        assertEquals(ist(2032, 2, 29), Rrule.nextOccurrence("FREQ=YEARLY", ist(2028, 2, 29), ist(2028, 2, 29)))
        // UNTIL (date = end of that IST day; Z = UTC).
        assertEquals(ist(2027, 1, 5), Rrule.nextOccurrence("FREQ=DAILY;UNTIL=20270105", a, a))
        assertNull(Rrule.nextOccurrence("FREQ=DAILY;UNTIL=20270105", ist(2027, 1, 5), ist(2027, 1, 5)))
        assertEquals(ist(2027, 1, 5), Rrule.nextOccurrence("FREQ=DAILY;UNTIL=20270105T033000Z", a, a), "UNTIL is inclusive (RFC 5545)")
        assertNull(Rrule.nextOccurrence("FREQ=DAILY;UNTIL=20270105T032959Z", a, a)) // 5 Jan 09:00 IST = 03:30Z, one second after UNTIL
        // COUNT counts from the anchor inclusive; the stored rule is decremented.
        val adv = assertNotNull(Rrule.advance("FREQ=DAILY;COUNT=3", a, a))
        assertEquals("FREQ=DAILY;COUNT=2", adv.rrule)
        val adv2 = assertNotNull(Rrule.advance(adv.rrule, adv.nextMs, adv.nextMs))
        assertEquals("FREQ=DAILY;COUNT=1", adv2.rrule)
        assertNull(Rrule.advance(adv2.rrule, adv2.nextMs, adv2.nextMs), "COUNT exhausted")
        // Missed occurrences while off consume COUNT too.
        assertNull(Rrule.advance("FREQ=DAILY;COUNT=3", a, ist(2027, 1, 7)))
        // Malformed → null, never throws.
        for (bad in listOf("FREQ=HOURLY", "FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;COUNT=x", "FREQ=WEEKLY;BYDAY=XX", "garbage", "FREQ=DAILY;UNTIL=2027")) {
            assertNull(Rrule.nextOccurrence(bad, a, a), bad)
        }
    }

    @Test
    fun randomRulesKeepInvariants() {
        val rng = Random(2026122511L)
        val days = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
        repeat(2000) {
            val anchor = ist(2027, 1 + rng.nextInt(12), 1 + rng.nextInt(28), rng.nextInt(24), rng.nextInt(60))
            val freq = listOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY").random(rng)
            val interval = 1 + rng.nextInt(4)
            val byDay = if (freq == "WEEKLY" && rng.nextBoolean()) days.shuffled(rng).take(1 + rng.nextInt(3)) else emptyList()
            val rule = buildString {
                append("FREQ=$freq;INTERVAL=$interval")
                if (byDay.isNotEmpty()) append(";BYDAY=${byDay.joinToString(",")}")
            }
            val now = anchor + rng.nextLong(0, 400L * 86_400_000L)
            val next = assertNotNull(Rrule.nextOccurrence(rule, anchor, now), rule)
            assertTrue(next > now, "next must be strictly after now ($rule)")
            // Same IST wall-clock time as the anchor.
            assertEquals(local(anchor).time, local(next).time, rule)
            when (freq) {
                "DAILY" -> assertEquals(0, (local(anchor).date.toEpochDays() - local(next).date.toEpochDays()).toInt().mod(interval), rule)
                "WEEKLY" -> {
                    if (byDay.isEmpty()) assertEquals(0, (local(next).date.toEpochDays() - local(anchor).date.toEpochDays()).toInt().mod(7 * interval), rule)
                    else assertTrue(local(next).date.dayOfWeek in byDay.map { tok -> DayOfWeek.entries.first { it.name.startsWith(tok) } }, rule)
                }
                "MONTHLY" -> {
                    assertEquals(local(anchor).date.day, local(next).date.day, rule)
                    val months = (local(next).date.year - local(anchor).date.year) * 12 + (local(next).date.month.ordinal - local(anchor).date.month.ordinal)
                    assertEquals(0, months.mod(interval), rule)
                }
                else -> {
                    assertEquals(local(anchor).date.month, local(next).date.month, rule)
                    assertEquals(0, (local(next).date.year - local(anchor).date.year).mod(interval), rule)
                }
            }
            // No occurrence is skipped: advancing from the previous valid occurrence never jumps past `next`.
            val fromAnchor = assertNotNull(Rrule.nextOccurrence(rule, anchor, anchor))
            assertTrue(fromAnchor <= next, rule)
            // COUNT=1 never yields a next occurrence; UNTIL before the next one ends the series.
            assertNull(Rrule.nextOccurrence("$rule;COUNT=1", anchor, now), rule)
            assertNull(Rrule.nextOccurrence("$rule;UNTIL=20260101", anchor, anchor), rule)
        }
    }
}
