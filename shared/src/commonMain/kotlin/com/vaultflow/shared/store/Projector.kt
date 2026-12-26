package com.vaultflow.shared.store

import com.vaultflow.shared.events.ActionDecidedPayload
import com.vaultflow.shared.events.ActionQueuedPayload
import com.vaultflow.shared.events.ActionRejectedPayload
import com.vaultflow.shared.events.AgentRunRecordedPayload
import com.vaultflow.shared.events.BrainApprovalDecidedPayload
import com.vaultflow.shared.events.BrainStageChangedPayload
import com.vaultflow.shared.events.BrainVersionProposedPayload
import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.ClarifyRequestedPayload
import com.vaultflow.shared.events.ClarifyResolvedPayload
import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.FactSupersededPayload
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventCreatedPayload
import com.vaultflow.shared.events.FixedEventDeletedPayload
import com.vaultflow.shared.events.FieldUpdatePayload
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.GoalDeletedPayload
import com.vaultflow.shared.events.GoalUpdatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.HabitDeletedPayload
import com.vaultflow.shared.events.HabitUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ProjectDeletedPayload
import com.vaultflow.shared.events.ProjectUpdatedPayload
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.events.PlanProposedPayload
import com.vaultflow.shared.events.ReminderCancelledPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.LedgerCategorizedPayload
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.events.CoachCardDismissedPayload
import com.vaultflow.shared.events.CoachCardIssuedPayload
import com.vaultflow.shared.events.DoseSkippedPayload
import com.vaultflow.shared.events.DoseTakenPayload
import com.vaultflow.shared.events.LifeFieldPayload
import com.vaultflow.shared.events.FoodLoggedPayload
import com.vaultflow.shared.events.FoodRemovedPayload
import com.vaultflow.shared.events.LifeLogAddedPayload
import com.vaultflow.shared.events.SlotTemplateAddedPayload
import com.vaultflow.shared.events.SlotTemplateRemovedPayload
import com.vaultflow.shared.events.LifeLogRemovedPayload
import com.vaultflow.shared.events.MedicationAddedPayload
import com.vaultflow.shared.events.MedicationRemovedPayload
import com.vaultflow.shared.events.MedicationStoppedPayload
import com.vaultflow.shared.events.MedicationUpdatedPayload
import com.vaultflow.shared.events.WellbeingLimitSetPayload
import com.vaultflow.shared.events.PersonCreatedPayload
import com.vaultflow.shared.events.PersonDeletedPayload
import com.vaultflow.shared.events.MoneySettingSetPayload
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.SyncAckedPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.events.ExternalRunRecordedPayload
import com.vaultflow.shared.events.PlanDraftProposedPayload
import com.vaultflow.shared.events.PlanDraftStatusPayload
import com.vaultflow.shared.events.PlanDraftWithdrawnPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure projection layer.
 * - Derives ALL timestamps from `event.hlc.wallMs`, never from `now()`.
 * - Per-field LWW for create, update, and delete so any permutation converges.
 * - Out-of-order updates before create insert a placeholder row (`kind = ''`) satisfying all
 *   NOT NULL constraints; placeholder rows are excluded from all item queries and never indexed
 *   in `items_fts`.
 * - `items.caps` = sorted union of all contributing events' envelope caps (conservative: an item
 *   touched by any untrusted event stays untrusted).
 */
