package com.vaultflow.shared.brain

/**
 * One user-configured EXTERNAL-local action (Slice 8d, ARCHITECTURE §5 "EXTERNAL-local rule"): the model may
 * only name [id]; the program, its argument list and the working directory are fixed here by the user
 * (Desk settings UI). Never derived from model output or untrusted text.
 */
data class ExternalEntry(
    val id: String,
    /** `run_script` | `open_workspace`. */
    val tool: String,
    val command: List<String>,
    val workingDir: String,
    val timeoutSec: Int,
)

data class ExternalRunResult(
    val exitCode: Int?,
    val timedOut: Boolean,
    val durationMs: Long,
    /** Short machine code when the process could not start (never output text). */
    val error: String? = null,
)

/**
 * Boundary for EXTERNAL-local tools. Android and any runtime without Desk settings use [NoExternalActions]
 * (empty allowlist ⇒ the policy denies every id, and the tools are absent from the phone skill).
 */
interface ExternalActions {
    /** Current user allowlist (re-read on every call so settings edits apply without a restart). */
    fun entries(): List<ExternalEntry>

    suspend fun run(entry: ExternalEntry): ExternalRunResult

    fun allowlist(tool: String): Set<String> = entries().filter { it.tool == tool }.map { it.id }.toSet()

    fun entry(tool: String, id: String): ExternalEntry? = entries().firstOrNull { it.tool == tool && it.id == id }
}

object NoExternalActions : ExternalActions {
    override fun entries(): List<ExternalEntry> = emptyList()

    override suspend fun run(entry: ExternalEntry): ExternalRunResult = ExternalRunResult(null, false, 0L, "unavailable")
}
