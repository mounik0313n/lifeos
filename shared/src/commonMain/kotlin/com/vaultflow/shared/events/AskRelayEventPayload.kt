package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Ask relay (proposed 2026-12-26, ARCHITECTURE §5 note): a phone with no local planner hands an Ask to the
 * laptop over the normal event sync. Both payloads are **Irreversible** (a question asked / answered is a fact
 * about the past; nothing to undo: the effects of the answer are their own undoable events or approvals).
 *
 * - `ask.requested` is appended by the phone with USER provenance only (the owner typed it).
 * - `ask.answered` is appended by the Desk after running the request through the SAME brain path as Desk Ask
 *   (USER-only planner context → Plan DSL → Interpreter → Gates; effects commit or queue as normal).
 *   [reply] is display-only (≤ [MAX_REPLY_CHARS]): never parsed, never executed, never planner context.
 *
 * Read model: `ask_requests` (AskRelay.sq), order-independent (see `AskRelayProjector`).
 */
@Serializable
@SerialName("ask.requested")
data class AskRequestedPayload(
    val askId: String,
    val text: String,
    /** UTC ms the owner asked. */
    val at: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "ask.requested"
    }
}

@Serializable
@SerialName("ask.answered")
data class AskAnsweredPayload(
    val askId: String,
    /** Display-only companion reply (already guarded + redacted); null when there is nothing to show. */
    val reply: String? = null,
    /** `agent_runs` id of the Desk run (synced, so the phone can show its steps); null for expired / refused. */
    val runId: String? = null,
    /** Outcome code only: completed | queued | denied | asked_user | planner_failed | expired | refused_untrusted | ... */
    val outcome: String,
    /** UTC ms the answer was produced. */
    val at: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "ask.answered"
        const val MAX_REPLY_CHARS = 600
        const val OUTCOME_EXPIRED = "expired"
        const val OUTCOME_REFUSED_UNTRUSTED = "refused_untrusted"
    }
}
