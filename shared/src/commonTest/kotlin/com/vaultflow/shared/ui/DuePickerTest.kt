package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.Month
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P0-1: the task editor's date / time picker maths (IST display, UTC ms out). 2026-12-25 is a Friday. */
class DuePickerTest {
    private fun ist(day: Int, h: Int, m: Int = 0, month: Int = 12, year: Int = 2026) = IstTime.toEpochMs(LocalDateTime(year, month, day, h, m))

    @Test
    fun quickChipsResolveToIstDays() {
        val fri = ist(25, 8)
        assertEquals(LocalDate(2026, 12, 25), DuePicker.quickDate(DuePicker.Quick.TODAY, fri))
        assertEquals(LocalDate(2026, 12, 26), DuePicker.quickDate(DuePicker.Quick.TOMORROW, fri))
        assertEquals(LocalDate(2026, 12, 26), DuePicker.quickDate(DuePicker.Quick.WEEKEND, fri), "Friday → coming Saturday")
        assertEquals(LocalDate(2026, 12, 28), DuePicker.quickDate(DuePicker.Quick.NEXT_WEEK, fri), "next Monday")
        assertNull(DuePicker.quickDate(DuePicker.Quick.NONE, fri))
        assertEquals(LocalDate(2026, 12, 27), DuePicker.quickDate(DuePicker.Quick.WEEKEND, ist(27, 10)), "Sunday is already the weekend")
        assertEquals(LocalDate(2027, 1, 4), DuePicker.quickDate(DuePicker.Quick.NEXT_WEEK, ist(28, 10)), "Monday → the Monday after")
        // IST, not UTC: 00:30 IST on the 26th is still the 25th in UTC, but "Today" is the 26th.
        assertEquals(LocalDate(2026, 12, 26), DuePicker.quickDate(DuePicker.Quick.TODAY, ist(26, 0, 30)))
    }

    @Test
    fun quickChipsCombineWithTimeChipsIntoUtcMs() {
        val fri = ist(25, 8)
        val tomorrowMorning = DuePicker.toEpochMs(DuePicker.quickDate(DuePicker.Quick.TOMORROW, fri)!!, DuePicker.MORNING_MIN)
        assertEquals(ist(26, 9), tomorrowMorning)
        assertEquals(ist(25, 18), DuePicker.toEpochMs(LocalDate(2026, 12, 25), DuePicker.EVENING_MIN))
        assertEquals(ist(25, 14), DuePicker.toEpochMs(LocalDate(2026, 12, 25), DuePicker.AFTERNOON_MIN))
        assertEquals(LocalDate(2026, 12, 26) to 9 * 60, DuePicker.fromEpochMs(tomorrowMorning))
        // A minute out of range is clamped inside the same day: the picker can never roll into another date.
        assertEquals(ist(25, 23, 59), DuePicker.toEpochMs(LocalDate(2026, 12, 25), 5000))
        assertEquals(ist(25, 0, 0), DuePicker.toEpochMs(LocalDate(2026, 12, 25), -10))
        assertEquals(DuePicker.Quick.TOMORROW, DuePicker.quickFor(LocalDate(2026, 12, 26), fri), "Saturday is Tomorrow first")
        assertEquals(DuePicker.Quick.NEXT_WEEK, DuePicker.quickFor(LocalDate(2026, 12, 28), fri))
        assertEquals(DuePicker.Quick.NONE, DuePicker.quickFor(null, fri))
        assertNull(DuePicker.quickFor(LocalDate(2027, 2, 3), fri))
    }

    @Test
    fun defaultTimeIsEveningTodayAndMorningLater() {
        assertEquals(DuePicker.EVENING_MIN, DuePicker.defaultMinute(LocalDate(2026, 12, 25), ist(25, 8)))
        assertEquals(DuePicker.MORNING_MIN, DuePicker.defaultMinute(LocalDate(2026, 12, 26), ist(25, 8)))
        assertEquals(19 * 60 + 30, DuePicker.defaultMinute(LocalDate(2026, 12, 25), ist(25, 19, 10)), "after 18:00 → the next half hour")
        assertEquals(23 * 60 + 59, DuePicker.defaultMinute(LocalDate(2026, 12, 25), ist(25, 23, 50)))
    }

    @Test
    fun monthGridStartsOnMondayAndPadsWholeWeeks() {
        val dec = DuePicker.monthGrid(2026, Month.DECEMBER) // 1 Dec 2026 is a Tuesday
        assertEquals(0, dec.size % 7)
        assertNull(dec[0])
        assertEquals(LocalDate(2026, 12, 1), dec[1])
        assertEquals(31, dec.count { it != null })
        assertEquals(LocalDate(2026, 12, 31), dec.filterNotNull().last())
        val feb28 = DuePicker.monthGrid(2027, Month.FEBRUARY) // 1 Feb 2027 is a Monday, 28 days → exactly 4 weeks
        assertEquals(28, feb28.size)
        assertEquals(LocalDate(2027, 2, 1), feb28[0])
        assertEquals(29, DuePicker.daysIn(2028, Month.FEBRUARY))
        assertEquals(28, DuePicker.daysIn(2027, Month.FEBRUARY))
        for (m in Month.entries) {
            val g = DuePicker.monthGrid(2026, m)
            assertTrue(g.size in 28..42 && g.size % 7 == 0, "$m")
            assertEquals(DuePicker.daysIn(2026, m), g.count { it != null })
        }
    }

    @Test
    fun monthNavigationAndTimeParsing() {
        assertEquals(2027 to Month.JANUARY, DuePicker.shiftMonth(2026, Month.DECEMBER, 1))
        assertEquals(2025 to Month.DECEMBER, DuePicker.shiftMonth(2026, Month.JANUARY, -1))
        assertEquals(2024 to Month.NOVEMBER, DuePicker.shiftMonth(2026, Month.JANUARY, -14))
        assertEquals(7 * 60 + 30, DuePicker.parseTime("07:30"))
        assertEquals(7 * 60 + 30, DuePicker.parseTime("7:30"))
        assertNull(DuePicker.parseTime("25:00"))
        assertNull(DuePicker.parseTime("7:5"))
        assertNull(DuePicker.parseTime("noon"))
        assertEquals("09:05", DuePicker.formatMinute(9 * 60 + 5))
    }

    @Test
    fun capturesWithoutPriorityShowNormal() {
        assertEquals(2, priorityChoice(0))
        assertEquals(1, priorityChoice(1))
        assertEquals(3, priorityChoice(3))
        assertEquals(3, priorityChoice(7))
    }
}
