package com.vaultflow.shared.store

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.brain.BrainGuardrails
import com.vaultflow.shared.events.AskAnsweredPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.ui.AskRelayUi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Ask relay (proposed 2026-12-26, ARCHITECTURE §5 note): phone asks are answered by Desk over sync; same gates.
 *
 * Phone ([request]): with no local planner, Ask appends `ask.requested{askId, text, at}` (USER provenance, the
 * owner's own words, OTP / card numbers redacted first) and shows "Sent to your laptop…". Sync carries it.
 *
 * Desk ([answerPending]): every pending request from ANOTHER node is run through the caller's real brain path
 * ([run] = the same Planner → Plan DSL → Interpreter → Gates as Desk Ask). Effects commit (CREATE, undoable) or
 * queue in `action_queue` for approval exactly as on Desk; the relay itself never writes anything but
 * `ask.answered{askId, reply ≤ 600, runId, outcome}`. Rules:
 *  - idempotent: an ask already answered (status != pending) is never run again; passes are serialised;
 *  - planner unavailable (model stopped) → left pending and retried on the next sync / poll / restart;
 *  - older than [maxAgeMs] (48 h) → `outcome=expired`, never run;
 *  - a request whose provenance is not USER-only → `outcome=refused_untrusted`, never run.
 * Logs carry ids and codes only (see [Report.counts]); never the ask text or the reply.
 */
class AskRelayService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val localNode: String,
    private val clockNowMs: () -> Long,
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    private val q = database.askRelayQueries
    private val mutex = Mutex()

    data class Report(val answered: Int = 0, val expired: Int = 0, val refused: Int = 0, val deferred: Int = 0) {
        val total: Int get() = answered + expired + refused
        fun counts(): String = "answered=$answered expired=$expired refused=$refused deferred=$deferred"
    }

    /** Phone side: records the owner's ask for the laptop. Returns the ask id. */
    suspend fun request(text: String): Id {
        val now = clockNowMs()
        val id = Id.uuidv7(now)
        val clean = BrainGuardrails.redact(text.trim()).take(MAX_TEXT_CHARS)
        eventStore.append(listOf(AskRelayCommand.Request(id, clean, now)), Actor.USER)
        return id
    }

    /** Desk side: answers every pending ask from another node. [run] must be the real brain path (never a shortcut). */
    suspend fun answerPending(run: suspend (String) -> AgentRunResult): Report = mutex.withLock {
        var r = Report()
        for (row in q.selectPendingAskRequests().executeAsList()) {
            if (row.node == localNode) continue // our own ask: another node answers it
            // Re-read: a sync applied between the list and now may already carry an answer from another Desk.
            if (q.selectAskRequestById(row.id).executeAsOneOrNull()?.status != AskRelayProjector.STATUS_PENDING) continue
            val now = clockNowMs()
            r = when {
                !CapSource.isTrustedOnly(EventCodec.decodeCaps(row.caps)) -> {
                    answer(row.id, null, null, AskAnsweredPayload.OUTCOME_REFUSED_UNTRUSTED, now)
                    r.copy(refused = r.refused + 1)
                }
                now - row.at > maxAgeMs -> {
                    answer(row.id, null, null, AskAnsweredPayload.OUTCOME_EXPIRED, now)
                    r.copy(expired = r.expired + 1)
                }
                else -> {
                    val res = run(row.text)
                    if (res.plannerUnavailable) {
                        r.copy(deferred = r.deferred + 1) // model not running: retry later, never "answer" with an error
                    } else {
                        val reply = (res.reply ?: AskMessages.forFailure(res.failure))?.let(BrainGuardrails::redact)
                        answer(row.id, reply, res.runId.value, res.outcome, clockNowMs())
                        r.copy(answered = r.answered + 1)
                    }
                }
            }
        }
        r
    }

    /** Newest-first thread rows for the Ask screen (both platforms). */
    fun thread(limit: Long = THREAD_LIMIT): List<AskRelayUi> = q.selectRecentAskRequests(limit).executeAsList().map {
        AskRelayUi(
            askId = it.id,
            text = it.text,
            at = it.at,
            status = it.status,
            reply = it.reply,
            outcome = it.outcome,
            answeredAt = it.answered_at,
            fromThisDevice = it.node == localNode,
            runId = it.run_id,
        )
    }

    private suspend fun answer(askId: String, reply: String?, runId: String?, outcome: String, at: Long) {
        eventStore.append(listOf(AskRelayCommand.Answer(Id(askId), reply, runId, outcome, at)), Actor("brain:ask_relay"))
    }

    companion object {
        const val MAX_AGE_MS = 48L * 60 * 60 * 1000
        const val MAX_TEXT_CHARS = 2000
        const val THREAD_LIMIT = 10L
        const val OUTCOME_RELAYED = "relayed"
    }
}
