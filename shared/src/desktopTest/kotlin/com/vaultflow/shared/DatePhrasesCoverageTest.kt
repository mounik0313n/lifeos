package com.vaultflow.shared

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loads non-personal phrases from `shared/src/commonTest/resources/date_phrases.txt`
 * and asserts exact IST YYYY-MM-DD HH:mm AND explicit/dateonly classification.
 */
class DatePhrasesCoverageTest {
    private val parser = DateParser()

    @Test
    fun datePhrasesCorpusExactResults() {
        val file = File("src/commonTest/resources/date_phrases.txt")
        assertTrue(file.exists(), "Expected corpus file at ${file.absolutePath}")
        val lines = file.readLines(Charsets.UTF_8)

        val nowLine = lines.firstOrNull { it.trim().startsWith("# now =") }
            ?: error("Corpus must declare '# now = YYYY-MM-DD HH:mm IST'")
        val nowMatch = Regex("""(\d{4})-(\d{2})-(\d{2})\s+(\d{2}):(\d{2})""").find(nowLine)
            ?: error("Could not parse '# now =' line: $nowLine")
        val fixedNow = IstTime.toEpochMs(
            LocalDateTime(
                nowMatch.groupValues[1].toInt(),
                nowMatch.groupValues[2].toInt(),
                nowMatch.groupValues[3].toInt(),
                nowMatch.groupValues[4].toInt(),
                nowMatch.groupValues[5].toInt(),
            ),
        )

        val entries = lines
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split("|").map { it.trim() }
                assertEquals(3, parts.size, "Expected 3 pipe-separated columns: $line")
                Triple(parts[0], parts[1], parts[2])
            }

        assertTrue(entries.isNotEmpty(), "Corpus must not be empty")
        var passed = 0
        val failures = mutableListOf<String>()
        for ((phrase, expectedDt, expectedKind) in entries) {
            val result = parser.parse(phrase, fixedNow)
            if (expectedDt == "none") {
                if (result == null && expectedKind == "none") {
                    passed++
                } else {
                    failures.add("'$phrase' expected=none got=${result?.let { formatIst(it.epochMs) }}")
                }
            } else {
                val res = result
                if (res == null) {
                    failures.add("'$phrase' expected=$expectedDt ($expectedKind) got=null")
                    continue
                }
                val actualDt = formatIst(res.epochMs)
                val actualKind = if (res.hasExplicitTime) "explicit" else "dateonly"
                if (actualDt == expectedDt && actualKind == expectedKind) {
                    passed++
                } else {
                    failures.add("'$phrase' expected=$expectedDt ($expectedKind) got=$actualDt ($actualKind)")
                }
            }
        }
        println("DATE_PHRASES_EXACT_COVERAGE: $passed/${entries.size}")
        assertTrue(failures.isEmpty(), "Failures:\n" + failures.joinToString("\n"))
    }

    private fun formatIst(epochMs: Long): String {
        val dt = IstTime.toLocalDateTime(epochMs)
        val y = dt.year.toString().padStart(4, '0')
        val m = dt.month.number.toString().padStart(2, '0')
        val d = dt.day.toString().padStart(2, '0')
        val h = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        return "$y-$m-$d $h:$min"
    }
}
