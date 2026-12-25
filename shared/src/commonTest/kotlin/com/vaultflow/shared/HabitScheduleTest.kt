package com.vaultflow.shared

import com.vaultflow.shared.engines.HabitSchedule
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HabitScheduleTest {
    private val fri = LocalDate(2026, 12, 25) // Friday
    private val sat = LocalDate(2026, 12, 26)
    private val mon = LocalDate(2026, 12, 28)

    @Test
    fun parsesDailyWeekdaysAndDayLists() {
        assertEquals(7, HabitSchedule.parse("daily")!!.size)
        assertEquals(5, HabitSchedule.parse(" Weekdays ")!!.size)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), HabitSchedule.parse("mon, wed,FRI"))
        assertNull(HabitSchedule.parse(""))
        assertNull(HabitSchedule.parse("everyday"))
        assertNull(HabitSchedule.parse("mon,funday"))
        assertEquals("mon,wed,fri", HabitSchedule.normalize("fri,mon,wed"))
        assertEquals("weekdays", HabitSchedule.normalize("WEEKDAYS"))
        assertNull(HabitSchedule.normalize("sometimes"))
    }

    @Test
    fun matchesByIstWeekday() {
        assertEquals(DayOfWeek.FRIDAY, fri.dayOfWeek)
        assertTrue(HabitSchedule.matches("weekdays", fri))
        assertFalse(HabitSchedule.matches("weekdays", sat))
        assertTrue(HabitSchedule.matches("sat,sun", sat))
        assertTrue(HabitSchedule.matches("daily", sat))
        assertFalse(HabitSchedule.matches("bogus", fri))
    }

    @Test
    fun streakCountsConsecutiveScheduledDaysAndSkipsUnscheduled() {
        val d = { day: Int -> LocalDate(2026, 12, day) }
        // Daily, done 22..25 → 4.
        assertEquals(4, HabitSchedule.streak("daily", setOf(d(22), d(23), d(24), d(25)), fri))
        // Today not done yet → counts from yesterday; a gap breaks it.
        assertEquals(2, HabitSchedule.streak("daily", setOf(d(23), d(24), d(20)), fri))
        // Yesterday missed → 0.
        assertEquals(0, HabitSchedule.streak("daily", setOf(d(22), d(23)), fri))
        // Weekdays: Mon 28 done, weekend unscheduled, Fri 25 + Thu 24 done → 3 on Monday.
        assertEquals(3, HabitSchedule.streak("weekdays", setOf(d(24), d(25), d(28)), mon))
        // mon,wed,fri: Fri 25 + Wed 23 + Mon 21 → 3; Tue/Thu don't break it.
        assertEquals(3, HabitSchedule.streak("mon,wed,fri", setOf(d(21), d(23), d(25)), fri))
        assertEquals(0, HabitSchedule.streak("bogus", setOf(d(25)), fri))
    }
}
