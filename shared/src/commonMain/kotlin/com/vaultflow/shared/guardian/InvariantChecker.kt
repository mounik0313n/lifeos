package com.vaultflow.shared.guardian

import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.Events
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Cheap SQL invariants on the LIVE vault (§14 step 2), every cycle. Read-only except the device-local
 * chain head anchor (`local_chain_anchors`). Each returns [CheckResult.Ok] or a [CheckResult.Fail] with a
 * code; metrics are counts only.
 */
class InvariantChecker(
    private val db: VaultFlowDatabase,
    private val deviceAffinity: String,
    private val config: GuardianConfig = GuardianConfig(),
    private val sandbox: (suspend () -> SandboxDb)? = null,
) {
    private val q = db.vaultFlowQueries
    private val g = db.guardianQueries

    /** §7 invariant: armed alarms == future reminders with this device's affinity (same id sets). */
    fun remindersArmed(nowMs: Long): CheckResult {
        val (expected, armed) = db.transactionWithResult {
            q.selectArmableReminders(deviceAffinity, nowMs - ReminderEngine.MISSED_GRACE_MS).executeAsList().map { it.id }.toSet() to
                q.selectAllLocalAlarms().executeAsList().filter { it.os_registered == 1L }.map { it.reminder_id }.toSet()
        }
        val m = mapOf("expected" to "${expected.size}", "armed" to "${armed.size}")
        return if (expected == armed) CheckResult.Ok(m) else CheckResult.Fail("alarms_not_armed", "reminders_armed", m + ("missing" to "${(expected - armed).size}") + ("extra" to "${(armed - expected).size}"))
    }

    fun actionQueueNotStuck(nowMs: Long): CheckResult {
        val stuck = g.countStuckActions(nowMs).executeAsOne()
        return if (stuck == 0L) CheckResult.Ok(mapOf("stuck" to "0")) else CheckResult.Fail("approvals_stuck_past_expiry", "action_queue", mapOf("stuck" to "$stuck"))
    }

    /**
     * Per node: the last [GuardianConfig.chainTailN] events link (`seq` gapless, `prev_hash` = previous
     * `hash`, stored hash recomputes) AND the head has not moved backwards / been rewritten since the last
     * check (independent anchor, HANDOFF "tail truncation" gap). The anchor advances only when all pass.
     */
    fun chainHeads(nowMs: Long): CheckResult {
        val nodes = g.selectEventNodes().executeAsList()
        var checked = 0
        for (node in nodes) {
            val tail = g.selectEventTailForNode(node, config.chainTailN.toLong()).executeAsList().reversed()
            if (tail.isEmpty()) continue
            for ((i, e) in tail.withIndex()) {
                checked++
                if (EventHasher.compute(e.toRawEventRecord()) != e.hash) return CheckResult.Fail("chain_hash_mismatch", "chain_heads", mapOf("seq" to "${e.seq}"))
                if (i > 0) {
                    val prev = tail[i - 1]
                    if (e.seq != prev.seq + 1) return CheckResult.Fail("chain_seq_gap", "chain_heads", mapOf("seq" to "${e.seq}"))
                    if (e.prev_hash != prev.hash) return CheckResult.Fail("chain_prev_hash_mismatch", "chain_heads", mapOf("seq" to "${e.seq}"))
                } else if (e.seq == 0L && e.prev_hash != null) {
                    return CheckResult.Fail("chain_genesis_has_prev", "chain_heads", emptyMap())
                }
            }
            val head = tail.last()
            val anchor = g.selectChainAnchor(node).executeAsOneOrNull()
            if (anchor != null) {
                if (head.seq < anchor.seq) return CheckResult.Fail("chain_head_truncated", "chain_anchor", mapOf("anchor" to "${anchor.seq}", "head" to "${head.seq}"))
                val atAnchor = g.selectEventAtNodeSeq(node, anchor.seq).executeAsOneOrNull()
                if (atAnchor?.hash != anchor.hash) return CheckResult.Fail("chain_anchor_rewritten", "chain_anchor", mapOf("anchor" to "${anchor.seq}"))
            }
        }
        for (node in nodes) {
            val head = g.selectEventTailForNode(node, 1).executeAsOneOrNull() ?: continue
            g.upsertChainAnchor(node, head.seq, head.hash, nowMs)
        }
        return CheckResult.Ok(mapOf("nodes" to "${nodes.size}", "checked" to "$checked"))
    }

    /** The newest HLC must not be > now + tolerance (a past local clock jump poisoned the log, audit #9). */
    fun hlcNotAhead(nowMs: Long): CheckResult {
        val max = q.selectMaxHlc().executeAsOneOrNull()?.let { runCatching { Hlc.parse(it) }.getOrNull() } ?: return CheckResult.Ok()
        val ahead = max.wallMs - nowMs
        return if (ahead <= config.hlcAheadToleranceMs) CheckResult.Ok() else CheckResult.Fail("hlc_ahead_of_clock", "hlc_head", mapOf("aheadMin" to "${ahead / 60_000L}"))
    }

    /** Every `item` entity in the log has exactly one `items` row (placeholders included). */
    fun itemsCount(): CheckResult {
        val (rows, entities) = db.transactionWithResult { g.countItemRows().executeAsOne() to g.countDistinctItemEntities().executeAsOne() }
        val m = mapOf("rows" to "$rows", "entities" to "$entities")
        return if (rows == entities) CheckResult.Ok(m) else CheckResult.Fail("items_count_mismatch", "items_count", m)
    }

    /** FTS row count == non-deleted, non-placeholder items. */
    fun ftsCount(): CheckResult {
        val (fts, items) = db.transactionWithResult { g.countFtsRows().executeAsOne() to g.countIndexableItems().executeAsOne() }
        val m = mapOf("fts" to "$fts", "items" to "$items")
        return if (fts == items) CheckResult.Ok(m) else CheckResult.Fail("fts_count_mismatch", "fts_count", m)
    }

    /**
     * Replays ONE sampled item's events into a fresh sandbox DB and compares the resulting row with the
     * live row. The sample rotates with [cycle]. Never writes the live DB.
     */
    suspend fun sampledReplay(cycle: Long): CheckResult {
        val factory = sandbox ?: return CheckResult.Skipped("no_sandbox")
        val (liveRow, events) = db.transactionWithResult<Pair<Items?, List<Events>>> {
            val n = g.countItemRows().executeAsOne()
            if (n == 0L) return@transactionWithResult null to emptyList()
            val all = g.selectItemIdAtOffset(cycle.mod(n)).executeAsOneOrNull()
            val row = all?.let { q.selectItemByIdRaw(it).executeAsOneOrNull() }
            row to (row?.let { g.selectEventsForEntity(EventStore.ENTITY_ITEM, it.id).executeAsList() } ?: emptyList())
        }
        if (liveRow == null) return CheckResult.Ok(mapOf("sampled" to "0"))
        val sb = factory()
        return try {
            val store = EventStore(sb.db, node = SANDBOX_NODE, clockNowMs = { 0L })
            store.replayInOrder(events.map { it.toRawEventRecord() })
            val replayed = sb.db.vaultFlowQueries.selectItemByIdRaw(liveRow.id).executeAsOneOrNull()
            if (replayed == liveRow) CheckResult.Ok(mapOf("sampled" to "1", "events" to "${events.size}"))
            else CheckResult.Fail("projection_sample_mismatch", "sampled_replay", mapOf("events" to "${events.size}"))
        } finally {
            sb.close()
        }
    }

    /** Clock-skew quarantines must not stay unresolved for more than 24 h (owner has to Accept / Discard). */
    fun quarantineAge(nowMs: Long): CheckResult {
        val oldest = g.selectOldestActiveWarningOfKind(EventStore.WARN_SKEW_QUARANTINE).executeAsOneOrNull()
            ?: return CheckResult.Ok(mapOf("quarantined" to "0"))
        val age = nowMs - oldest.created_at
        return if (age <= config.quarantineMaxAgeMs) CheckResult.Ok(mapOf("quarantined" to "1", "ageMin" to "${age / 60_000L}"))
        else CheckResult.Fail("quarantine_unresolved_gt_24h", "quarantine_age", mapOf("ageMin" to "${age / 60_000L}"))
    }

    fun deadLetters(): CheckResult {
        val n = g.countDeadLetters().executeAsOne()
        return if (n == 0L) CheckResult.Ok(mapOf("deadLetters" to "0")) else CheckResult.Fail("capture_dead_letters", "dead_letter", mapOf("deadLetters" to "$n"))
    }

    companion object {
        const val SANDBOX_NODE = "guardian_sandbox"
    }
}

fun Events.toRawEventRecord(): RawEventRecord = RawEventRecord(
    id = id, hlc = hlc, node = node, seq = seq, v = v.toInt(), type = type, entity = entity, entityId = entity_id,
    payloadBytes = payload, actor = actor, caps = caps, undoOf = undo_of, sagaId = saga_id, hash = hash, prevHash = prev_hash,
)

/** First failure wins; otherwise Ok with merged metrics. Skipped results are ignored. */
fun firstFailure(vararg results: CheckResult): CheckResult {
    val metrics = mutableMapOf<String, String>()
    for (r in results) {
        when (r) {
            is CheckResult.Fail -> return r
            is CheckResult.Ok -> metrics.putAll(r.metrics)
            is CheckResult.Skipped -> Unit
        }
    }
    return CheckResult.Ok(metrics)
}
