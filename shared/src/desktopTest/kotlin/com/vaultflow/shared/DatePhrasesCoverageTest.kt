package com.vaultflow.shared

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Loads non-personal phrases from `shared/src/commonTest/resources/date_phrases.txt`
 * and verifies 100% coverage of expected match/none outcomes.
 */
class DatePhrasesCoverageTest {
    private val ist = IstTime.OFFSET
    private val fixedNow = LocalDateTime(2026, 12, 24, 14, 0, 0).toInstant(ist).toEpochMilliseconds()
    private val parser = DateParser()

    @Test
    fun datePhrasesCorpusCoverage() {
        val file = File("src/commonTest/resources/date_phrases.txt")
        assertTrue(file.exists(), "Expected corpus file at ${file.absolutePath}")
        val entries = file.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split("|").map { it.trim() }
                assertEquals(2, parts.size, "Invalid corpus line: $line")
                parts[0] to parts[1]
            }

        assertTrue(entries.isNotEmpty(), "Corpus must not be empty")
        var matchedCorrect = 0
        val failures = mutableListOf<String>()
        for ((phrase, expect) in entries) {
            val result = parser.parse(phrase, fixedNow)
            val ok = when (expect) {
                "match" -> result != null
                "none" -> result == null
                else -> error("Unknown expectation '$expect' in line: $phrase")
            }
            if (ok) {
                matchedCorrect++
            } else {
                failures.add("'$phrase' expected=$expect got=${result?.matchedText}")
            }
        }
        println("DATE_PHRASES_COVERAGE: $matchedCorrect/${entries.size}")
        assertTrue(failures.isEmpty(), "Failures:\n" + failures.joinToString("\n"))
    }
}
