package com.vaultflow.shared

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.model.IstTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDateTime

/**
 * Overnight round 2026-12-26: Telugu (Tenglish + Telugu script) and light Hindi golden cases for [DateParser].
 * Default "now" = Fri 2026-12-25 10:00 IST. Synthetic text only.
 */
class DateParserTeluguTest {
    private val parser = DateParser()
    private fun ist(d: Int, h: Int, m: Int = 0, month: Int = 12, year: Int = 2026) = IstTime.toEpochMs(LocalDateTime(year, month, d, h, m))
    private val morning = ist(25, 10)

    private fun at(text: String, now: Long = morning): LocalDateTime =
        IstTime.toLocalDateTime(assertNotNull(parser.parse(text, now), "expected a date for '$text'").epochMs)

    private fun dt(d: Int, h: Int, m: Int = 0, month: Int = 12, year: Int = 2026) = LocalDateTime(year, month, d, h, m)

    // --- day words ---
    @Test fun repuFiveGantalakiIsTomorrowFivePmAndStripped() {
        val (title, r) = parser.parseAndStrip("repu 5 gantalaki plumber ki call cheyyali", morning)
        assertEquals(dt(26, 17), IstTime.toLocalDateTime(assertNotNull(r).epochMs))
        assertTrue(r.hasExplicitTime)
        assertEquals("plumber ki call cheyyali", title)
    }
    @Test fun teluguScriptRepuGantalaku() = assertEquals(dt(26, 17), at("రేపు 5 గంటలకు ప్లంబర్ కి కాల్"))
    @Test fun ellundiIsDayAfterDateOnly() {
        val r = assertNotNull(parser.parse("ellundi doctor appointment", morning))
        assertEquals(dt(27, 23, 59), IstTime.toLocalDateTime(r.epochMs))
        assertFalse(r.hasExplicitTime)
    }
    @Test fun teluguScriptEllundi() = assertEquals(dt(27, 23, 59), at("ఎల్లుండి బిల్లు కట్టాలి"))
    @Test fun eeRojuSaayantramSix() = assertEquals(dt(25, 18), at("ee roju saayantram 6 gantalaki gym"))
    @Test fun teluguScriptEeRojuSaayantram() = assertEquals(dt(25, 18), at("ఈ రోజు సాయంత్రం 6 గంటలకు జిమ్"))
    @Test fun ivalaRaatriNine() = assertEquals(dt(25, 21), at("ivala raatri 9 gantalaki amma ki phone"))
    @Test fun teluguScriptIvalaRaatri() = assertEquals(dt(25, 21), at("ఇవాళ రాత్రి 9 గంటలకు"))
    @Test fun ninnaIsNeverADueDate() = assertNull(parser.parse("ninna market ki vellanu", morning))
    @Test fun teluguScriptNinnaIsNeverADueDate() = assertNull(parser.parse("నిన్న 5 గంటలకు ఏం చేశాను", morning))
    @Test fun vachheVaaramIsNextWeek() = assertEquals(dt(1, 23, 59, month = 1, year = 2027), at("vachhe vaaram report submit"))
    @Test fun teluguScriptVachheVaaram() = assertEquals(dt(1, 23, 59, month = 1, year = 2027), at("వచ్చే వారం రిపోర్ట్"))
    @Test fun repuLedaEllundiIsAmbiguous() = assertNull(parser.parse("repu leda ellundi chuddam", morning))

    // --- weekdays ---
    @Test fun somavaram() = assertEquals(dt(28, 23, 59), at("somavaram meeting"))
    @Test fun teluguScriptSomavaram() = assertEquals(dt(28, 23, 59), at("సోమవారం మీటింగ్"))
    @Test fun mangalavaramAndBudhavaram() {
        assertEquals(dt(29, 23, 59), at("mangalavaram bank"))
        assertEquals(dt(30, 23, 59), at("budhavaram class"))
    }
    @Test fun guruvaramTenGantalaki() = assertEquals(dt(31, 10), at("guruvaram 10 gantalaki dentist"))
    @Test fun sameWeekdaySukravaramIsNextWeek() = assertEquals(dt(1, 23, 59, month = 1, year = 2027), at("sukravaram pooja"))
    @Test fun aadivaramUdayamSeven() = assertEquals(dt(27, 7), at("aadivaram udayam 7 gantalaki walk"))
    @Test fun teluguScriptSanivaramUdayam() = assertEquals(dt(26, 8), at("శనివారం ఉదయం 8 గంటలకు"))

