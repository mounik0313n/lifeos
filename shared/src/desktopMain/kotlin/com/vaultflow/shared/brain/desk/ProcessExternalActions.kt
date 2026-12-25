package com.vaultflow.shared.brain.desk

import com.vaultflow.shared.brain.ExternalActions
import com.vaultflow.shared.brain.ExternalEntry
import com.vaultflow.shared.brain.ExternalRunResult
import com.vaultflow.shared.engines.DeskScript
import com.vaultflow.shared.engines.DeskSettingsCodec
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Desk EXTERNAL-local runner (Slice 8d, ARCHITECTURE §5 "EXTERNAL-local rule"):
 * - the allowlist is ONLY the owner's Desk settings ([scripts] is re-read on every call);
 * - [ProcessBuilder] with the entry's fixed argument list, no shell (`cmd /c` & co. are refused, here and in
 *   [DeskSettingsCodec.scriptError]); the model can only pick an id;
 * - stdout/stderr go to [ProcessBuilder.Redirect.DISCARD] (never read, never logged); stdin is closed;
 * - a timeout kills the process tree; only the exit code is reported.
 * Batch files (`.bat` / `.cmd`) are run directly (Windows starts them itself); their fixed args may not contain
 * cmd metacharacters, so a configured argument can never splice in another command.
 */
class ProcessExternalActions(private val scripts: () -> List<DeskScript>) : ExternalActions {
    override fun entries(): List<ExternalEntry> = scripts()
        .filter { DeskSettingsCodec.scriptError(it) == null }
        .map { s ->
            ExternalEntry(
                id = s.id,
                tool = if (s.kind == DeskScript.KIND_WORKSPACE) TOOL_OPEN_WORKSPACE else TOOL_RUN_SCRIPT,
                command = s.command,
                workingDir = s.workingDir,
                timeoutSec = s.timeoutSec,
            )
        }

    override suspend fun run(entry: ExternalEntry): ExternalRunResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000L
        val refusal = refuse(entry)
        if (refusal != null) return@withContext ExternalRunResult(null, false, 0L, refusal)
        val process = try {
            ProcessBuilder(entry.command)
                .directory(File(entry.workingDir))
                .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: Exception) {
            return@withContext ExternalRunResult(null, false, elapsed(), "start_failed:${e::class.simpleName}")
        }
        val finished = try {
            process.waitFor(entry.timeoutSec.toLong(), TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            false
        }
        if (!finished) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            return@withContext ExternalRunResult(null, true, elapsed(), "timeout")
        }
        ExternalRunResult(process.exitValue(), false, elapsed())
    }

    /** Re-validated at run time (the settings file may have been edited by hand). */
    private fun refuse(entry: ExternalEntry): String? {
        if (entry.command.isEmpty()) return "empty_command"
        val program = entry.command.first()
        if (DeskSettingsCodec.programName(program) in DeskSettingsCodec.SHELL_PROGRAMS) return "shell_refused"
        val dir = File(entry.workingDir)
        if (!dir.isAbsolute || !dir.isDirectory) return "bad_working_dir"
        val lower = program.lowercase()
        if (lower.endsWith(".bat") || lower.endsWith(".cmd")) {
            if (!File(program).isAbsolute || !File(program).isFile) return "batch_file_must_be_absolute"
            if (entry.command.drop(1).any { arg -> arg.any { it in BATCH_META } }) return "batch_arg_metachar"
        }
        return null
    }

    private fun nullDevice(): File =
        File(if (System.getProperty("os.name").lowercase().contains("win")) "NUL" else "/dev/null")

    companion object {
        const val TOOL_RUN_SCRIPT = "run_script"
        const val TOOL_OPEN_WORKSPACE = "open_workspace"
        private val BATCH_META = setOf('&', '|', '<', '>', '^', '%', '"', '\n', '\r', '!')
    }
}
