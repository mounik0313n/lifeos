package com.vaultflow.shared.night

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Night Mind (ARCHITECTURE §11) contracts. Steps are pluggable [NightStep]s run as `local_jobs` by
 * [NightMindRunner]; platform pieces (Desk backup, embedder, Reflex trainer, LLM session) come in through
 * these interfaces so commonMain stays free of `java.*`.
 */

/** One normalized activity of the night's day (output of step A1). */
@Serializable
data class ActivityRecord(
    /** Source event id (or signal id). */
    val sourceId: String,
    val at: Long,
    /** e.g. `task.created`, `task.done`, `habit.done`, `block.skipped`, `energy`. */
    val kind: String,
    /** Display text (title, or title + body for notes). May be untrusted: see [caps]. */
    val text: String,
    /** Entity ids this activity is about (item / project / goal / habit ids). */
    val entities: List<String>,
    /** Provenance tags: union of the event's caps and the read-model row's caps. */
    val caps: List<String>,
    val sensitivity: String = "normal",
)

/** What every step stores in `local_jobs.result` (JSON). [ms] is the step's wall time. */
@Serializable
data class StepReport(
    val summary: String,
    val ms: Long = 0,
    val data: JsonObject = JsonObject(emptyMap()),
)

data class NightContext(
    /** IST day being consolidated (the evening the night started). */
    val day: String,
    val dagId: String,
    /** Results of jobs that already reached a terminal state, by kind. */
    val results: Map<String, StepReport>,
)

sealed interface StepOutcome {
    data class Done(val summary: String, val data: JsonObject = JsonObject(emptyMap())) : StepOutcome

    /** The component is not installed / wired on this device (honest no-op, never "done"). */
    data class Unavailable(val reason: String) : StepOutcome

    /** The DAG slot belongs to a later slice. */
    data class NotImplemented(val reason: String) : StepOutcome
}

interface NightStep {
    val kind: String
    val label: String
    suspend fun run(ctx: NightContext): StepOutcome
}

// ---- pluggable platform pieces ----

/** Step C result. [failure] is a short machine code (never content); [notReady] = embedder present but not usable. */
data class NightEmbedResult(val embedded: Int, val pending: Int, val failure: String? = null, val notReady: Boolean = false)

/**
 * Step C. The runtime supplies the real one (Slice 9a `EmbeddingIndexer` via `VaultFlowRuntime.indexReport`)
 * whenever a platform passes a `RetrievalWiring` with an embedder.
 */
interface NightEmbedder {
    /** Null = no embedder installed on this device. */
    suspend fun embedPending(maxItems: Int): NightEmbedResult?
}

object NotInstalledEmbedder : NightEmbedder {
    override suspend fun embedPending(maxItems: Int): NightEmbedResult? = null
}

/** Step G. The runtime supplies the real one (Slice 9a `ReflexTrainer.trainAll` via `VaultFlowRuntime.trainReflex`). */
interface NightReflexTrainer {
    /** Null = no trainer installed. Otherwise a short machine summary (heads trained, metrics). */
    suspend fun trainAll(): String?
}

object NotInstalledReflexTrainer : NightReflexTrainer {
    override suspend fun trainAll(): String? = null
}

/** Step F result (Slice 9c Judge over structural traces). Counts and codes only, never content. */
@Serializable
data class NightJudgeResult(
    val judged: Int,
    val rejectedRuns: Int,
    val undoneRuns: Int,
    /** `proposed` / `refused:<code>` / `none`. */
    val fewShot: String,
    /** brain_versions ids of the candidates this step created (few-shot + Reflex nudges). */
    val candidates: List<String>,
    val reflexNudges: Int,
)

/** Candidates (this node, no gate report yet) waiting for step H, split by whether their gates need the LLM. */
data class NightPendingGates(val needLlm: Int, val noLlm: Int)

/** Step H result (Slice 9c eval gates + stage machine). */
@Serializable
data class NightGatesResult(
    val gated: Int,
    val passed: Int,
    val blocked: Int,
    /** Planner candidates NOT gated because the LLM was unavailable (kept as candidates, never rejected). */
    val heldNoLlm: Int,
    /** `versionId:code` per gated candidate. */
    val reports: List<String>,
    /** `versionId:from>to:reason` lines from the stage machine. */
    val stageChanges: List<String>,
)

