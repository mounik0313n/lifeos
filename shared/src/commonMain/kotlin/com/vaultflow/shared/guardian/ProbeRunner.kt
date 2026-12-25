package com.vaultflow.shared.guardian

import com.vaultflow.shared.brain.ApprovalOutcome
import com.vaultflow.shared.brain.ApprovalService
import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.Reader
import com.vaultflow.shared.brain.TaggedValue
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.retrieval.VectorIndex
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import org.kotlincrypto.hash.sha2.SHA256

/** Result of the weekly sandbox `rebuildProjections()` comparison. */
sealed interface RebuildCompare {
    data class Match(val events: Int, val ms: Long) : RebuildCompare

    /** Live read models differ from a rebuild of the same log: [tables] that differ (names only). */
    data class Drift(val tables: List<String>, val events: Int) : RebuildCompare

    /** The sandbox copy itself is broken (chain does not verify / replay threw). The live DB is untouched. */
    data class SandboxCorrupt(val code: String) : RebuildCompare
}

/**
 * Guardian sandbox probes (§14 step 3). Every journey runs in a FRESH sandbox DB from [sandbox], never in
 * the live vault; synthetic text only. [chatProbe] is the Desk brain round-trip (skips honestly when the
 * local model is not running). [onSandboxCopied] is a chaos-test seam (corrupt the sandbox copy).
 */