    // --- times and parts of day ---
    @Test fun repuPoddunnaSix() = assertEquals(dt(26, 6), at("repu poddunna 6 gantalaki yoga"))
    @Test fun repuMadhyaanamTwo() = assertEquals(dt(26, 14), at("repu madhyaanam 2 gantalaki lunch meeting"))
    @Test fun repuSaayantram530Ki() = assertEquals(dt(26, 17, 30), at("repu saayantram 5:30 ki tea"))
    @Test fun repuSaayantramAloneIsSixPm() = assertEquals(dt(26, 18), at("repu saayantram friends"))
    @Test fun eveningColonTimeIsPm() = assertEquals(dt(25, 17, 30), at("evening 5:30 walk"))
    @Test fun bareKiWithoutADayIsNoDate() = assertNull(parser.parse("plumber 5 ki", morning))

    // --- digits ---
    @Test fun teluguDigitHour() = assertEquals(dt(26, 17), at("repu ౫ gantalaki call"))
    @Test fun teluguDigitsWithMinutes() = assertEquals(dt(26, 10, 30), at("రేపు ౧౦:౩౦ కి"))
    @Test fun devanagariDigitBaje() = assertEquals(dt(26, 17), at("kal ५ baje doctor"))

    // --- late night, Hinglish kept ---
    @Test fun repuJustAfterMidnightIsTheComingDay() = assertEquals(dt(26, 9), at("repu 9 gantalaki", ist(26, 0, 30)))
    @Test fun hinglishStillWorks() {
        assertEquals(dt(26, 17), at("kal 5 baje"))
        assertEquals(dt(27, 23, 59), at("parso rent"))
    }

    // --- Telugu text is never mangled ---
    @Test fun teluguTitleKeepsItsLetters() {
        val (title, r) = parser.parseAndStrip("రేపు అమ్మకు ఫోన్ చేయాలి", morning)
        assertNotNull(r)
        assertEquals("అమ్మకు ఫోన్ చేయాలి", title)
    }
    @Test fun teluguTextWithoutADateIsUntouched() {
        val text = "పాలు, కూరగాయలు కొనాలి"
        assertEquals(text to null, parser.parseAndStrip(text, morning))
    }

    // --- audit 2026-12-26 ---
    @Test fun dotTimesAreTimes() {
        assertEquals(dt(26, 17, 30), at("kal 5.30pm dentist"))
        assertEquals(dt(26, 17, 30), at("tomorrow 17.30 call"))
        assertEquals(dt(26, 17, 30), at("kal 5.30 baje"))
        assertEquals(dt(26, 17, 30), at("kal 5:30pm"))
        val r = assertNotNull(parser.parse("kal 5.30pm dentist", morning))
        assertTrue(r.hasExplicitTime)
    }
    @Test fun priceIsNotATime() = assertNull(parser.parse("chai rs 2.50", morning))
    @Test fun outOfRangeTimeDoesNotHideALaterValidOne() = assertEquals(dt(26, 18), at("kal 13 baje nahi, 18:00"))
    @Test fun fractionWithUnitIsNotADate() {
        assertNull(parser.parse("buy 1/2 kg sugar", morning))
        assertNull(parser.parse("add 3/4 cup milk", morning))
    }
    @Test fun thisWeekdayOnThatDayIsTodayElseNextWeek() {
        assertEquals(dt(25, 23, 59), at("this friday submit report"))
        assertEquals(dt(25, 17), at("this friday 5pm review"))
        assertEquals(dt(1, 9, 0, month = 1, year = 2027), at("this friday 9am review"))
        assertEquals(dt(1, 23, 59, month = 1, year = 2027), at("friday review"))
    }

    /** Property: random Telugu / Tenglish / digit soup never crashes, spans stay in bounds, no past due. */
    @Test fun randomTeluguTextNeverCrashes() {
        val rnd = Random(20261226)
        val words = listOf(
            "రేపు", "ఎల్లుండి", "ఈ రోజు", "ఇవాళ", "నిన్న", "సాయంత్రం", "రాత్రి", "ఉదయం", "గంటలకు", "కి", "సోమవారం", "శనివారం",
            "వచ్చే", "వారం", "repu", "ellundi", "ninna", "saayantram", "gantalaki", "ki", "somavaram", "vachhe", "vaaram",
            "kal", "baje", "at", "5", "12", "5:30", "౫", "౧౦:౩౦", "९", "ి", "ు", "ం", "్", "plumber", "call", "", " ",
        )
        repeat(3000) {
            val text = buildString {
                repeat(rnd.nextInt(1, 9)) {
                    if (rnd.nextInt(4) == 0) append(('\u0C00'.code + rnd.nextInt(0x80)).toChar()) else append(words[rnd.nextInt(words.size)])
                    if (rnd.nextBoolean()) append(' ')
                }
            }
            val now = morning + rnd.nextLong(0, 86_400_000L)
            val r = parser.parse(text, now)
            if (r != null) {
                assertTrue(r.epochMs > now, "past due for '$text'")
                r.matchedSpans.forEach { assertTrue(it.first >= 0 && it.last < text.length, "span out of bounds for '$text'") }
            }
            parser.parseAndStrip(text, now)
        }
    }
}
