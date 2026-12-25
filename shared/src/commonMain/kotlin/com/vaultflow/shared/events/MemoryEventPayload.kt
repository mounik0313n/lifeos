package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 9b memory tiers (ARCHITECTURE §12). `episodes` and `facts` are synced read models, so every
 * change is one of these events, appended by deterministic Night Mind code (never by the LLM).
 *
 * Undoable vs Irreversible (decision):
 * - `memory.episode.recorded`, `memory.fact.asserted`, `memory.fact.reinforced`, `memory.fact.superseded`
 *   are **Irreversible**. They record what the night run observed and concluded about a past day at a
 *   point in time (like `capture.received` or `agent.run_recorded`). "Un-observing" is meaningless and a
 *   pure inverse would have to re-derive merge state (e.g. the confidence before a noisy-OR), which the
 *   undo rule forbids (no DB lookup). Re-runs are idempotent through deterministic entity ids instead.
 * - `memory.archive.set` is **Undoable**: archiving (by the owner in the memory browser, or by decay /
 *   governance) is the one user-meaningful memory edit, and a mis-click must be reversible. It carries
 *   per-field `before` / `after`, so `inverse()` is a pure swap; the undo conflict check compares
 *   `archived` with `after`. Archive is a tombstone: nothing is ever physically deleted.
 */

const val MEMORY_TARGET_EPISODE = "episode"
const val MEMORY_TARGET_FACT = "fact"

const val SUMMARIZER_READER = "reader"
const val SUMMARIZER_DETERMINISTIC = "deterministic"

const val FACT_STATUS_ACTIVE = "active"
const val FACT_STATUS_ALT = "alt"

/** Entity id = deterministic episode id (`ep:<day>:<hash of source ids>`). */
@Serializable
@SerialName("memory.episode.recorded")
data class EpisodeRecordedPayload(
    val day: String,
    val summary: String,
    val entities: List<String>,
    val sourceIds: List<String>,
    /** 0..1 */
    val importance: Double,
    val sensitivity: String = "normal",
    /** [SUMMARIZER_READER] or [SUMMARIZER_DETERMINISTIC]. */
    val summarizer: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "memory.episode.recorded"
    }
}

/** Entity id = deterministic fact id (hash of normalized subject | predicate | object). */
@Serializable
@SerialName("memory.fact.asserted")
data class FactAssertedPayload(
    val subject: String,
    val predicate: String,
    @SerialName("object") val obj: String,
    /** 0..1 */
    val confidence: Double,
    val sourceIds: List<String>,
    val sensitivity: String = "normal",
    /** [FACT_STATUS_ACTIVE] or [FACT_STATUS_ALT]. */
    val status: String = FACT_STATUS_ACTIVE,
    val seenAt: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "memory.fact.asserted"
    }
}

/** Same triple seen again: noisy-OR confidence `1 − (1−c_old)(1−c_new)` computed by the consolidator. */
@Serializable
@SerialName("memory.fact.reinforced")
data class FactReinforcedPayload(
    val confidenceBefore: Double,
    val confidenceAfter: Double,
    val sourceIds: List<String>,
    val seenAt: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "memory.fact.reinforced"
    }
}

/** Contradiction resolved in favour of a newer, confident-enough fact. Entity id = the OLD fact. */
@Serializable
@SerialName("memory.fact.superseded")
data class FactSupersededPayload(
    val supersededBy: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "memory.fact.superseded"
    }
}

/** Archive / restore an episode or fact. Entity id = the episode or fact id. */
@Serializable
@SerialName("memory.archive.set")
data class MemoryArchiveSetPayload(
    /** [MEMORY_TARGET_EPISODE] or [MEMORY_TARGET_FACT]. */
    val target: String,
    val before: Boolean,
    val after: Boolean,
    /** `user` | `decay` | `governance` (informational). */
    val reason: String = REASON_USER,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = copy(before = after, after = before)

    companion object {
        const val TYPE_NAME = "memory.archive.set"
        const val REASON_USER = "user"
        const val REASON_DECAY = "decay"
        const val REASON_GOVERNANCE = "governance"
    }
}