class ProbeRunner(
    private val sandbox: suspend () -> SandboxDb,
    private val clockNowMs: () -> Long,
    private val chatProbe: (suspend () -> ProbeOutcome)? = null,
    private val onSandboxCopied: ((VaultFlowDatabase) -> Unit)? = null,
) {
    suspend fun runJourneys(): List<ProbeOutcome> = listOf(
        timed("capture_reminder") { captureToReminder(it) },
        timed("approval_undo") { approvalUndo(it) },
        timed("retrieval") { retrievalSanity(it) },
        chatProbe?.let { runCatchingProbe("brain_roundtrip") { it() } } ?: ProbeOutcome("brain_roundtrip", ProbeStatus.SKIP, "no_local_model", 0),
    )

    /**
     * Copies the live event log into a sandbox, verifies its hash chain there, rebuilds all projections
     * there and compares a fingerprint of every synced read model with the live one. The live DB is only
     * READ (one transaction, so a concurrent append cannot cause a false drift).
     */
    suspend fun rebuildCompare(live: VaultFlowDatabase): RebuildCompare {
        val t0 = TimeSource.Monotonic.markNow()
        val (events, liveFp) = live.transactionWithResult {
            live.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList() to ReadModelFingerprint.of(live)
        }
        val sb = sandbox()
        return try {
            sb.db.transaction {
                for (e in events) {
                    sb.db.vaultFlowQueries.insertEvent(e.id, e.hlc, e.node, e.seq, e.v, e.type, e.entity, e.entity_id, e.payload, e.actor, e.caps, e.undo_of, e.saga_id, e.hash, e.prev_hash)
                }
            }
            onSandboxCopied?.invoke(sb.db)
            val store = EventStore(sb.db, node = InvariantChecker.SANDBOX_NODE, clockNowMs = clockNowMs)
            if (store.verifyHashChain() is ChainVerificationResult.Broken) return RebuildCompare.SandboxCorrupt("sandbox_chain_broken")
            try {
                store.rebuildProjections()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                return RebuildCompare.SandboxCorrupt("sandbox_replay_threw:${t::class.simpleName}")
            }
            val rebuilt = ReadModelFingerprint.of(sb.db)
            val diff = liveFp.keys.filter { liveFp[it] != rebuilt[it] }
            if (diff.isEmpty()) RebuildCompare.Match(events.size, t0.elapsedNow().inWholeMilliseconds) else RebuildCompare.Drift(diff, events.size)
        } finally {
            sb.close()
        }
    }

    /** Same sandbox replay as [rebuildCompare] without comparing: proves the log replays before live is rebuilt. */
    suspend fun sandboxReplayOk(live: VaultFlowDatabase): Boolean = when (rebuildCompare(live)) {
        is RebuildCompare.SandboxCorrupt -> false
        is RebuildCompare.Match, is RebuildCompare.Drift -> true
    }

    // ---- journeys (synthetic data, sandbox only) ----

    private suspend fun captureToReminder(db: VaultFlowDatabase): ProbeOutcome {
        val t = clockNowMs()
        val store = EventStore(db, node = PROBE_NODE, clockNowMs = { t })
        val res = CaptureHandler(store, clockNowMs = { t }, deviceAffinity = PROBE_AFFINITY).capture("guardian probe call in 30 mins", source = "guardian_probe")
        val rid = res.scheduledReminderId?.value ?: return fail("capture_reminder", "no_reminder_scheduled")
        val sched = RecordingAlarmScheduler()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = PROBE_AFFINITY, clockNowMs = { t })
        engine.rearmAll(t)
        if (!engine.checkInvariant(t).ok || rid !in sched.armed) return fail("capture_reminder", "not_armed")
        val fireAt = sched.armed.getValue(rid)
        if (!engine.onFired(rid, fireAt)) return fail("capture_reminder", "fire_not_recorded")
        val row = db.vaultFlowQueries.selectReminderById(rid).executeAsOneOrNull()
        return if (row?.last_fired == fireAt) ok("capture_reminder") else fail("capture_reminder", "last_fired_missing")
    }

    private suspend fun approvalUndo(db: VaultFlowDatabase): ProbeOutcome {
        val t = clockNowMs()
        val store = EventStore(db, node = PROBE_NODE, clockNowMs = { t })
        val itemId = Id.uuidv7(t)
        store.append(listOf(Command.CreateItem(itemId, ItemSnapshot("task", "guardian probe task"), listOf(CapSource.USER))), Actor.USER)
        val interp = PlanInterpreter(db, store, { t }, deviceAffinity = PROBE_AFFINITY)
        val plan = Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to itemId.value))))
        val run = interp.run("guardian probe archive", ScriptedPlanner(plan), NoReader)
        val actionId = run.queuedActionIds.singleOrNull() ?: return fail("approval_undo", "not_queued:${run.outcome}")
        val approvals = ApprovalService(db, store, { t }, PROBE_AFFINITY)
        val committed = approvals.approve(actionId) as? ApprovalOutcome.Committed ?: return fail("approval_undo", "approve_failed")
        if (db.vaultFlowQueries.selectItemById(itemId.value).executeAsOneOrNull()?.deleted != 1L) return fail("approval_undo", "not_archived")
        val undo = approvals.undoSaga(committed.sagaId)
        val restored = db.vaultFlowQueries.selectItemById(itemId.value).executeAsOneOrNull()?.deleted == 0L
        return if (undo.undone >= 1 && restored) ok("approval_undo") else fail("approval_undo", "undo_failed")
    }

    private suspend fun retrievalSanity(db: VaultFlowDatabase): ProbeOutcome {
        val t = clockNowMs()
        val store = EventStore(db, node = PROBE_NODE, clockNowMs = { t })
        val titles = listOf("guardian probe dentist appointment", "guardian probe buy paint", "guardian probe gym session")
        val ids = titles.mapIndexed { i, title -> Id("probe-item-$i") to title }
        store.append(ids.map { (id, title) -> Command.CreateItem(id, ItemSnapshot("task", title), listOf(CapSource.USER)) }, Actor.USER)
        val retriever = HybridRetriever(db, VectorIndex(db.retrievalQueries)) { null }
        val top = retriever.search("dentist", RetrievalCaller.VAULT_UI).hits.firstOrNull()?.row?.id
        return if (top == ids[0].first.value) ok("retrieval") else fail("retrieval", "wrong_top_hit")
    }

    private suspend fun timed(name: String, body: suspend (VaultFlowDatabase) -> ProbeOutcome): ProbeOutcome =
        runCatchingProbe(name) {
            val sb = sandbox()
            try {
                body(sb.db)
            } finally {
                sb.close()
            }
        }

    private suspend fun runCatchingProbe(name: String, body: suspend () -> ProbeOutcome): ProbeOutcome {
        val t0 = TimeSource.Monotonic.markNow()
        val out = try {
            body()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ProbeOutcome(name, ProbeStatus.FAIL, "threw:${t::class.simpleName}", 0)
        }
        return out.copy(ms = t0.elapsedNow().inWholeMilliseconds)
    }

    private fun ok(name: String) = ProbeOutcome(name, ProbeStatus.PASS, "ok", 0)

    private fun fail(name: String, code: String) = ProbeOutcome(name, ProbeStatus.FAIL, code, 0)

    private class ScriptedPlanner(private val plan: Plan) : Planner {
        override val modelName: String = "guardian-probe-script"

        override suspend fun plan(request: String, context: List<ContextRow>): Plan = plan
    }

    private object NoReader : Reader {
        override suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>> =
            TaggedValue(emptyMap(), input.caps + CapSource.reader(schema))
    }

    /** In-memory alarm boundary for the sandbox journey (no OS alarm, no timer). */
    private class RecordingAlarmScheduler : PlatformAlarmScheduler {
        val armed = mutableMapOf<String, Long>()

        override fun canScheduleExactAlarms(): Boolean = true

        override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) {
            armed[reminderId] = fireAtMs
        }

        override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
            armed[reminderId] = fireAtMs
        }

        override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
            armed[reminderId] = fireAtMs
        }

        override fun cancelAlarm(reminderId: String, requestCode: Int) {
            armed.remove(reminderId)
        }
    }

    companion object {
        const val PROBE_NODE = "guardian_probe"
        const val PROBE_AFFINITY = "guardian_probe"

        /**
         * Brain round-trip probe: one tiny synthetic generation on the local model (no vault content).
         * SKIP (never PASS) when the server is not running.
         */
        suspend fun llmRoundTrip(executor: LlmExecutor, healthy: suspend () -> Boolean): ProbeOutcome {
            if (!healthy()) return ProbeOutcome("brain_roundtrip", ProbeStatus.SKIP, "llama_offline", 0)
            val r = executor.generate(LlmRequest(rawPrompt = "Reply with the single word OK.", maxTokens = 4, temperature = 0.0, timeoutMs = 30_000L, requestId = "guardian_probe"))
            return when (r) {
                is LlmResult.Success -> if (r.text.isNotBlank()) {
                    ProbeOutcome("brain_roundtrip", ProbeStatus.PASS, "ok", r.latencyMs)
                } else {
                    ProbeOutcome("brain_roundtrip", ProbeStatus.FAIL, "empty_output", r.latencyMs)
                }
                is LlmResult.Failure -> ProbeOutcome("brain_roundtrip", ProbeStatus.FAIL, r.error.code, r.latencyMs)
            }
        }
    }
}

