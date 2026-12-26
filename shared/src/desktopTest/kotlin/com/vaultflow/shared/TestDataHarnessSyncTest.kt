package com.vaultflow.shared

import com.vaultflow.shared.datatools.TestDataDetector
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeps [TestDataDetector.EXACT_TEXTS] in step with what the harnesses really type, so "Remove test data"
 * can always clean a run that hit a real vault:
 *  - every capture literal in a `.ps1` under `scripts/` (`Submit-CaptureText "..."`, `Text = "..."`, `$...Title = "..."`;
 *    PowerShell variables expanded with sample values, a trailing `+ (Get-Random ...)` as 4 digits);
 *  - every harness-prefixed string literal (`vf `, `guardian selftest`, `guardian probe`, `h1 selftest`,
 *    `note: vf`) in Desk `*SelfTest*.kt`, the Guardian probe and the Android debug / androidTest sources
 *    (`$CONST` resolved from the same file, other templates as a sample number);
 *  - the strings older harness versions typed (git history), which still sit in synced vaults.
 * A new literal fails here until it is added to the detector or to [NOT_ITEMS] with a reason.
 */
class TestDataHarnessSyncTest {
    private val root = File("..")

    /** Harness literals that never become an item, so the detector must not need them. */
    private val NOT_ITEMS = mapOf(
        "vf test" to "owner-style text on purpose (DataToolsSelfTest proves it is NOT removed)",
        "vf private synthetic title" to "a window title for the WorkSensor, not an item",
        "vf mcp selftest" to "an MCP search query",
        "guardian selftest ask" to "an Ask request",
        "guardian probe archive" to "an agent request in the sandbox probe",
    )

    /** Typed by phone-test.ps1 before f285fca/39856c0 rewrote those steps (laptop vault, 2026-12-26). */
    private val HISTORICAL = listOf("vf survival check in 5 minutes", "vf doze check in 2 minutes", "vf missed check in 1 minute")

    private val prefixes = listOf("vf ", "guardian selftest", "guardian probe", "h1 selftest", "note: vf")

    @Test
    fun everyScriptCaptureLiteralIsRecognised() {
        val scripts = root.resolve("scripts").walkTopDown().filter { it.isFile && it.extension == "ps1" }.toList()
        assertTrue(scripts.any { it.name == "phone-test.ps1" }, "scripts not found from ${File(".").absolutePath}")
        val literal = Regex("""(?:Submit-CaptureText|Text\s*=|\$\w*[Tt]itle\s*=)\s*"([^"]+)"(\s*\+\s*\(Get-Random)?""")
        val texts = scripts.flatMap { f ->
            f.readLines().flatMap { line -> literal.findAll(line).map { m -> m.groupValues[1] + if (m.groupValues[2].isNotEmpty()) "1234" else "" }.toList() }
        }
        assertTrue(texts.size >= 10, "expected the harness capture literals, found $texts")
        val expanded = texts.flatMap { t ->
            if ("\$ModeLabel" in t) listOf("default", "unoptimized", "restricted").map { t.replace("\$ModeLabel", it) } else listOf(t.replace("\$i", "7"))
        }
        assertTrue("vf emu sync p2d 1234" in expanded, "emulator-desk-sync.ps1 capture not scanned: $expanded")
        val missing = expanded.filter { it !in NOT_ITEMS && !TestDataDetector.isHarnessText(it) }
        assertTrue(missing.isEmpty(), "script harness texts the detector does not know: $missing")
    }

    @Test
    fun everySelfTestAndDebugLiteralIsRecognised() {
        val kt = listOf("desk/src/main", "androidCore/src/debug", "androidCore/src/androidTest", "shared/src/commonMain/kotlin/com/vaultflow/shared/guardian")
            .map { root.resolve(it) }.filter { it.isDirectory }
            .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { "SelfTest" in it.name || "androidTest" in it.path.replace('\\', '/') || "/debug/" in it.path.replace('\\', '/') || it.name == "ProbeRunner.kt" }
        assertTrue(kt.count { "SelfTest" in it.name } >= 5, "selftests not found: ${kt.map { it.name }}")
        val str = Regex(""""((?:[^"\\]|\\.)*)"""")
        val const = Regex("""(?:const )?val (\w+)\s*=\s*"([^"]*)"""")
        val found = kt.flatMap { f ->
            val src = f.readText()
            val consts = const.findAll(src).associate { it.groupValues[1] to it.groupValues[2] }
            str.findAll(src).map { it.groupValues[1] }
                .map { s -> Regex("""\$(\w+)""").replace(s) { m -> consts[m.groupValues[1]] ?: "7" }.replace(Regex("""\$\{[^}]*}"""), "7") }
                .filter { s -> prefixes.any { s.startsWith(it) } && s.trim().contains(' ') && s.trim() != "vf" }
                .map { f.name to it }.toList()
        }
        assertTrue(found.size >= 20, "expected selftest harness literals, found $found")
        val missing = found.filter { (_, s) -> s !in NOT_ITEMS && !TestDataDetector.isHarnessText(s) }
        assertTrue(missing.isEmpty(), "selftest / debug harness texts the detector does not know: $missing")
    }

    @Test
    fun olderHarnessStringsAndTheirTitlesAreRecognised() {
        for (t in HISTORICAL) assertTrue(TestDataDetector.isHarnessText(t), t)
        for (t in listOf("vf survival check", "vf doze check", "vf lat 56", "vf emu sync p2d 4821")) assertTrue(TestDataDetector.isHarnessText(t), t)
        // Whole-string only: the owner's own sentences never match.
        for (t in listOf("vf test", "survival check", "doze check tomorrow", "vf survival check please", "vf emu sync p2d 123", "vf emu sync p2d 12345", "call mom vf doze check")) {
            assertFalse(TestDataDetector.isHarnessText(t), t)
        }
    }
}
