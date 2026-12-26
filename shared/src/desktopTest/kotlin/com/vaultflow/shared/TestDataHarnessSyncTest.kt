package com.vaultflow.shared

import com.vaultflow.shared.datatools.TestDataDetector
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps [TestDataDetector.EXACT_TEXTS] in step with what `scripts/phone-test.ps1` really types: every
 * `Submit-CaptureText "..."` literal and every `Text = "..."` spec (PowerShell variables expanded with a
 * sample value) must be recognised, so "Remove test data" can always clean a harness run.
 */
class TestDataHarnessSyncTest {
    @Test
    fun everyHarnessCaptureLiteralIsRecognised() {
        val script = File("../scripts/phone-test.ps1")
        assertTrue(script.isFile, "phone-test.ps1 not found from ${File(".").absolutePath}")
        val literal = Regex("""(?:Submit-CaptureText|Text\s*=)\s*"([^"]+)"""")
        val texts = script.readLines().flatMap { line -> literal.findAll(line).map { it.groupValues[1] }.toList() }
        assertTrue(texts.size >= 8, "expected the harness capture literals, found $texts")
        val expanded = texts.flatMap { t ->
            if ("\$ModeLabel" in t) listOf("default", "unoptimized", "restricted").map { t.replace("\$ModeLabel", it) } else listOf(t.replace("\$i", "7"))
        }
        val missing = expanded.filterNot { TestDataDetector.isHarnessText(it) }
        assertTrue(missing.isEmpty(), "harness texts the detector does not know: $missing")
    }
}
