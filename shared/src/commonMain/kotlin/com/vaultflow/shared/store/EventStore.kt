package com.vaultflow.shared.store

import com.vaultflow.shared.events.ActionDecidedPayload
import com.vaultflow.shared.events.ActionQueuedPayload
import com.vaultflow.shared.events.ActionRejectedPayload
import com.vaultflow.shared.events.AgentRunRecordedPayload
import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FieldUpdatePayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.FixedEventCreatedPayload
import com.vaultflow.shared.events.FixedEventDeletedPayload
import com.vaultflow.shared.events.IrreversiblePayload
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.events.PlanProposedPayload
import com.vaultflow.shared.events.PlanDraftProposedPayload
import com.vaultflow.shared.events.PlanDraftStatusPayload
import com.vaultflow.shared.events.PlanDraftWithdrawnPayload
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.events.ReminderCancelledPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.SyncAckedPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.events.UpcasterRegistry
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

sealed interface AppendOutcome {
    data class Applied(val event: Event) : AppendOutcome
    data class Conflict(val warningId: Id, val targetEventId: Id, val field: String) : AppendOutcome
    data class Refused(val reason: String) : AppendOutcome
}

sealed interface RemoteApplyOutcome {
    data class Applied(val event: Event) : RemoteApplyOutcome
    data class Duplicate(val eventId: String) : RemoteApplyOutcome
    data class Quarantined(val node: String, val reason: String) : RemoteApplyOutcome
    data class Held(val node: String, val eventId: String, val reason: String = "") : RemoteApplyOutcome
    data class Rejected(val node: String, val eventId: String, val reason: String) : RemoteApplyOutcome
}

/**
 * Single source of truth event store with:
 * - Single-writer mutex so per-node `seq` is strictly gapless under concurrent appends.
 * - Transactional `append()`: validate -> id+HLC+seq -> JSON -> hash-chain -> INSERT -> Projector.apply.
 * - Pure payload-level undo via `Command.Undo` with 30-day window & ConflictNote warning.
 * - Clock-skew quarantine (>24h) holding all subsequent events from the offending node.
 * - Remote chain checks: rejects own-node spoof; holds gaps and forks (`seq` / `prev_hash`).
 * - All transactions run on [ioDispatcher], never on the caller's thread.
 * - `rebuildProjections()` rebuilding synced read models + `items_fts` without touching `local_*`.
 */
