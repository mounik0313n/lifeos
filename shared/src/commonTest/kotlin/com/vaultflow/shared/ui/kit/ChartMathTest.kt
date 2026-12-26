package com.vaultflow.shared.ui.kit

import com.vaultflow.shared.health.HealthDashMath
import com.vaultflow.shared.health.HealthDayStat
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChartMathTest {
    @Test fun fractionClampsAndHandlesMissingGoal() {
        assertEquals(0.5f, ChartMath.fraction(4000.0, 8000.0))
        assertEquals(1f, ChartMath.fraction(12000.0, 8000.0))
        assertEquals(0f, ChartMath.fraction(-5.0, 8000.0))
        assertEquals(0f, ChartMath.fraction(100.0, null))
        assertEquals(0f, ChartMath.fraction(100.0, 0.0))
        assertEquals(0f, ChartMath.fraction(null, 10.0))
    }

    @Test fun percentClamping() {
        assertEquals(0, ChartMath.clampPercent(-3))
        assertEquals(100, ChartMath.clampPercent(140))
        assertEquals(0, ChartMath.clampPercent(null))
        assertEquals(63, ChartMath.percent(5, 8))
        assertEquals(0, ChartMath.percent(3, 0))
        assertEquals(100, ChartMath.percent(9, 8))
    }

    @Test fun barScalingUsesGoalWhenLarger() {
        assertEquals(listOf(0.25f, 0.5f, 0f), ChartMath.barHeights(listOf(2.0, 4.0, null), goal = 8.0))
        assertEquals(listOf(0.5f, 1f), ChartMath.barHeights(listOf(2.0, 4.0)))
        assertEquals(listOf(0f, 0f), ChartMath.barHeights(listOf(null, 0.0)))
    }

    @Test fun hitIndexAndGrid() {
        assertEquals(0, ChartMath.hitIndex(5f, 70f, 7))
        assertEquals(6, ChartMath.hitIndex(70f, 70f, 7))
        assertNull(ChartMath.hitIndex(-1f, 70f, 7))
        assertNull(ChartMath.hitIndex(5f, 70f, 0))
        assertEquals(1, ChartMath.gridColumns(320f, 280f, 3)) // phone portrait
        assertEquals(2, ChartMath.gridColumns(700f, 280f, 3)) // wide phone / tablet
        assertEquals(3, ChartMath.gridColumns(1000f, 280f, 3)) // Desk
        assertEquals(1, ChartMath.gridColumns(100f, 280f, 3))
        assertEquals(1, ChartMath.labelEvery(7))
        assertEquals(5, ChartMath.labelEvery(30))
        assertEquals("7,420", ChartMath.group(7420))
        assertEquals("1,234,567", ChartMath.group(1_234_567))
        assertEquals("950", ChartMath.group(950))
    }

    @Test fun dayAndHourBucketingInIst() {
        val end = LocalDate(2026, 12, 26)
        fun at(d: LocalDate, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))
        val entries = listOf(
            at(end, 0, 10) to 10, // just after IST midnight: today, not yesterday (UTC would say the 25th)
            at(LocalDate(2026, 12, 25), 23, 50) to 5,
            at(LocalDate(2026, 12, 20), 9) to 30,
            at(LocalDate(2026, 12, 19), 9) to 99, // outside the 7-day window
        )
        assertEquals(listOf(30, 0, 0, 0, 0, 5, 10), HealthDashMath.daily(entries, end, 7))
        val hourly = HealthDashMath.hourly(entries, end)
        assertEquals(24, hourly.size)
        assertEquals(10, hourly[0])
        assertEquals(10, hourly.sum())
    }

    @Test fun periodSummaryAveragesDaysWithData() {
        val days = (1..30).map { i -> HealthDayStat("2026-12-" + i.toString().padStart(2, '0'), steps = if (i > 23) 7000L + i else null, loggedMin = if (i == 30) 20 else 0, water = if (i % 2 == 0) 4 else 0) }
        val day = HealthDashMath.summarize(days, Period.DAY)
        assertEquals(7030.0, day.steps)
        assertEquals(20.0, day.activeMin)
        assertEquals(4.0, day.water)
        val week = HealthDashMath.summarize(days, Period.WEEK)
        assertEquals((7024..7030).average(), week.steps)
        assertEquals(4.0, week.water) // only days with water count
        assertNull(HealthDashMath.summarize(days, Period.MONTH).sleepMin)
        assertEquals(7, HealthDashMath.window(days, Period.WEEK).size)
    }
}
