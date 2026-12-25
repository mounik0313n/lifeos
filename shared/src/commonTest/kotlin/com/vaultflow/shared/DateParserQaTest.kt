package com.vaultflow.shared

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA 2026-12-25 DateParser edge cases (docs/plans/desk-ux-fix.md §2). Default "now" = Fri 2026-12-25 18:00 IST.
 * Synthetic text only.
 */
class DateParserQaTest {
    private val parser = DateParser()
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))
    private val evening = ist(25, 18)

    private fun local(text: String, now: Long = evening): LocalDateTime =
        IstTime.toLocalDateTime(assertNotNull(parser.parse(text, now), "expected a date for '$text'").epochMs)

    // --- tonight + an hour ---
    @Test fun tonightAt8IsEightPmAndStripped() {
        val (title, r) = parser.parseAndStrip("Buy groceries tonight at 8", evening)
        assertEquals(LocalDateTime(2026, 12, 25, 20, 0), IstTime.toLocalDateTime(assertNotNull(r).epochMs))
        assertEquals("Buy groceries", title)
        assertTrue(r.hasExplicitTime)
    }
    @Test fun tonight8BajeIsEightPm() = assertEquals(LocalDateTime(2026, 12, 25, 20, 0), local("tonight 8 baje call mom"))
    @Test fun tonightAt930PmKeepsAmPm() = assertEquals(LocalDateTime(2026, 12, 25, 21, 30), local("tonight at 9:30pm stretch"))
    @Test fun tonightAloneIsNinePm() = assertEquals(LocalDateTime(2026, 12, 25, 21, 0), local("Read book tonight"))
    @Test fun tonightAfterNineIsEndOfDayDateOnly() {
        val r = assertNotNull(parser.parse("Read book tonight", ist(25, 22)))
        assertEquals(LocalDateTime(2026, 12, 25, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.hasExplicitTime)
        assertFalse(r.rolledForward)
    }
    @Test fun tomorrowEveningAt7IsPm() = assertEquals(LocalDateTime(2026, 12, 26, 19, 0), local("tomorrow evening at 7 dinner"))
    @Test fun kalSubahAt7StaysMorning() = assertEquals(LocalDateTime(2026, 12, 26, 7, 0), local("kal subah at 7 walk"))
    @Test fun tomorrowAt11IsMorning() = assertEquals(LocalDateTime(2026, 12, 26, 11, 0), local("tomorrow at 11 dentist"))

    // --- bare "at N" needs a day or part-of-day ---
    @Test fun bareAt8WithoutContextIsNoDate() = assertNull(parser.parse("Buy groceries at 8", evening))
    @Test fun atNPeopleIsNotATime() {
        val r = assertNotNull(parser.parse("tomorrow meet at 5 people from school", evening))
        assertFalse(r.hasExplicitTime, "'at 5 people' is a count")
    }

    // --- explicit time already past today → next occurrence, flagged ---
    @Test fun todayFivePmAtSixRollsToTomorrow() {
        val r = assertNotNull(parser.parse("call the bank today 5pm", evening))
        assertEquals(LocalDateTime(2026, 12, 26, 17, 0), IstTime.toLocalDateTime(r.epochMs))
        assertTrue(r.rolledForward)
        assertTrue(r.epochMs > evening)
    }
    @Test fun todaySevenPmAtSixStaysToday() {
        val r = assertNotNull(parser.parse("today 7pm gym", evening))
        assertEquals(LocalDateTime(2026, 12, 25, 19, 0), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.rolledForward)
    }
    @Test fun aaj5BajeAtSixRolls() {
        val r = assertNotNull(parser.parse("aaj 5 baje meeting", evening))
        assertEquals(LocalDateTime(2026, 12, 26, 17, 0), IstTime.toLocalDateTime(r.epochMs))
        assertTrue(r.rolledForward)
    }
    @Test fun explicitDateTodayPastTimeRolls() {
        val r = assertNotNull(parser.parse("submit 25/12 4pm", evening))
        assertTrue(r.epochMs > evening)
        assertTrue(r.rolledForward)
    }
    @Test fun todayDateOnlyIsNotRolled() {
        val r = assertNotNull(parser.parse("pay bill today", evening))
        assertEquals(LocalDateTime(2026, 12, 25, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.rolledForward)
    }

    // --- past-tense kal / yesterday → no date ---
    @Test fun kalKyaKiyaIsNoDate() = assertNull(parser.parse("kal kya kiya maine", ist(25, 10)))
    @Test fun kalGayaThaIsNoDate() = assertNull(parser.parse("kal market gaya tha", ist(25, 10)))
    @Test fun kalMeetingThiIsNoDate() = assertNull(parser.parse("kal meeting thi Rahul ke saath", ist(25, 10)))
    @Test fun yesterdayIsNoDate() = assertNull(parser.parse("yesterday at 5pm I called the bank", ist(25, 10)))
    @Test fun futureKalStillWorks() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), local("kal doctor ke paas jaana hai", ist(25, 10)))

    // --- kal said after midnight = the coming day ---
    @Test fun kal5BajeAt0030IsSameCalendarDay() = assertEquals(LocalDateTime(2026, 12, 26, 17, 0), local("kal 5 baje plumber", ist(26, 0, 30)))
    @Test fun kalAt0359IsSameCalendarDay() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), local("kal call clinic", ist(26, 3, 59)))
    @Test fun kalAt0400IsCalendarTomorrow() = assertEquals(LocalDateTime(2026, 12, 27, 23, 59), local("kal call clinic", ist(26, 4, 0)))
    @Test fun parsoAt0030IsShiftedToo() = assertEquals(LocalDateTime(2026, 12, 27, 23, 59), local("parso pick up parcel", ist(26, 0, 30)))
    @Test fun englishTomorrowAt0030StaysLiteral() = assertEquals(LocalDateTime(2026, 12, 27, 17, 0), local("tomorrow 5pm review", ist(26, 0, 30)))

    // --- notes keep their text ---
    @Test fun noteIsNotStripped() {
        val raw = "note: landlord said the geyser will be fixed by Jan 5 and rent stays the same"
        val (title, r) = parser.parseAndStrip(raw, evening)
        assertEquals(raw, title)
        assertNull(r)
    }
    @Test fun ideaIsNotStripped() {
        val (title, r) = parser.parseAndStrip("idea: weekend trek on saturday", evening)
        assertEquals("idea: weekend trek on saturday", title)
        assertNull(r)
    }

    // --- documented existing rule (owner decision): same weekday → next week ---
    @Test fun onFridaySaidOnFridayIsNextFriday() = assertEquals(LocalDateTime(2027, 1, 1, 23, 59), local("pay rent on friday"))
}
