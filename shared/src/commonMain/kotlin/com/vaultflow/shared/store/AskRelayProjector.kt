package com.vaultflow.shared.store

import com.vaultflow.shared.events.AskAnsweredPayload
import com.vaultflow.shared.events.AskRequestedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.model.Hlc

/**
 * `ask_requests` read model (Ask relay, proposed 2026-12-26). Pure upserts keyed by askId:
 * - `ask.requested` fills text / at / requester node / caps; the earliest request HLC wins.
 * - `ask.answered` fills status / reply / run / outcome; the earliest answer HLC wins (a second answer can never
 *   overwrite the first, whatever the arrival order). An answer that arrives first leaves a row with no request
 *   HLC, which [selectPendingAskRequests] and the thread view ignore until the request lands.
 * Timestamps come from payloads / HLCs only, never `now()`.
 */
class AskRelayProjector(private val q: AskRelayQueries) {
    fun applyRequested(event: Event, p: AskRequestedPayload) {
        q.upsertAskRequested(p.askId, p.text, p.at, event.node, EventCodec.encodeCaps(event.caps), event.hlc.toFixedWidth())
    }

    fun applyAnswered(hlc: Hlc, p: AskAnsweredPayload) {
        q.upsertAskAnswered(p.askId, statusOf(p.outcome), p.reply, p.runId, p.outcome, p.at, hlc.toFixedWidth())
    }

    fun clear() {
        q.deleteAllAskRequests()
    }

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_ANSWERED = "answered"
        const val STATUS_EXPIRED = "expired"
        const val STATUS_REFUSED = "refused"

        fun statusOf(outcome: String): String = when (outcome) {
            AskAnsweredPayload.OUTCOME_EXPIRED -> STATUS_EXPIRED
            AskAnsweredPayload.OUTCOME_REFUSED_UNTRUSTED -> STATUS_REFUSED
            else -> STATUS_ANSWERED
        }
    }
}