class EventStore(
    private val database: VaultFlowDatabase,
    private val node: String,
    private val clockNowMs: () -> Long,
    private val upcasters: UpcasterRegistry = UpcasterRegistry(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Slice 7b: called after a local append committed at least one event (sync write trigger). */
    private val onLocalAppend: (() -> Unit)? = null,
) {
    private val queries = database.vaultFlowQueries
    val projector = Projector(
        queries, database.goalsQueries, database.brainQueries, database.workQueries, database.retrievalQueries,
        database.memoryQueries, database.brainToolsQueries, database.selfUpdateQueries,
    )
    private val writerMutex = Mutex()

    suspend fun append(
        commands: List<Command>,
        actor: Actor,
        sagaId: Id? = null,
    ): List<AppendOutcome> = writerMutex.withLock {
        withContext(ioDispatcher) {
            val results = mutableListOf<AppendOutcome>()
            database.transaction {
                for (cmd in commands) {
                    results.add(appendSingleInTx(cmd, actor, sagaId))
                }
            }
            if (onLocalAppend != null && results.any { it is AppendOutcome.Applied }) runCatching { onLocalAppend.invoke() }
            results
        }
    }

    suspend fun applyRemote(record: RawEventRecord): RemoteApplyOutcome = writerMutex.withLock {
        withContext(ioDispatcher) {
            var result: RemoteApplyOutcome? = null
            database.transaction {
                // 0. Reject own-node spoofing
                if (record.node == node) {
                    result = RemoteApplyOutcome.Rejected(
                        node = record.node,
                        eventId = record.id,
                        reason = "own-node spoof rejected (local node=$node)",
                    )
                    return@transaction
                }

                // 1. Idempotency
                if (queries.selectEventById(record.id).executeAsOneOrNull() != null) {
                    result = RemoteApplyOutcome.Duplicate(record.id)
                    return@transaction
                }

                // 2. If this remote node is already quarantined, HOLD all later events (not stored/applied).
                val activeQuarantine = queries.selectActiveWarningByKindAndScope(
                    kind = WARN_SKEW_QUARANTINE,
                    scope = record.node,
                ).executeAsOneOrNull()
                if (activeQuarantine != null) {
                    result = RemoteApplyOutcome.Held(
                        node = record.node,
                        eventId = record.id,
                        reason = "node quarantined for clock skew",
                    )
                    return@transaction
                }

                // 3. Clock-skew check (> now + 24h)
                val nowMs = clockNowMs()
                val remoteHlc = Hlc.parse(record.hlc)
                if (remoteHlc.isSkewed(nowMs)) {
                    queries.insertWarningIfAbsent(
                        id = Id.uuidv7(nowMs).value,
                        kind = WARN_SKEW_QUARANTINE,
                        scope = record.node,
                        severity = "warn",
                        message_code = "clock_skew_gt_24h",
                        created_at = nowMs,
                    )
                    result = RemoteApplyOutcome.Quarantined(
                        node = record.node,
                        reason = "event ${record.id} wallMs=${remoteHlc.wallMs} > now+24h ($nowMs)",
                    )
                    return@transaction
                }

                // 4. Chain continuity: seq == lastSeq(node) + 1 and prev_hash == lastHash(node)
                val lastForRemote = queries.selectLastEventForNode(record.node).executeAsOneOrNull()
                val expectedSeq = (lastForRemote?.seq ?: -1L) + 1L
                val expectedPrevHash = lastForRemote?.hash
                if (record.seq != expectedSeq) {
                    result = RemoteApplyOutcome.Held(
                        node = record.node,
                        eventId = record.id,
                        reason = "seq gap for ${record.node}: expected $expectedSeq got ${record.seq}",
                    )
                    return@transaction
                }
                if (record.prevHash != expectedPrevHash) {
                    result = RemoteApplyOutcome.Held(
                        node = record.node,
                        eventId = record.id,
                        reason = "prev_hash mismatch for ${record.node} at seq ${record.seq}",
                    )
                    return@transaction
                }

                // 5. Verify hash of raw stored bytes (never re-serializes payload)
                val computed = EventHasher.compute(record)
                if (computed != record.hash) {
                    result = RemoteApplyOutcome.Rejected(
                        node = record.node,
                        eventId = record.id,
                        reason = "hash mismatch for ${record.id}",
                    )
                    return@transaction
                }

                // 6. Insert raw event & project
                queries.insertEvent(
                    id = record.id,
                    hlc = record.hlc,
                    node = record.node,
                    seq = record.seq,
                    v = record.v.toLong(),
                    type = record.type,
                    entity = record.entity,
                    entity_id = record.entityId,
                    payload = record.payloadBytes,
                    actor = record.actor,
                    caps = record.caps,
                    undo_of = record.undoOf,
                    saga_id = record.sagaId,
                    hash = record.hash,
                    prev_hash = record.prevHash,
                )
                val event = decodeEvent(record)
                projector.apply(event)
                result = RemoteApplyOutcome.Applied(event)
            }
            checkNotNull(result)
        }
    }

    suspend fun resolveQuarantine(remoteNode: String) = writerMutex.withLock {
        withContext(ioDispatcher) {
            val nowMs = clockNowMs()
            queries.resolveWarningByKindAndScope(
                resolved_at = nowMs,
                kind = WARN_SKEW_QUARANTINE,
                scope = remoteNode,
            )
        }
    }

    suspend fun rebuildProjections() = writerMutex.withLock {
        withContext(ioDispatcher) {
            database.transaction {
                projector.clearSyncedReadModels()
                val rows = queries.selectAllEventsOrderedByHlc().executeAsList()
                for (row in rows) {
                    val event = decodeEvent(row.toRawRecord())
                    projector.apply(event)
                }
            }
        }
    }

    suspend fun replayInOrder(events: List<RawEventRecord>) = writerMutex.withLock {
        withContext(ioDispatcher) {
            database.transaction {
                projector.clearSyncedReadModels()
                for (rec in events) {
                    projector.apply(decodeEvent(rec))
                }
            }
        }
    }

    fun readAllRawEvents(): List<RawEventRecord> =
        queries.selectAllEventsOrderedByHlc().executeAsList().map { it.toRawRecord() }

    fun verifyHashChain(): ChainVerificationResult =
        EventHasher.verifyChain(
            queries.selectAllEventsOrderedByHlc().executeAsList()
                .groupBy { it.node }
                .values
                .flatMap { group -> group.sortedBy { it.seq } }
                .map { it.toRawRecord() },
        )

    private fun appendSingleInTx(
        cmd: Command,
        actor: Actor,
        sagaId: Id?,
    ): AppendOutcome {
        val nowMs = clockNowMs()
        return when (cmd) {
            is Command.CreateItem -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ITEM,
                entityId = cmd.itemId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ItemCreatedPayload(cmd.snapshot),
            )
            is Command.UpdateItem -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ITEM,
                entityId = cmd.itemId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ItemUpdatedPayload(cmd.changes),
            )
            is Command.DeleteItem -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ITEM,
                entityId = cmd.itemId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ItemDeletedPayload(cmd.snapshot),
            )
            is Command.ScheduleReminder -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_REMINDER,
                entityId = cmd.reminderId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ReminderScheduledPayload(cmd.snapshot),
            )
            is Command.CancelReminder -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_REMINDER,
                entityId = cmd.reminderId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ReminderCancelledPayload(cmd.snapshot),
            )
            is Command.RecordCapture -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_CAPTURE,
                entityId = cmd.captureId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = CaptureReceivedPayload(cmd.raw, cmd.source),
            )
            is Command.RecordReminderFired -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_REMINDER,
                entityId = cmd.reminderId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ReminderFiredPayload(cmd.reminderId.value, cmd.firedAt),
            )
            is Command.RecordActionRejected -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ACTION,
                entityId = cmd.actionId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ActionRejectedPayload(cmd.actionId.value, cmd.reason),
            )
            is Command.RecordSyncAcked -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_SYNC,
                entityId = Id(cmd.peerNode),
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = SyncAckedPayload(cmd.peerNode, cmd.maxHlc, cmd.maxSeq),
            )
            is Command.QueueAction -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ACTION,
                entityId = cmd.actionId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ActionQueuedPayload(
                    runId = cmd.runId,
                    planStep = cmd.planStep,
                    tool = cmd.tool,
                    argsJson = cmd.argsJson,
                    diff = cmd.diff,
                    risk = cmd.risk,
                    expiresAt = cmd.expiresAt,
                ),
            )
            is Command.DecideAction -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_ACTION,
                entityId = cmd.actionId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = ActionDecidedPayload(cmd.actionId.value, cmd.status),
            )
            is Command.RecordAgentRun -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_AGENT_RUN,
                entityId = cmd.runId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = AgentRunRecordedPayload(
                    skill = cmd.skill,
                    skillVer = cmd.skillVer,
                    model = cmd.model,
                    inputHash = cmd.inputHash,
                    planJson = cmd.planJson,
                    traceJson = cmd.traceJson,
                    outcome = cmd.outcome,
                    latencyMs = cmd.latencyMs,
                ),
            )
            is Command.ProposePlan -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_PLAN_DAY,
                entityId = Id("plan:${cmd.day}"),
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = PlanProposedPayload(
                    day = cmd.day,
                    trigger = cmd.trigger,
                    blocks = cmd.blocks,
                    supersededBlockIds = cmd.supersededBlockIds,
                    notToday = cmd.notToday,
                ),
            )
            is Command.UpdatePlanBlock -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_PLAN_BLOCK,
                entityId = Id(cmd.blockId),
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = PlanBlockUpdatedPayload(cmd.changes),
            )
            is Command.CreateFixedEvent -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_FIXED_EVENT,
                entityId = cmd.fixedEventId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = FixedEventCreatedPayload(cmd.snapshot),
            )
            is Command.DeleteFixedEvent -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_FIXED_EVENT,
                entityId = cmd.fixedEventId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = FixedEventDeletedPayload(cmd.snapshot),
            )
            is Command.RecordCheckin -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_CHECKIN,
                entityId = cmd.checkinId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = CheckinRecordedPayload(kind = cmd.kind, value = cmd.value, at = cmd.at),
            )
            is RecordSignalCommand -> writeEvent(
                nowMs = nowMs,
                entity = ENTITY_SIGNAL,
                entityId = cmd.signalId,
                actor = actor,
                caps = cmd.caps,
                undoOf = null,
                sagaId = sagaId,
                payload = SignalRecordedPayload(cmd.source, cmd.kind, cmd.at, cmd.data, cmd.ttlUntil, cmd.sensitivity),
            )
            // Slice 5a: goals / projects / habits / habit check-ins / block progress.
            is GoalsCommand -> writeEvent(nowMs, cmd.entity, cmd.entityId, actor, cmd.caps, null, sagaId, cmd.payload())
            // Slice 9a: per-command actor (Reflex-filed item inside a user capture batch) + ClarifyCards.
            is AttributedCommand -> appendSingleInTx(cmd.command, cmd.actor, sagaId)
            is ClarifyCommand -> writeEvent(nowMs, cmd.entity, cmd.entityId, actor, cmd.caps, null, sagaId, cmd.payload())
            is MemoryCommand -> writeEvent(nowMs, cmd.entity, cmd.entityId, actor, cmd.caps, null, sagaId, cmd.payload()) // Slice 9b
            is SelfUpdateCommand -> writeEvent(nowMs, cmd.entity, cmd.entityId, actor, cmd.caps, null, sagaId, cmd.payload()) // Slice 9c
            // Slice 8d: plan drafts + EXTERNAL-local audit records.
            is BrainToolCommand -> writeEvent(nowMs, cmd.entity, cmd.entityId, actor, cmd.caps, null, sagaId, cmd.payload())
            is Command.Undo -> appendUndoInTx(cmd.targetEventId, actor, sagaId, nowMs)
        }
    }

    private fun appendUndoInTx(
        targetEventId: Id,
        actor: Actor,
        sagaId: Id?,
        nowMs: Long,
    ): AppendOutcome {
        val targetRow = queries.selectEventById(targetEventId.value).executeAsOneOrNull()
            ?: return AppendOutcome.Refused("Event not found: ${targetEventId.value}")

        val targetEvent = decodeEvent(targetRow.toRawRecord())
        if (targetEvent !is Event.Undoable) {
            return AppendOutcome.Refused("Event is irreversible: ${targetEventId.value}")
        }

        // 30-day undo window check
        if (nowMs - targetEvent.hlc.wallMs > UNDO_WINDOW_MS) {
            return AppendOutcome.Refused("Undo window (30 days) expired for ${targetEventId.value}")
        }

        // Conflict check for per-field updates: current field value must equal event.after
        val payload = targetEvent.payload
        val fieldChanges: Map<String, FieldChange>? = when (payload) {
            is ItemUpdatedPayload -> payload.changes
            is PlanBlockUpdatedPayload -> payload.changes
            is FieldUpdatePayload -> payload.changes // Slice 5a
            is HabitCheckinSetPayload -> mapOf("done" to FieldChange(JsonPrimitive(payload.before), JsonPrimitive(payload.after)))
            is MemoryArchiveSetPayload -> mapOf("archived" to FieldChange(JsonPrimitive(payload.before), JsonPrimitive(payload.after))) // Slice 9b
            // Slice 8d: a draft decision / proposal / withdrawal is undone only if the draft is still in that state.
            is PlanDraftStatusPayload -> mapOf("status" to FieldChange(JsonPrimitive(payload.before), JsonPrimitive(payload.after)))
            is PlanDraftProposedPayload -> mapOf("status" to FieldChange(null, JsonPrimitive(PlanDraftProjector.STATUS_DRAFT)))
            is PlanDraftWithdrawnPayload -> mapOf("status" to FieldChange(null, JsonPrimitive(PlanDraftProjector.STATUS_WITHDRAWN)))
            else -> null
        }
        if (fieldChanges != null) {
            for ((field, change) in fieldChanges) {
                val currentValue = when (payload) {
                    is PlanBlockUpdatedPayload -> projector.getPlanBlockFieldValue(targetEvent.entityId.value, field)
                    is FieldUpdatePayload -> projector.getGoalsFieldValue(payload, targetEvent.entityId.value, field)
                    is HabitCheckinSetPayload -> JsonPrimitive(projector.getHabitCheckinDone(targetEvent.entityId.value))
                    is MemoryArchiveSetPayload -> JsonPrimitive(projector.getMemoryArchived(payload.target, targetEvent.entityId.value))
                    is PlanDraftStatusPayload, is PlanDraftProposedPayload, is PlanDraftWithdrawnPayload ->
                        projector.getPlanDraftStatus(targetEvent.entityId.value)?.let(::JsonPrimitive)
                    else -> projector.getItemFieldValue(targetEvent.entityId.value, field)
                }
                if (!jsonValuesEqual(currentValue, change.after)) {
                    val warningId = Id.uuidv7(nowMs)
                    queries.insertWarningIfAbsent(
                        id = warningId.value,
                        kind = WARN_UNDO_CONFLICT,
                        scope = "${targetEventId.value}:$field",
                        severity = "warn",
                        message_code = "undo_conflict:$field",
                        created_at = nowMs,
                    )
                    return AppendOutcome.Conflict(
                        warningId = warningId,
                        targetEventId = targetEventId,
                        field = field,
                    )
                }
            }
        }

        val inversePayload = payload.inverse()
        return writeEvent(
            nowMs = nowMs,
            entity = targetEvent.entity,
            entityId = targetEvent.entityId,
            actor = actor,
            caps = targetEvent.caps,
            undoOf = targetEventId,
            sagaId = sagaId,
            payload = inversePayload,
        )
    }

    private fun writeEvent(
        nowMs: Long,
        entity: String,
        entityId: Id,
        actor: Actor,
        caps: List<CapSource>,
        undoOf: Id?,
        sagaId: Id?,
        payload: EventPayload,
    ): AppendOutcome.Applied {
        val lastForNode = queries.selectLastEventForNode(node).executeAsOneOrNull()
        val prevMaxHlc = queries.selectMaxHlc().executeAsOneOrNull()?.let { Hlc.parse(it) }
        val hlc = Hlc.next(prevMaxHlc, nowMs, node)
        val seq = (lastForNode?.seq ?: -1L) + 1L
        val prevHash = lastForNode?.hash
        val eventId = Id.uuidv7(hlc.wallMs)
        val capsJson = EventCodec.encodeCaps(caps)
        val payloadBytes = EventCodec.encodePayload(payload)
        val hlcText = hlc.toFixedWidth()
        val type = payload.typeName
        val hash = EventHasher.compute(
            id = eventId.value,
            hlc = hlcText,
            node = node,
            seq = seq,
            v = UpcasterRegistry.CURRENT_VERSION,
            type = type,
            entity = entity,
            entityId = entityId.value,
            actor = actor.value,
            caps = capsJson,
            undoOf = undoOf?.value,
            sagaId = sagaId?.value,
            prevHash = prevHash,
            payloadBytes = payloadBytes,
        )

        queries.insertEvent(
            id = eventId.value,
            hlc = hlcText,
            node = node,
            seq = seq,
            v = UpcasterRegistry.CURRENT_VERSION.toLong(),
            type = type,
            entity = entity,
            entity_id = entityId.value,
            payload = payloadBytes,
            actor = actor.value,
            caps = capsJson,
            undo_of = undoOf?.value,
            saga_id = sagaId?.value,
            hash = hash,
            prev_hash = prevHash,
        )

        val event = when (payload) {
            is UndoablePayload -> Event.Undoable(
                id = eventId,
                hlc = hlc,
                node = node,
                seq = seq,
                v = UpcasterRegistry.CURRENT_VERSION,
                entity = entity,
                entityId = entityId,
                actor = actor,
                caps = caps.distinct().sorted(),
                undoOf = undoOf,
                sagaId = sagaId,
                payload = payload,
                hash = hash,
                prevHash = prevHash,
            )
            is IrreversiblePayload -> Event.Irreversible(
                id = eventId,
                hlc = hlc,
                node = node,
                seq = seq,
                v = UpcasterRegistry.CURRENT_VERSION,
                entity = entity,
                entityId = entityId,
                actor = actor,
                caps = caps.distinct().sorted(),
                undoOf = undoOf,
                sagaId = sagaId,
                payload = payload,
                hash = hash,
                prevHash = prevHash,
            )
        }
        projector.apply(event)
        return AppendOutcome.Applied(event)
    }

    private fun decodeEvent(record: RawEventRecord): Event {
        val (effectiveV, payload) = upcasters.upcastToLatest(record.type, record.v, record.payloadBytes)
        val caps = EventCodec.decodeCaps(record.caps)
        val hlc = Hlc.parse(record.hlc)
        return when (payload) {
            is UndoablePayload -> Event.Undoable(
                id = Id(record.id),
                hlc = hlc,
                node = record.node,
                seq = record.seq,
                v = effectiveV,
                entity = record.entity,
                entityId = Id(record.entityId),
                actor = Actor(record.actor),
                caps = caps,
                undoOf = record.undoOf?.let(::Id),
                sagaId = record.sagaId?.let(::Id),
                payload = payload,
                hash = record.hash,
                prevHash = record.prevHash,
            )
            is IrreversiblePayload -> Event.Irreversible(
                id = Id(record.id),
                hlc = hlc,
                node = record.node,
                seq = record.seq,
                v = effectiveV,
                entity = record.entity,
                entityId = Id(record.entityId),
                actor = Actor(record.actor),
                caps = caps,
                undoOf = record.undoOf?.let(::Id),
                sagaId = record.sagaId?.let(::Id),
                payload = payload,
                hash = record.hash,
                prevHash = record.prevHash,
            )
        }
    }

    private fun jsonValuesEqual(a: JsonElement?, b: JsonElement?): Boolean {
        val normA = if (a is JsonNull) null else a
        val normB = if (b is JsonNull) null else b
        if (normA == null && normB == null) return true
        if (normA == null || normB == null) return false
        if (normA is JsonPrimitive && normB is JsonPrimitive) {
            return normA.content == normB.content
        }
        return normA == normB
    }

    private fun Events.toRawRecord(): RawEventRecord = RawEventRecord(
        id = id,
        hlc = hlc,
        node = node,
        seq = seq,
        v = v.toInt(),
        type = type,
        entity = entity,
        entityId = entity_id,
        payloadBytes = payload,
        actor = actor,
        caps = caps,
        undoOf = undo_of,
        sagaId = saga_id,
        hash = hash,
        prevHash = prev_hash,
    )

    companion object {
        const val UNDO_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L
        const val WARN_SKEW_QUARANTINE = "skew_quarantine"
        const val WARN_UNDO_CONFLICT = "undo_conflict"

        const val ENTITY_ITEM = "item"
        const val ENTITY_REMINDER = "reminder"
        const val ENTITY_CAPTURE = "capture"
        const val ENTITY_ACTION = "action"
        const val ENTITY_AGENT_RUN = "agent_run"
        const val ENTITY_SYNC = "sync"
        const val ENTITY_PLAN_DAY = "plan_day"
        const val ENTITY_PLAN_BLOCK = "plan_block"
        const val ENTITY_FIXED_EVENT = "fixed_event"
        const val ENTITY_CHECKIN = "checkin"
        const val ENTITY_SIGNAL = "signal"
    }
}