class Projector(
    private val queries: VaultFlowQueries,
    goalsQueries: GoalsQueries,
    brainQueries: BrainQueries,
    workQueries: WorkQueries,
    retrievalQueries: RetrievalQueries, // Slice 9a
    memoryQueries: MemoryQueries,
    brainToolsQueries: BrainToolsQueries, // Slice 8d
    selfUpdateQueries: SelfUpdateQueries, // Slice 9c
    connectorsQueries: ConnectorsQueries, // Slice 10
    lifeQueries: LifeQueries, // Life areas + Coach (2026-12-25)
    peopleQueries: PeopleQueries, // Takeout bridge
    healthQueries: HealthQueries, // Health profile + companion
    moneyQueries: MoneyQueries, // Money view
    askRelayQueries: AskRelayQueries, // Ask relay (proposed)
    dayReviewQueries: DayReviewQueries, // Day review (night-day-review)
) {
    private val plan = PlanProjector(queries)
    private val goals = GoalsProjector(goalsQueries) // Slice 5a
    private val actions = ActionQueueProjector(queries, brainQueries) // Slice 8c
    private val signals = SignalProjector(workQueries) // Slice 6
    private val clarify = ClarifyProjector(retrievalQueries) // Slice 9a
    private val memory = MemoryProjector(memoryQueries) // Slice 9b
    private val brainVersions = BrainVersionProjector(selfUpdateQueries) // Slice 9c
    private val drafts = PlanDraftProjector(brainToolsQueries) // Slice 8d
    private val ledger = LedgerProjector(connectorsQueries) // Slice 10
    private val life = LifeProjector(lifeQueries) // Life areas + Coach
    private val people = PeopleProjector(peopleQueries) // Takeout bridge
    private val health = com.vaultflow.shared.health.HealthProjector(healthQueries) // Health profile + companion
    private val money = com.vaultflow.shared.money.MoneyProjector(moneyQueries) // Money view
    private val askRelay = AskRelayProjector(askRelayQueries) // Ask relay (proposed)
    private val dayReviews = DayReviewProjector(dayReviewQueries) // Day review (night-day-review)

    fun apply(event: Event) {
        when (val payload = event.payload) {
            is ItemCreatedPayload -> {
                if (event.undoOf != null) {
                    // Undo-generated ItemCreated affects ONLY deleted = 0 (preserves later edits).
                    applyItemUpdate(
                        id = event.entityId.value,
                        hlc = event.hlc,
                        envelopeCaps = event.caps,
                        changes = mapOf("deleted" to FieldChange(null, JsonPrimitive(0L))),
                    )
                } else {
                    applyItemSnapshot(
                        id = event.entityId.value,
                        hlc = event.hlc,
                        envelopeCaps = event.caps,
                        snapshot = payload.snapshot,
                        deleted = 0L,
                    )
                }
            }
            is ItemDeletedPayload -> {
                // ItemDeleted affects ONLY the deleted field (LWW); its snapshot is informational.
                applyItemUpdate(
                    id = event.entityId.value,
                    hlc = event.hlc,
                    envelopeCaps = event.caps,
                    changes = mapOf("deleted" to FieldChange(null, JsonPrimitive(1L))),
                )
            }
            is ItemUpdatedPayload -> applyItemUpdate(
                id = event.entityId.value,
                hlc = event.hlc,
                envelopeCaps = event.caps,
                changes = payload.changes,
            )
            is ReminderScheduledPayload -> applyReminderScheduled(
                id = event.entityId.value,
                hlc = event.hlc,
                snapshot = payload.snapshot,
                isUndo = event.undoOf != null,
            )
            is ReminderCancelledPayload -> applyReminderCancelled(
                id = event.entityId.value,
                hlc = event.hlc,
            )
            is ReminderFiredPayload -> applyReminderFired(
                id = payload.reminderId,
                firedAt = payload.firedAt,
            )
            // Slice 8c: order-independent LWW by HLC (see ActionQueueProjector).
            is ActionQueuedPayload -> actions.applyQueued(event.entityId.value, event.hlc, event.caps, payload)
            is ActionDecidedPayload -> actions.applyDecided(event.hlc, payload)
            is AgentRunRecordedPayload -> queries.insertAgentRun(
                id = event.entityId.value,
                skill = payload.skill,
                skill_ver = payload.skillVer,
                model = payload.model,
                input_hash = payload.inputHash,
                plan = payload.planJson,
                trace = payload.traceJson,
                outcome = payload.outcome,
                latency_ms = payload.latencyMs,
                at = event.hlc.wallMs,
            )
            is PlanProposedPayload -> plan.applyPlanProposed(event.hlc, payload)
            is PlanBlockUpdatedPayload -> plan.applyBlockUpdate(event.entityId.value, event.hlc, payload.changes)
            is FixedEventCreatedPayload -> plan.applyFixedEventCreated(
                id = event.entityId.value,
                hlc = event.hlc,
                caps = event.caps,
                snapshot = payload.snapshot,
                isUndo = event.undoOf != null,
            )
            is FixedEventDeletedPayload -> plan.applyFixedEventDeleted(event.entityId.value, event.hlc, event.caps)
            is CheckinRecordedPayload -> plan.applyCheckin(event.entityId.value, payload)
            is SignalRecordedPayload -> signals.apply(event.entityId.value, event.node, event.hlc, payload)
            is LedgerEntryRecordedPayload -> ledger.apply(event.entityId.value, event.hlc, event.caps, payload) // Slice 10
            is PersonCreatedPayload -> people.applyCreated(event.entityId.value, event.hlc, event.caps, payload, isUndo = event.undoOf != null) // Takeout bridge
            is PersonDeletedPayload -> people.applyDeleted(event.entityId.value, event.hlc) // Takeout bridge
            is LedgerCategorizedPayload -> money.applyCategorized(event.entityId.value, event.hlc, payload) // Money view
            is MoneySettingSetPayload -> money.applySetting(event.hlc, payload) // Money view
            is com.vaultflow.shared.events.AskRequestedPayload -> askRelay.applyRequested(event, payload) // Ask relay
            is com.vaultflow.shared.events.AskAnsweredPayload -> askRelay.applyAnswered(event.hlc, payload) // Ask relay
            is com.vaultflow.shared.events.DayReviewedPayload -> dayReviews.apply(event, payload) // Day review
            // Slice 5a goals / projects / habits / habit check-ins / block progress.
            is GoalCreatedPayload, is GoalDeletedPayload, is GoalUpdatedPayload,
            is ProjectCreatedPayload, is ProjectDeletedPayload, is ProjectUpdatedPayload,
            is HabitCreatedPayload, is HabitDeletedPayload, is HabitUpdatedPayload,
            is HabitCheckinSetPayload, is PlanBlockProgressPayload -> goals.apply(event)
            // Slice 9a ClarifyCards (LWW by HLC, see ClarifyProjector).
            is ClarifyRequestedPayload -> clarify.applyRequested(event.entityId.value, event.hlc, payload)
            is ClarifyResolvedPayload -> clarify.applyResolved(event.entityId.value, event.hlc, payload)
            // Slice 9b memory tiers (episodes / facts).
            is EpisodeRecordedPayload, is FactAssertedPayload, is FactReinforcedPayload,
            is FactSupersededPayload, is MemoryArchiveSetPayload -> memory.apply(event)
            // Slice 9c self-update versions (LWW by HLC, see BrainVersionProjector).
            is BrainVersionProposedPayload -> brainVersions.applyProposed(event.entityId.value, event.node, event.hlc, payload)
            is BrainStageChangedPayload -> brainVersions.applyStageChanged(event.id.value, event.entityId.value, event.hlc, payload)
            is BrainApprovalDecidedPayload -> brainVersions.applyApproval(event.entityId.value, event.hlc, payload)
            // Slice 8d plan drafts (LWW by HLC, see PlanDraftProjector).
            is PlanDraftProposedPayload ->
                drafts.applyProposed(event.entityId.value, event.hlc, event.caps, payload.snapshot, isUndo = event.undoOf != null)
            is PlanDraftWithdrawnPayload -> drafts.applyWithdrawn(event.entityId.value, event.hlc, event.caps)
            is PlanDraftStatusPayload -> drafts.applyStatus(event.entityId.value, event.hlc, event.caps, payload.after)
            // Life areas + Coach (medications, doses, wellbeing limits, coach cards).
            is MedicationAddedPayload, is MedicationRemovedPayload, is MedicationUpdatedPayload, is MedicationStoppedPayload,
            is DoseTakenPayload, is DoseSkippedPayload, is WellbeingLimitSetPayload,
            is CoachCardIssuedPayload, is CoachCardDismissedPayload,
            is LifeLogAddedPayload, is LifeLogRemovedPayload,
            is FoodLoggedPayload, is FoodRemovedPayload, is SlotTemplateAddedPayload, is SlotTemplateRemovedPayload -> life.apply(event)
            // Irreversible events with no read model. Listed explicitly (no `else`) so a new
            // payload type without a projection is a compile error, not a silent no-op.
            is com.vaultflow.shared.events.HealthEventPayload -> health.apply(event) // Health profile + companion
            is CaptureReceivedPayload, is ActionRejectedPayload, is SyncAckedPayload, is ExternalRunRecordedPayload -> Unit
            is com.vaultflow.shared.events.SkillPayload -> Unit // skill map: in-memory fold of skill.* events (SkillFold), no table
            is com.vaultflow.shared.events.RulePayload -> Unit // owner rules: in-memory fold of rule.* events (UserRuleFold), no table
            // Onboarding: the profile read model is a per-field LWW fold over these events (UserProfileReader), no table.
            is com.vaultflow.shared.events.ProfileSetPayload -> Unit
        }
    }

    /** Clears only event-sourced synced read models; never touches `local_*` tables. */
    fun clearSyncedReadModels() {
        queries.deleteAllItemsFts()
        queries.deleteAllItems()
        queries.deleteAllReminders()
        plan.clear()
        signals.clear()
        ledger.clear() // Slice 10
        life.clear() // Life areas + Coach
        people.clear() // Takeout bridge
        health.clear() // Health profile + companion
        money.clear() // Money view
        askRelay.clear() // Ask relay
        dayReviews.clear() // Day review
        goals.clear()
        memory.clear() // Slice 9b
        queries.deleteAllCards()
        queries.deleteAllActionQueue()
        queries.deleteAllAgentRuns()
        clarify.clear() // Slice 9a
        brainVersions.clear() // Slice 9c
        drafts.clear() // Slice 8d
    }

    /** Slice 8d: current `status` of a plan draft (null if unknown), for undo conflict checks. */
    fun getPlanDraftStatus(draftId: String): String? = drafts.currentStatus(draftId)

    /**
     * H2 Guardian heal rung "rebuild derived": re-derives the standalone `items_fts` index from `items`
     * with exactly the rule [applyItemUpdate] uses (placeholders and deleted rows are never indexed).
     * Touches no event and no other read model.
     */
    fun rebuildFtsFromItems() {
        queries.deleteAllItemsFts()
        for (row in queries.selectAllNonPlaceholderItems().executeAsList()) {
            if (row.deleted == 0L) queries.insertItemFts(id = row.id, title = row.title, body = row.body)
        }
    }

    fun getGoalsFieldValue(payload: FieldUpdatePayload, entityId: String, field: String): JsonElement? =
        if (payload is LifeFieldPayload) life.currentFieldValue(entityId, field) else goals.currentFieldValue(payload, entityId, field)

    /** Life areas: current daily limit of a wellbeing category (undo conflict check). */
    fun getWellbeingLimit(category: String): Int? = life.currentLimit(category)

    fun getHealthFieldValue(payload: com.vaultflow.shared.events.HealthEventPayload, entityId: String, field: String): JsonElement? =
        health.currentFieldValue(payload, entityId, field)

    /** Money view: current override / setting value for the undo-conflict check. */
    fun getMoneyFieldValue(payload: UndoablePayload, entityId: String): JsonElement? = when (payload) {
        is LedgerCategorizedPayload -> money.currentCategory(entityId)
        is MoneySettingSetPayload -> money.currentSetting(payload.key)
        else -> null
    }

    fun getMemoryArchived(target: String, entityId: String): Boolean = memory.currentArchived(target, entityId)

    fun getHabitCheckinDone(entityId: String): Boolean = goals.currentHabitCheckin(entityId)

    fun getPlanBlockFieldValue(blockId: String, field: String): JsonElement? =
        plan.getBlockFieldValue(blockId, field)

    fun getItemFieldValue(itemId: String, field: String): JsonElement? {
        val row = queries.selectItemByIdRaw(itemId).executeAsOneOrNull() ?: return null
        return when (field) {
            "kind" -> JsonPrimitive(row.kind)
            "title" -> JsonPrimitive(row.title)
            "body" -> JsonPrimitive(row.body)
            "area" -> row.area?.let(::JsonPrimitive)
            "projectId" -> row.project_id?.let(::JsonPrimitive)
            "status" -> JsonPrimitive(row.status)
            "priority" -> JsonPrimitive(row.priority)
            "energy" -> row.energy?.let(::JsonPrimitive)
            "estimateMin" -> row.estimate_min?.let(::JsonPrimitive)
            "dueAt" -> row.due_at?.let(::JsonPrimitive)
            "scheduledAt" -> row.scheduled_at?.let(::JsonPrimitive)
            "deleted" -> JsonPrimitive(row.deleted)
            "sensitivity" -> JsonPrimitive(row.sensitivity)
            else -> null
        }
    }

    private fun applyItemSnapshot(
        id: String,
        hlc: Hlc,
        envelopeCaps: List<CapSource>,
        snapshot: ItemSnapshot,
        deleted: Long,
    ) {
        val changes = mapOf(
            "kind" to FieldChange(null, JsonPrimitive(snapshot.kind)),
            "title" to FieldChange(null, JsonPrimitive(snapshot.title)),
            "body" to FieldChange(null, JsonPrimitive(snapshot.body)),
            "area" to FieldChange(null, snapshot.area?.let(::JsonPrimitive)),
            "projectId" to FieldChange(null, snapshot.projectId?.let(::JsonPrimitive)),
            "status" to FieldChange(null, JsonPrimitive(snapshot.status)),
            "priority" to FieldChange(null, JsonPrimitive(snapshot.priority)),
            "energy" to FieldChange(null, snapshot.energy?.let(::JsonPrimitive)),
            "estimateMin" to FieldChange(null, snapshot.estimateMin?.let(::JsonPrimitive)),
            "dueAt" to FieldChange(null, snapshot.dueAt?.let(::JsonPrimitive)),
            "scheduledAt" to FieldChange(null, snapshot.scheduledAt?.let(::JsonPrimitive)),
            "deleted" to FieldChange(null, JsonPrimitive(deleted)),
            "sensitivity" to FieldChange(null, JsonPrimitive(snapshot.sensitivity)),
        )
        applyItemUpdate(id, hlc, envelopeCaps, changes)
    }

    private fun applyItemUpdate(
        id: String,
        hlc: Hlc,
        envelopeCaps: List<CapSource>,
        changes: Map<String, FieldChange>,
    ) {
        val existing = queries.selectItemByIdRaw(id).executeAsOneOrNull()
        val hlcText = hlc.toFixedWidth()
        val fieldHlc: MutableMap<String, String> = if (existing != null) {
            decodeFieldHlc(existing.field_hlc).toMutableMap()
        } else {
            mutableMapOf()
        }

        // Placeholder defaults satisfy all NOT NULL constraints if update arrives before create.
        var kind = existing?.kind ?: ""
        var title = existing?.title ?: ""
        var body = existing?.body ?: ""
        var area = existing?.area
        var projectId = existing?.project_id
        var status = existing?.status ?: "open"
        var priority = existing?.priority ?: 0L
        var energy = existing?.energy
        var estimateMin = existing?.estimate_min
        var dueAt = existing?.due_at
        var scheduledAt = existing?.scheduled_at
        var deleted = existing?.deleted ?: 0L
        var sensitivity = existing?.sensitivity ?: "normal"

        // Commutative timestamps derived exclusively from event HLC wallMs (never now()).
        val createdAt = if (existing != null) minOf(existing.created_at, hlc.wallMs) else hlc.wallMs
        val updatedAt = if (existing != null) maxOf(existing.updated_at, hlc.wallMs) else hlc.wallMs

        // Conservative provenance union: once touched by any untrusted event, stays untrusted.
        val existingCaps = existing?.let { EventCodec.decodeCaps(it.caps) } ?: emptyList()
        val mergedCaps = CapSource.merge(existingCaps, envelopeCaps)

        for ((field, change) in changes) {
            val prevHlc = fieldHlc[field]
            if (prevHlc == null || hlcText > prevHlc) {
                val value = change.after
                when (field) {
                    "kind" -> kind = value.asStringOrEmpty()
                    "title" -> title = value.asStringOrEmpty()
                    "body" -> body = value.asStringOrEmpty()
                    "area" -> area = value.asNullableString()
                    "projectId" -> projectId = value.asNullableString()
                    "status" -> status = value.asStringOrEmpty().ifEmpty { "open" }
                    "priority" -> priority = value.asLongOrNull() ?: 0L
                    "energy" -> energy = value.asLongOrNull()
                    "estimateMin" -> estimateMin = value.asLongOrNull()
                    "dueAt" -> dueAt = value.asLongOrNull()
                    "scheduledAt" -> scheduledAt = value.asLongOrNull()
                    "deleted" -> deleted = value.asLongOrNull() ?: 0L
                    "sensitivity" -> sensitivity = value.asStringOrEmpty().ifEmpty { "normal" }
                }
                fieldHlc[field] = hlcText
            }
        }

        val sortedFieldHlc = fieldHlc.entries.sortedBy { it.key }.associate { it.key to it.value }
        queries.upsertItem(
            id = id,
            kind = kind,
            title = title,
            body = body,
            area = area,
            project_id = projectId,
            status = status,
            priority = priority,
            energy = energy,
            estimate_min = estimateMin,
            due_at = dueAt,
            scheduled_at = scheduledAt,
            created_at = createdAt,
            updated_at = updatedAt,
            caps = EventCodec.encodeCaps(mergedCaps),
            field_hlc = encodeFieldHlc(sortedFieldHlc),
            deleted = deleted,
            sensitivity = sensitivity,
        )

        // Standalone FTS5 maintained explicitly. Placeholder rows (kind == '') and deleted rows
        // are NEVER indexed in items_fts.
        queries.deleteItemFtsById(id)
        if (kind.isNotEmpty() && deleted == 0L) {
            queries.insertItemFts(id = id, title = title, body = body)
        }
    }

    private fun applyReminderScheduled(
        id: String,
        hlc: Hlc,
        snapshot: com.vaultflow.shared.events.ReminderSnapshot,
        isUndo: Boolean,
    ) {
        val changes = if (isUndo) {
            mapOf("cancelled" to FieldChange(null, JsonPrimitive(0L)))
        } else {
            mapOf(
                "itemId" to FieldChange(null, snapshot.itemId?.let(::JsonPrimitive)),
                "fireAt" to FieldChange(null, JsonPrimitive(snapshot.fireAt)),
                "rrule" to FieldChange(null, snapshot.rrule?.let(::JsonPrimitive)),
                "channel" to FieldChange(null, JsonPrimitive(snapshot.channel)),
                "deviceAffinity" to FieldChange(null, JsonPrimitive(snapshot.deviceAffinity)),
                "cancelled" to FieldChange(null, JsonPrimitive(0L)),
            )
        }
        applyReminderUpdate(
            id = id,
            hlc = hlc,
            changes = changes,
            firedAt = snapshot.lastFired,
        )
    }

    private fun applyReminderCancelled(id: String, hlc: Hlc) {
        applyReminderUpdate(
            id = id,
            hlc = hlc,
            changes = mapOf("cancelled" to FieldChange(null, JsonPrimitive(1L))),
            firedAt = null,
        )
    }

    private fun applyReminderFired(id: String, firedAt: Long) {
        val existing = queries.selectReminderById(id).executeAsOneOrNull()
        val newLastFired = existing?.last_fired?.let { maxOf(it, firedAt) } ?: firedAt
        queries.upsertReminder(
            id = id,
            item_id = existing?.item_id,
            fire_at = existing?.fire_at ?: 0L,
            rrule = existing?.rrule,
            channel = existing?.channel ?: "notification",
            device_affinity = existing?.device_affinity ?: "phone",
            last_fired = newLastFired,
            cancelled = existing?.cancelled ?: 0L,
            field_hlc = existing?.field_hlc ?: "{}",
        )
    }

    private fun applyReminderUpdate(
        id: String,
        hlc: Hlc,
        changes: Map<String, FieldChange>,
        firedAt: Long?,
    ) {
        val existing = queries.selectReminderById(id).executeAsOneOrNull()
        val hlcText = hlc.toFixedWidth()
        val fieldHlc = existing?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()

        var itemId = existing?.item_id
        var fireAt = existing?.fire_at ?: 0L
        var rrule = existing?.rrule
        var channel = existing?.channel ?: "notification"
        var deviceAffinity = existing?.device_affinity ?: "phone"
        var cancelled = existing?.cancelled ?: 0L
        val lastFired = when {
            existing?.last_fired != null && firedAt != null -> maxOf(existing.last_fired, firedAt)
            existing?.last_fired != null -> existing.last_fired
            else -> firedAt
        }

        for ((field, change) in changes) {
            val prevHlc = fieldHlc[field]
            if (prevHlc == null || hlcText > prevHlc) {
                val value = change.after
                when (field) {
                    "itemId" -> itemId = value.asNullableString()
                    "fireAt" -> fireAt = value.asLongOrNull() ?: 0L
                    "rrule" -> rrule = value.asNullableString()
                    "channel" -> channel = value.asStringOrEmpty().ifEmpty { "notification" }
                    "deviceAffinity" -> deviceAffinity = value.asStringOrEmpty().ifEmpty { "phone" }
                    "cancelled" -> cancelled = value.asLongOrNull() ?: 0L
                }
                fieldHlc[field] = hlcText
            }
        }

        val sortedFieldHlc = fieldHlc.entries.sortedBy { it.key }.associate { it.key to it.value }
        queries.upsertReminder(
            id = id,
            item_id = itemId,
            fire_at = fireAt,
            rrule = rrule,
            channel = channel,
            device_affinity = deviceAffinity,
            last_fired = lastFired,
            cancelled = cancelled,
            field_hlc = encodeFieldHlc(sortedFieldHlc),
        )
    }

    private fun encodeFieldHlc(map: Map<String, String>): String =
        EventCodec.json.encodeToString(map)

    private fun decodeFieldHlc(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return EventCodec.json.decodeFromString(raw)
    }

    private fun JsonElement?.asStringOrEmpty(): String =
        if (this == null || this is JsonNull) "" else (this as JsonPrimitive).content

    private fun JsonElement?.asNullableString(): String? =
        if (this == null || this is JsonNull) null else (this as JsonPrimitive).content

    private fun JsonElement?.asLongOrNull(): Long? {
        if (this == null || this is JsonNull) return null
        val p = this as JsonPrimitive
        return p.longOrNull ?: p.intOrNull?.toLong() ?: p.content.toLongOrNull() ?: p.int.toLong()
    }
}
