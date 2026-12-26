package com.vaultflow.shared.ui.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Product review 2026-12-26 build #3: the UI string table is complete, in the right script, and switchable. */
class StringsCompletenessTest {
    private val telugu = 0x0C00..0x0C7F
    private val devanagari = 0x0900..0x097F

    /** ASCII words a Telugu / Hindi string may keep (brand, universal words, app names). */
    private val asciiAllowlist = setOf("Saathi", "VaultFlow", "OK", "YouTube")

    private fun asciiWords(s: String): List<String> = Regex("[A-Za-z]+").findAll(s).map { it.value }.toList()

    private fun placeholders(s: String): Set<String> = Regex("""\{\d}""").findAll(s).map { it.value }.toSet()

    @Test
    fun everyKeyHasNonBlankEnglish() {
        for (k in S.entries) assertTrue(k.en.isNotBlank(), "EN missing for $k")
    }

    @Test
    fun everyCoreKeyHasTeluguInTeluguScriptAndHindiInDevanagari() {
        for (k in S.entries) {
            val te = k.te
            val hi = k.hi
            assertTrue(!te.isNullOrBlank(), "TE missing for $k")
            assertTrue(!hi.isNullOrBlank(), "HI missing for $k")
            assertTrue(te.any { it.code in telugu }, "TE for $k has no Telugu letters: $te")
            assertTrue(hi.any { it.code in devanagari }, "HI for $k has no Devanagari letters: $hi")
            for (w in asciiWords(te) + asciiWords(hi)) assertTrue(w in asciiAllowlist, "ASCII word '$w' in a TE/HI string for $k")
            assertEquals(placeholders(k.en), placeholders(te), "TE placeholders for $k")
            assertEquals(placeholders(k.en), placeholders(hi), "HI placeholders for $k")
        }
    }

    @Test
    fun theTableCoversTheCoreScreens() {
        assertTrue(S.entries.size in 90..1200, "about 90-1200 strings (core screens + patterns), got ${S.entries.size}")
        val names = S.entries.map { it.name }
        for (prefix in listOf("NAV_", "NOW_", "G_", "PLAN_", "INBOX_", "ASK_", "REM_", "SET_", "OB_", "DAY_", "CAPTURE_", "C_UNDO")) {
            assertTrue(names.any { it.startsWith(prefix) }, "no strings for $prefix")
        }
    }

    @Test
    fun switchingTheLanguageChangesTheLabels() {
        val nav = listOf(S.NAV_NOW, S.NAV_PLAN, S.NAV_INBOX, S.NAV_ASK, S.NAV_LIFE, S.NAV_VAULT, S.NAV_MORE, S.NAV_SETTINGS)
        assertEquals(listOf("Now", "Plan", "Inbox", "Ask", "Life", "Vault", "More", "Settings"), nav.map { VfStrings.get(it, UiLang.EN) })
        for (k in nav) {
            val en = VfStrings.get(k, UiLang.EN)
            val te = VfStrings.get(k, UiLang.TE)
            val hi = VfStrings.get(k, UiLang.HI)
            assertNotEquals(en, te, "$k")
            assertNotEquals(en, hi, "$k")
            assertNotEquals(te, hi, "$k")
        }
        assertEquals("ఇప్పుడు", S.NAV_NOW.of(UiLang.TE))
        assertEquals("अभी", S.NAV_NOW.of(UiLang.HI))
        assertEquals("Approve", S.ASK_APPROVE.of(UiLang.EN))
        assertEquals("10 ని. తర్వాత", S.REM_SNOOZE_10M.of(UiLang.TE))
    }

    @Test
    fun argumentsAreFilledInEveryLanguage() {
        assertEquals("+3 more in Inbox", VfStrings.get(S.NOW_MORE_IN_INBOX, UiLang.EN, 3))
        assertEquals("ఇన్‌బాక్స్‌లో ఇంకా 3", VfStrings.get(S.NOW_MORE_IN_INBOX, UiLang.TE, 3))
        assertEquals("5 में से चरण 2", VfStrings.get(S.OB_STEP, UiLang.HI, 2, 5))
        assertEquals("2/4 done", VfStrings.get(S.NOW_DONE_COUNT, UiLang.EN, 2, 4))
    }

    @Test
    fun unknownLanguageCodesFallBackToEnglish() {
        assertEquals(UiLang.EN, UiLang.fromCode(null))
        assertEquals(UiLang.EN, UiLang.fromCode("fr"))
        assertEquals(UiLang.TE, UiLang.fromCode(" TE "))
        assertEquals(UiLang.HI, UiLang.fromCode("hi"))
        assertEquals("Now", VfStrings.get(S.NAV_NOW, UiLang.fromCode("xx")))
    }

    @Test
    fun calendarWordsHaveSevenDaysAndTwelveMonthsPerLanguage() {
        for (l in UiLang.entries) {
            assertEquals(7, VfStrings.weekdaysShort(l).size)
            assertEquals(7, VfStrings.weekdaysLong(l).size)
            assertEquals(12, VfStrings.monthsShort(l).size)
            assertEquals(12, VfStrings.monthsLong(l).size)
        }
        assertTrue(VfStrings.monthsLong(UiLang.TE).all { m -> m.any { it.code in telugu } })
        assertTrue(VfStrings.weekdaysShort(UiLang.HI).all { d -> d.any { it.code in devanagari } })
    }
}
