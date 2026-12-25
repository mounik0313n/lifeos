package com.vaultflow.shared

import com.vaultflow.shared.brain.ExternalEntry
import com.vaultflow.shared.brain.desk.ProcessExternalActions
import com.vaultflow.shared.engines.DeskScript
import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Slice 8d Desk EXTERNAL-local runner + allowlist validation (temp dirs and synthetic scripts only). */
class ProcessExternalActionsTest {
    private fun tmp(): File = createTempDirectory("vf-ext-").toFile()

    @Test
    fun runsTheFixedCommandWithoutAShellAndReportsOnlyTheExitCode() = runBlocking {
        val dir = tmp()
        try {
            val marker = File(dir, "m.txt")
            val bat = File(dir, "go.cmd").apply { writeText("@echo off\r\necho secret-output\r\necho x> m.txt\r\nexit /b 3\r\n") }
            val ext = ProcessExternalActions { listOf(DeskScript("go", command = listOf(bat.absolutePath), workingDir = dir.absolutePath, timeoutSec = 30)) }
            val entry = assertNotNull(ext.entry("run_script", "go"))
            assertNull(ext.entry("open_workspace", "go"), "a script id is not a workspace id")
            val out = ext.run(entry)
            assertEquals(3, out.exitCode)
            assertFalse(out.timedOut)
            assertNull(out.error)
            assertTrue(marker.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun timeoutKillsTheProcess() = runBlocking {
        val dir = tmp()
        try {
            // ping to loopback only, as a portable "sleep" for a batch file with closed stdin.
            val bat = File(dir, "slow.cmd").apply { writeText("@echo off\r\nping -n 20 127.0.0.1 >NUL\r\necho late> late.txt\r\n") }
            val ext = ProcessExternalActions { listOf(DeskScript("slow", command = listOf(bat.absolutePath), workingDir = dir.absolutePath, timeoutSec = 1)) }
            val out = ext.run(assertNotNull(ext.entry("run_script", "slow")))
            assertTrue(out.timedOut)
            assertNull(out.exitCode)
            Thread.sleep(300)
            assertFalse(File(dir, "late.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runtimeReCheckRefusesShellsRelativeBatchFilesAndMetacharacters() = runBlocking {
        val dir = tmp()
        try {
            val ext = ProcessExternalActions { emptyList() }
            val d = dir.absolutePath
            assertEquals("shell_refused", ext.run(ExternalEntry("a", "run_script", listOf("cmd.exe", "/c", "echo"), d, 5)).error)
            assertEquals("shell_refused", ext.run(ExternalEntry("a", "run_script", listOf("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"), d, 5)).error)
            assertEquals("batch_file_must_be_absolute", ext.run(ExternalEntry("a", "run_script", listOf("go.cmd"), d, 5)).error)
            val bat = File(dir, "go.bat").apply { writeText("@echo off\r\n") }
            assertEquals("batch_arg_metachar", ext.run(ExternalEntry("a", "run_script", listOf(bat.absolutePath, "x & del y"), d, 5)).error)
            assertEquals("bad_working_dir", ext.run(ExternalEntry("a", "run_script", listOf(bat.absolutePath), "relative\\dir", 5)).error)
            assertTrue(ext.entries().isEmpty(), "Desk ships with no scripts")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun settingsValidationDropsUnsafeOrDuplicateScripts() {
        val good = DeskScript("build", command = listOf("C:\\tools\\gradle.bat", "build"), workingDir = "C:\\repo")
        assertNull(DeskSettingsCodec.scriptError(good))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(id = "Bad Id")))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(command = listOf("cmd", "/c", "dir"))))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(command = listOf("pwsh.exe", "-Command", "x"))))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(command = listOf("C:\\x\\tool.exe", "/c", "x"))))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(workingDir = "repo")))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(timeoutSec = 0)))
        assertNotNull(DeskSettingsCodec.scriptError(good.copy(kind = "url")))
        val load = DeskSettingsCodec.validate(DeskSettings(scripts = listOf(good, good, good.copy(id = "sh", command = listOf("bash", "-c", "x")))))
        assertEquals(listOf("build"), load.settings.scripts.map { it.id })
        assertEquals(2, load.errors.size)
        val round = DeskSettingsCodec.decode(DeskSettingsCodec.encode(load.settings))
        assertEquals(load.settings.scripts, round.settings.scripts)
        assertTrue(DeskSettings().scripts.isEmpty())
    }
}
