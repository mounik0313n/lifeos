package com.vaultflow.shared.ui.i18n

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.HumanFormat
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals

/** Friendly dates follow the UI language; digits stay Latin; English output is unchanged. */
class HumanFormatI18nTest {
    private val monday = LocalDate(2026, 12, 28)
    private fun ist(day: LocalDate, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(day, LocalTime(h, m)))
    private val now = ist(monday, 9)
    private val tomorrow10 = ist(LocalDate(2026, 12, 29), 10)
    private val today16 = ist(monday, 16)
    private val yesterday18 = ist(LocalDate(2026, 12, 27), 18)
    private val thursday = ist(LocalDate(2026, 12, 31), 23, 59) // date-only due

    @Test
    fun dueLabelsInAllThreeLanguages() {
        assertEquals("tomorrow 10:00", HumanFormat.due(tomorrow10, now))
        assertEquals("రేపు 10:00", HumanFormat.due(tomorrow10, now, UiLang.TE))
        assertEquals("कल 10:00", HumanFormat.due(tomorrow10, now, UiLang.HI))
        assertEquals("16:00", HumanFormat.due(today16, now, UiLang.TE), "today shows only the time")
        assertEquals("నిన్న 18:00", HumanFormat.due(yesterday18, now, UiLang.TE))
        assertEquals("గురు 31 డిసెంబర్", HumanFormat.due(thursday, now, UiLang.TE))
        assertEquals("गुरु 31 दिसंबर", HumanFormat.due(thursday, now, UiLang.HI))
        assertEquals("Thu 31 Dec", HumanFormat.due(thursday, now))
    }

    @Test
    fun overdueWord() {
        assertEquals("Overdue", HumanFormat.overdue())
        assertEquals("గడువు దాటింది", HumanFormat.overdue(UiLang.TE))
        assertEquals("समय निकल गया", HumanFormat.overdue(UiLang.HI))
    }

    @Test
    fun friendlyTodayTomorrowYesterday() {
        assertEquals("Today 4:00 PM", HumanFormat.friendly(today16, now))
        assertEquals("Tomorrow 10:00 AM", HumanFormat.friendly(tomorrow10, now))
        assertEquals("Yesterday 6:00 PM", HumanFormat.friendly(yesterday18, now))
        assertEquals("ఈరోజు 4:00 PM", HumanFormat.friendly(today16, now, UiLang.TE))
        assertEquals("రేపు 10:00 AM", HumanFormat.friendly(tomorrow10, now, UiLang.TE))
        assertEquals("आज 4:00 PM", HumanFormat.friendly(today16, now, UiLang.HI))
        assertEquals("बीता कल 6:00 PM", HumanFormat.friendly(yesterday18, now, UiLang.HI))
        assertEquals("गुरु 31 दिसंबर", HumanFormat.friendly(thursday, now, UiLang.HI))
    }

    @Test
    fun planDayAndLongDate() {
        assertEquals("Tomorrow", HumanFormat.friendlyDay("2026-12-29", now))
        assertEquals("రేపు", HumanFormat.friendlyDay("2026-12-29", now, UiLang.TE))
        assertEquals("शुक्र 1 जनवरी", HumanFormat.friendlyDay("2027-01-01", now, UiLang.HI))
        assertEquals("Monday, 28 December", HumanFormat.longDate(now))
        assertEquals("సోమవారం, 28 డిసెంబర్", HumanFormat.longDate(now, UiLang.TE))
        assertEquals("सोमवार, 28 दिसंबर", HumanFormat.longDate(now, UiLang.HI))
        assertEquals("today", HumanFormat.relativeDay(today16, now), "English relativeDay stays lower-case")
    }
}