/**
 * Per-table fingerprint of every synced, event-sourced read model: `count:sha256(rows)`. Values are hashes
 * and counts only. `cards` is excluded (no event produces cards; dismissal is device-local).
 */
object ReadModelFingerprint {
    fun of(db: VaultFlowDatabase): Map<String, String> {
        val q = db.vaultFlowQueries
        val gq = db.goalsQueries
        return linkedMapOf(
            "items" to fp(db.guardianQueries.selectAllItemRows().executeAsList()),
            "items_fts" to "${db.guardianQueries.countFtsRows().executeAsOne()}",
            "reminders" to fp(q.selectAllReminders().executeAsList()),
            "plan_blocks" to fp(q.selectAllPlanBlocks().executeAsList()),
            "plan_days" to fp(q.selectAllPlanDays().executeAsList()),
            "fixed_events" to fp(q.selectAllFixedEvents().executeAsList()),
            "checkins" to fp(q.selectAllCheckins().executeAsList()),
            "action_queue" to fp(q.selectAllActions().executeAsList()),
            "agent_runs" to fp(q.selectAllAgentRuns().executeAsList()),
            "goals" to fp(gq.selectAllGoals().executeAsList()),
            "projects" to fp(gq.selectAllProjects().executeAsList()),
            "habits" to fp(gq.selectAllHabits().executeAsList()),
            "habit_checkins" to fp(gq.selectAllHabitCheckins().executeAsList()),
            "plan_block_progress" to fp(gq.selectAllBlockProgress().executeAsList()),
            "signals" to fp(db.workQueries.selectAllSignals().executeAsList()),
            "clarify_cards" to fp(db.retrievalQueries.selectAllClarify().executeAsList()),
        )
    }

    private fun fp(rows: List<Any>): String {
        val h = SHA256()
        for (r in rows.map { it.toString() }.sorted()) {
            h.update(r.encodeToByteArray())
            h.update(byteArrayOf(0))
        }
        return "${rows.size}:${Fingerprint.hex(h.digest()).take(16)}"
    }
}