/**
 * Steps F + H over the Slice 9c self-updating brain (ARCHITECTURE §15). The runtime supplies the real
 * one (`VaultFlowRuntime.judgeRecentRuns` / `runBrainGates` / `advanceBrainStages`).
 * Null results = the self-update service cannot be built on this device yet (step is `unavailable`).
 */
interface NightSelfUpdate {
    suspend fun judge(sinceMs: Long): NightJudgeResult?

    suspend fun pendingGates(): NightPendingGates?

    /** Gates every pending candidate (planner ones only when [llmUsable]), then advances stages. */
    suspend fun evalGates(nowMs: Long, llmUsable: Boolean): NightGatesResult?
}

/** Lets step D bring the local LLM up for the night (Desk GPU) and put it back afterwards. */
interface NightBrainSession {
    /** True when the Reader's LLM is usable for this run. */
    suspend fun acquire(): Boolean

    suspend fun release()
}

@Serializable
data class BackupInfo(
    val id: String,
    val file: String,
    val day: String,
    val createdAt: Long,
    val size: Long,
    val sha256: String,
    val drillStatus: String? = null,
    val drillAt: Long? = null,
    val drillDetail: String? = null,
)

@Serializable
data class DrillReport(
    val backupId: String,
    val ok: Boolean,
    /** Short machine detail: counts compared, heads compared, first mismatch. */
    val detail: String,
    val tablesCompared: Int = 0,
    val nodesCompared: Int = 0,
    val ms: Long = 0,
)

data class RecoveryKeyInfo(
    /** age X25519 recipient (`age1…`), safe to show. */
    val recipient: String,
    /** Where the (unwrapped until H1) identity file lives. */
    val identityPath: String,
)

/** Step I + restore drill (Desk: `VACUUM INTO` → age v1 X25519 → `<profile>/backups/`). */
interface NightBackup {
    suspend fun backup(day: String, nowMs: Long): BackupInfo

    /** Decrypts [backupId] (latest when null) into a sandbox, verifies counts + chain heads, deletes it. */
    suspend fun restoreDrill(backupId: String?, nowMs: Long): DrillReport

    fun list(): List<BackupInfo>

    fun recoveryKey(): RecoveryKeyInfo

    /** The identity file contents (`AGE-SECRET-KEY-1…`), only on an explicit user "reveal" action. */
    fun revealIdentity(): String
}

/** What a composition root hands to `VaultFlowRuntime` for the Night Mind (Desk today). */
class NightWiring(
    val backup: NightBackup? = null,
    val embedder: NightEmbedder = NotInstalledEmbedder,
    val reflexTrainer: NightReflexTrainer = NotInstalledReflexTrainer,
    val brainSession: NightBrainSession? = null,
    /** Start the 23:30–05:00 IST window watcher (Desk app). Tests drive [goodnight] directly. */
    val autoWindow: Boolean = false,
    /** Slice 7b: step A2 "sync at night start" (`VaultFlowRuntime.syncNow`). Null = no sync on this device. */
    val syncNow: (suspend (reason: String) -> com.vaultflow.shared.sync.SyncNowReport)? = null,
    /** Slice 9c: steps F (judge) + H (eval gates). Null = the runtime's own self-update service. */
    val selfUpdate: NightSelfUpdate? = null,
)

/** Night window 23:30–05:00 IST and the "which day is tonight" rule. Pure (no clock reads). */
object NightWindow {
    const val START_MIN = 23 * 60 + 30
    const val END_MIN = 5 * 60
    /** ARCHITECTURE §21 `night.pack_deadline`. */
    const val PACK_DEADLINE_MIN = 6 * 60 + 15

    fun minuteOfDay(nowMs: Long): Int = IstTime.toLocalDateTime(nowMs).let { it.hour * 60 + it.minute }

    fun isInWindow(nowMs: Long): Boolean = minuteOfDay(nowMs).let { it >= START_MIN || it < END_MIN }

    /** Before 05:00 IST the night belongs to the previous evening. */
    fun nightDay(nowMs: Long): LocalDate {
        val dt = IstTime.toLocalDateTime(nowMs)
        return if (dt.hour < END_MIN / 60) dt.date.plus(DatePeriod(days = -1)) else dt.date
    }

    fun istDayStartMs(day: LocalDate): Long = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))

    fun isPastPackDeadline(nowMs: Long): Boolean = minuteOfDay(nowMs) >= PACK_DEADLINE_MIN
}
