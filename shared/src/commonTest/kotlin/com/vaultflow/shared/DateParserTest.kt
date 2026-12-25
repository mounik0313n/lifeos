package com.vaultflow.shared

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.capture.DateParserConfig
import com.vaultflow.shared.model.IstTime
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic unit tests for [DateParser] in Asia/Kolkata with a fixed "now":
 * Thursday, 2026-12-24 14:00:00 IST (08:30:00 UTC).
 *
 * All task text is strictly synthetic.
 */
class DateParserTest {
    private val ist = IstTime.OFFSET
    private val fixedNow: Long = LocalDateTime(2026, 12, 24, 14, 0, 0).toInstant(ist).toEpochMilliseconds()
    private val parser = DateParser()

    private fun parseLocal(text: String, nowMs: Long = fixedNow, p: DateParser = parser): LocalDateTime {
        val result = assertNotNull(p.parse(text, nowMs), "Expected date match for: '$text'")
        return IstTime.toLocalDateTime(result.epochMs)
    }

    private fun assertNoMatch(text: String, nowMs: Long = fixedNow, p: DateParser = parser) {
        assertNull(p.parse(text, nowMs), "Expected NO date match for: '$text'")
    }

    // --- Relative days (English & Hinglish) ---
    @Test fun todayReturnsSameDateEndOfDay() {
        val r = assertNotNull(parser.parse("Pay utility bill today", fixedNow))
        assertEquals(LocalDateTime(2026, 12, 24, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.hasExplicitTime)
    }

    @Test fun aajReturnsSameDateEndOfDay() {
        val r = assertNotNull(parser.parse("Finish laundry aaj", fixedNow))
        assertEquals(LocalDateTime(2026, 12, 24, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.hasExplicitTime)
    }

    @Test fun tonightReturnsSameDate2100() {
        val r = assertNotNull(parser.parse("Read book tonight", fixedNow))
        assertEquals(LocalDateTime(2026, 12, 24, 21, 0), IstTime.toLocalDateTime(r.epochMs))
        assertTrue(r.hasExplicitTime)
    }

    @Test fun tomorrowReturnsNextDateEndOfDay() {
        val r = assertNotNull(parser.parse("Submit report tomorrow", fixedNow))
        assertEquals(LocalDateTime(2026, 12, 25, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.hasExplicitTime)
    }

    @Test fun tmrwAbbreviationWorks() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Send parcel tmrw"))
    @Test fun tmrAbbreviationWorks() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Send parcel tmr"))
    @Test fun kalReturnsTomorrowEndOfDay() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Buy vegetables kal"))
    @Test fun dayAfterTomorrowWorks() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), parseLocal("Clean room day after tomorrow"))
    @Test fun parsoReturnsPlusTwoDays() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), parseLocal("Pick up parcel parso"))
    @Test fun parsonVariantReturnsPlusTwoDays() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), parseLocal("Call plumber parson"))

    // --- Relative offsets ---
    @Test fun in15Mins() = assertEquals(LocalDateTime(2026, 12, 24, 14, 15), parseLocal("Check timer in 15 mins"))
    @Test fun in1Minute() = assertEquals(LocalDateTime(2026, 12, 24, 14, 1), parseLocal("Take pill in 1 minute"))
    @Test fun in45Min() = assertEquals(LocalDateTime(2026, 12, 24, 14, 45), parseLocal("Leave desk in 45 min"))
    @Test fun in2Hours() = assertEquals(LocalDateTime(2026, 12, 24, 16, 0), parseLocal("Stretch break in 2 hours"))
    @Test fun in1Hr() = assertEquals(LocalDateTime(2026, 12, 24, 15, 0), parseLocal("Check oven in 1 hr"))
    @Test fun inAnHour() = assertEquals(LocalDateTime(2026, 12, 24, 15, 0), parseLocal("Call back in an hour"))
    @Test fun inHalfAnHour() = assertEquals(LocalDateTime(2026, 12, 24, 14, 30), parseLocal("Drink water in half an hour"))
    @Test fun in3Days() = assertEquals(LocalDateTime(2026, 12, 27, 23, 59), parseLocal("Renew pass in 3 days"))
    @Test fun in1Day() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Follow up in 1 day"))
    @Test fun in2Weeks() = assertEquals(LocalDateTime(2027, 1, 7, 23, 59), parseLocal("Review budget in 2 weeks"))
    @Test fun in1Week() = assertEquals(LocalDateTime(2026, 12, 31, 23, 59), parseLocal("Water ferns in 1 week"))

    // --- Explicit clock times ---
    @Test fun at6pmToday() {
        val r = assertNotNull(parser.parse("Send email at 6pm", fixedNow))
        assertEquals(LocalDateTime(2026, 12, 24, 18, 0), IstTime.toLocalDateTime(r.epochMs))
        assertTrue(r.hasExplicitTime)
    }
    @Test fun at630Pm() = assertEquals(LocalDateTime(2026, 12, 24, 18, 30), parseLocal("Team sync at 6:30 pm"))
    @Test fun bare18Colon00() = assertEquals(LocalDateTime(2026, 12, 24, 18, 0), parseLocal("Backup files 18:00"))
    @Test fun pastBareTimeRollsToTomorrow() {
        // Now is 14:00 IST; 10am and 09:30 are already in the past -> tomorrow
        assertEquals(LocalDateTime(2026, 12, 25, 10, 0), parseLocal("Standup at 10am"))
        assertEquals(LocalDateTime(2026, 12, 25, 9, 30), parseLocal("Check mail 09:30"))
    }
    @Test fun pastBare13Colon00RollsToTomorrow() = assertEquals(LocalDateTime(2026, 12, 25, 13, 0), parseLocal("Sync at 13:00"))
    @Test fun midnightMeansNextDay0000() = assertEquals(LocalDateTime(2026, 12, 25, 0, 0), parseLocal("Lock gate at midnight"))
    @Test fun raat12BajeMeansNextDay0000() = assertEquals(LocalDateTime(2026, 12, 25, 0, 0), parseLocal("Turn off router raat 12 baje"))
    @Test fun raat12BareMeansNextDay0000() = assertEquals(LocalDateTime(2026, 12, 25, 0, 0), parseLocal("Close tab raat 12"))
    @Test fun noonMeans1200TodayOrTomorrow() {
        // At 14:00 IST, bare noon is in the past -> tomorrow 12:00
        assertEquals(LocalDateTime(2026, 12, 25, 12, 0), parseLocal("Check mail at noon"))
        // At 09:00 IST, noon is in the future -> today 12:00
        val morning = LocalDateTime(2026, 12, 24, 9, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 12, 0), parseLocal("Check mail at noon", morning))
    }

    // --- "5 baje" rule (1-7 = PM, 8-11 = AM, 12 = noon, configurable) ---
    @Test fun baje1To7ArePm() {
        val morning = LocalDateTime(2026, 12, 24, 6, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 13, 0), parseLocal("Task 1 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 14, 0), parseLocal("Task 2 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 15, 0), parseLocal("Task 3 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 16, 0), parseLocal("Task 4 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 17, 0), parseLocal("Task 5 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 18, 0), parseLocal("Task 6 baje", morning))
        assertEquals(LocalDateTime(2026, 12, 24, 19, 0), parseLocal("Task 7 baje", morning))
    }
    @Test fun baje8To11AreAm() {
        val early = LocalDateTime(2026, 12, 24, 6, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 8, 0), parseLocal("Task 8 baje", early))
        assertEquals(LocalDateTime(2026, 12, 24, 9, 0), parseLocal("Task 9 baje", early))
        assertEquals(LocalDateTime(2026, 12, 24, 10, 0), parseLocal("Task 10 baje", early))
        assertEquals(LocalDateTime(2026, 12, 24, 11, 0), parseLocal("Task 11 baje", early))
    }
    @Test fun baje12IsNoon() {
        val early = LocalDateTime(2026, 12, 24, 6, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 12, 0), parseLocal("Lunch 12 baje", early))
    }
    @Test fun bajeWithMinutes() = assertEquals(LocalDateTime(2026, 12, 24, 17, 30), parseLocal("Tea 5:30 baje"))
    @Test fun bajeConfigurableRangeOverride() {
        val custom = DateParser(DateParserConfig(ambiguousHourPmRange = 1..9))
        val early = LocalDateTime(2026, 12, 24, 6, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 20, 0), parseLocal("Dinner 8 baje", early, custom))
        assertEquals(LocalDateTime(2026, 12, 24, 21, 0), parseLocal("Walk 9 baje", early, custom))
    }
    @Test fun bajePastTimeRollsToTomorrow() {
        // At 14:00 IST, 8 baje (08:00 AM) and 1 baje (13:00 PM) are past -> tomorrow
        assertEquals(LocalDateTime(2026, 12, 25, 8, 0), parseLocal("Morning walk 8 baje"))
        assertEquals(LocalDateTime(2026, 12, 25, 13, 0), parseLocal("Check parcel 1 baje"))
    }
    @Test fun subahOverridesBajeToAm() = assertEquals(LocalDateTime(2026, 12, 25, 7, 0), parseLocal("Yoga subah 7 baje"))
    @Test fun dopaharOverridesBajeToPm() = assertEquals(LocalDateTime(2026, 12, 24, 14, 0), parseLocal("Call office dopahar 2 baje", LocalDateTime(2026, 12, 24, 9, 0).toInstant(ist).toEpochMilliseconds()))
    @Test fun shaamOverridesBajeToPm() = assertEquals(LocalDateTime(2026, 12, 24, 17, 0), parseLocal("Tea shaam 5 baje"))
    @Test fun raatOverridesBajeToPm() = assertEquals(LocalDateTime(2026, 12, 24, 21, 0), parseLocal("Dinner raat 9 baje"))
    @Test fun bare12AmIsMidnight() = assertEquals(LocalDateTime(2026, 12, 25, 0, 0), parseLocal("Reset timer 12am"))
    @Test fun bare12PmIsNoon() = assertEquals(LocalDateTime(2026, 12, 25, 12, 0), parseLocal("Pay bill 12pm"))

    // --- Weekdays (Thu 2026-12-24) ---
    @Test fun nextFridayIsComingFriday() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Sprint review next friday"))
    @Test fun nextFridayWithComingDisabledIsPlusWeek() {
        val cfg = DateParserConfig(nextWeekdayIsComing = false)
        assertEquals(LocalDateTime(2027, 1, 1, 23, 59), parseLocal("Sprint review next friday", p = DateParser(cfg)))
    }
    @Test fun sameWeekdayGoesToNextWeek() {
        // Now is Thursday 2026-12-24 -> Thursday goes to 2026-12-31
        assertEquals(LocalDateTime(2026, 12, 31, 23, 59), parseLocal("Team sync thursday"))
    }
    @Test fun sameWeekdayWhenDisabledGoesToToday() {
        val cfg = DateParserConfig(sameWeekdayNextWeek = false)
        assertEquals(LocalDateTime(2026, 12, 24, 23, 59), parseLocal("Team sync thursday", p = DateParser(cfg)))
    }
    @Test fun mondayFromThursday() = assertEquals(LocalDateTime(2026, 12, 28, 23, 59), parseLocal("Gym session monday"))
    @Test fun wednesdayFromThursday() = assertEquals(LocalDateTime(2026, 12, 30, 23, 59), parseLocal("Dentist wednesday"))
    @Test fun sundayFromThursday() = assertEquals(LocalDateTime(2026, 12, 27, 23, 59), parseLocal("Plan week sunday"))
    @Test fun shortWeekdayFriWorks() = assertEquals(LocalDateTime(2026, 12, 25, 23, 59), parseLocal("Submit log fri"))
    @Test fun shortWeekdayTueWorks() = assertEquals(LocalDateTime(2026, 12, 29, 23, 59), parseLocal("Sync tue"))
    @Test fun comingSaturdayWorks() = assertEquals(LocalDateTime(2026, 12, 26, 23, 59), parseLocal("Hike coming saturday"))

    // --- Explicit dates ---
    @Test fun ddMmFutureInSameYear() = assertEquals(LocalDateTime(2026, 12, 28, 23, 59), parseLocal("Renew pass 28/12"))
    @Test fun ddMmPastRollsToNextYear() = assertEquals(LocalDateTime(2027, 1, 15, 23, 59), parseLocal("Submit taxes 15/01"))
    @Test fun ddMmYyyyExplicitYear() = assertEquals(LocalDateTime(2026, 12, 28, 23, 59), parseLocal("Renew license 28/12/2026"))
    @Test fun ddDashMmFormat() = assertEquals(LocalDateTime(2027, 2, 5, 23, 59), parseLocal("File form 05-02"))
    @Test fun dayMonthNameFormat() = assertEquals(LocalDateTime(2027, 1, 15, 23, 59), parseLocal("Buy gift 15 jan"))
    @Test fun monthNameDayFormat() = assertEquals(LocalDateTime(2027, 1, 20, 23, 59), parseLocal("Book flight jan 20"))
    @Test fun ordinalDayMonthFormat() = assertEquals(LocalDateTime(2027, 2, 2, 23, 59), parseLocal("Call bank 2nd feb"))
    @Test fun invalidDate31FebReturnsNull() = assertNoMatch("Pay rent 31/02")

    // --- Combined date + time ---
    @Test fun kal5Baje() = assertEquals(LocalDateTime(2026, 12, 25, 17, 0), parseLocal("Kal 5 baje call back"))
    @Test fun tomorrowAt6pm() = assertEquals(LocalDateTime(2026, 12, 25, 18, 0), parseLocal("Tomorrow at 6pm review doc"))
    @Test fun nextFriday10am() = assertEquals(LocalDateTime(2026, 12, 25, 10, 0), parseLocal("Next friday 10am demo"))
    @Test fun ddMmAt730Pm() = assertEquals(LocalDateTime(2026, 12, 28, 19, 30), parseLocal("28/12 at 7:30pm dinner"))
    @Test fun kalSubah8Baje() = assertEquals(LocalDateTime(2026, 12, 25, 8, 0), parseLocal("Kal subah 8 baje walk"))
    @Test fun parsoRaat9Baje() = assertEquals(LocalDateTime(2026, 12, 26, 21, 0), parseLocal("Parso raat 9 baje call"))
    @Test fun aajRaat12Baje() = assertEquals(LocalDateTime(2026, 12, 25, 0, 0), parseLocal("Aaj raat 12 baje submit"))
    @Test fun todayMorningBeforeNowRollsOrMatches() {
        val early = LocalDateTime(2026, 12, 24, 6, 0).toInstant(ist).toEpochMilliseconds()
        assertEquals(LocalDateTime(2026, 12, 24, 9, 0), parseLocal("Today morning review", early))
    }

    // --- Ambiguous / non-date expressions return null ---
    @Test fun sometimeSoonReturnsNull() = assertNoMatch("Sometime soon fix bike")
    @Test fun maybeTomorrowReturnsNull() = assertNoMatch("Maybe tomorrow check box")
    @Test fun kalYaParsoReturnsNull() = assertNoMatch("Kal ya parso sort desk")
    @Test fun bareNumberNoDate() = assertNoMatch("Buy 5 apples")
    @Test fun chapterNumberNoDate() = assertNoMatch("Read chapter 3")
    @Test fun plainTaskNoDate() = assertNoMatch("Organize workspace folder")
    @Test fun emptyStringReturnsNull() = assertNoMatch("")
    @Test fun blankStringReturnsNull() = assertNoMatch("   ")

    // --- parseAndStrip ---
    @Test fun parseAndStripCleansTitle() {
        val (title, parsed) = parser.parseAndStrip("Pay electric bill tomorrow at 6pm", fixedNow)
        assertEquals("Pay electric bill", title)
        assertNotNull(parsed)
        assertEquals(LocalDateTime(2026, 12, 25, 18, 0), IstTime.toLocalDateTime(parsed.epochMs))
    }

    @Test fun parseAndStripPreservesOriginalIfNothingMatched() {
        val (title, parsed) = parser.parseAndStrip("Sort bookshelf", fixedNow)
        assertEquals("Sort bookshelf", title)
        assertNull(parsed)
    }

    @Test fun istToUtcConversionIsExact() {
        // 2026-12-25 17:00 IST == 2026-12-25 11:30 UTC
        val r = assertNotNull(parser.parse("Kal 5 baje meeting", fixedNow))
        val expectedUtc = Instant.parse("2026-12-25T11:30:00Z").toEpochMilliseconds()
        assertEquals(expectedUtc, r.epochMs)
    }

    // --- Regression tests for phone-test phrases & numbers before "in N minutes" ---
    @Test fun dozeTestNumberBeforeInMinutesParsesRelativeOffset() {
        val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 11, 10))
        val r = assertNotNull(parser.parse("doze test 2 in 3 minutes", now))
        assertEquals(LocalDateTime(2026, 12, 25, 11, 13), IstTime.toLocalDateTime(r.epochMs))
        assertTrue(r.hasExplicitTime)
    }

    @Test fun vfTestPhrasesParseExactIstTimes() {
        val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 11, 10))
        assertEquals(LocalDateTime(2026, 12, 25, 11, 12), parseLocal("vf test in 2 minutes", now))
        assertEquals(LocalDateTime(2026, 12, 26, 17, 0), parseLocal("vf test kal 5 baje", now))
        assertEquals(LocalDateTime(2026, 12, 25, 18, 0), parseLocal("vf test 6pm", now))
        assertEquals(LocalDateTime(2026, 12, 26, 8, 0), parseLocal("vf test subah 8 baje", now))
    }

    @Test fun inSecondsParsesExactRelativeTime() {
        val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 11, 10, 0))
        val r = assertNotNull(parser.parse("vf missed check in 20 seconds", now))
        assertEquals(now + 20_000L, r.epochMs)
        assertTrue(r.hasExplicitTime)
    }
    // --- Audit #8 / #20: false positives and index-shifting lowercase ---
    @Test fun dashRangeWithAmPmIsNotADate() {
        val r = parser.parse("standup 10-11 am", fixedNow)
        if (r != null) assertTrue(IstTime.toLocalDateTime(r.epochMs).month.ordinal != 10, "10-11 am must not become 10 Nov: $r")
    }

    @Test fun countRangeIsNotADate() = assertNoMatch("gym 3-4 times")

    @Test fun twentyFourSevenIsNotADate() = assertNoMatch("write 24/7 support doc")

    @Test fun bareSatAndSunAreWords() {
        assertNoMatch("sat with Rahul about notes")
        assertNoMatch("buy sun cream")
    }

    @Test fun satWithOnOrNextIsStillAWeekday() {
        assertEquals(LocalDateTime(2026, 12, 26, 9, 0).date, parseLocal("call plumber on sat").date)
        assertEquals(LocalDateTime(2026, 12, 27, 9, 0).date, parseLocal("family lunch next sun").date) // next = coming (default config)
    }

    @Test fun dashDateWithYearStillParses() =
        assertEquals(LocalDateTime(2027, 3, 10, 0, 0).date, parseLocal("renew licence 10-03-2027").date)

    @Test fun lengthChangingLowercaseDoesNotCrash() {
        val (title, r) = parser.parseAndStrip("\u0130\u0130\u0130\u0130\u0130 kal", fixedNow)
        assertNotNull(r)
        assertEquals(LocalDateTime(2026, 12, 25, 0, 0).date, IstTime.toLocalDateTime(r.epochMs).date)
        assertEquals("\u0130\u0130\u0130\u0130\u0130", title)
    }
}
