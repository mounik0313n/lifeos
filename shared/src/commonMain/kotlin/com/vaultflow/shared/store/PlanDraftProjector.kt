package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.PlanDraftSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString

/**
 * Pure projection of `plan_drafts` (Slice 8d). Two LWW groups keyed in `field_hlc`:
 * - `content`: day / scope / blocks / superseded / not_today / created_at, from a non-undo `plan.draft.proposed`;
 * - `status`: status / decided_at, from `plan.draft.proposed` (draft), `.withdrawn` (withdrawn), `.status_set` (after).
 * A status event that arrives before its proposal creates a placeholder row (no `content` key), so any delivery
 * order converges. `caps` is the sorted union of every contributing event's caps. Timestamps come from the
 * event HLC, never now().
 */
internal class PlanDraftProjector(private val q: BrainToolsQueries) {
    fun applyProposed(id: String, hlc: Hlc, caps: List<CapSource>, snapshot: PlanDraftSnapshot, isUndo: Boolean) {
        if (!isUndo) {
            update(id, hlc, caps, GROUP_CONTENT) { row ->
                row.copy(
                    day = snapshot.day,
                    scope = snapshot.scope,
                    blocks = EventCodec.json.encodeToString<List<PlanBlockSnapshot>>(snapshot.blocks),
                    superseded = EventCodec.json.encodeToString<List<String>>(snapshot.supersededBlockIds),
                    not_today = EventCodec.json.encodeToString<List<NotTodaySnapshot>>(snapshot.notToday),
                    created_at = hlc.wallMs,
                )
            }
        }
        setStatus(id, hlc, caps, STATUS_DRAFT)
    }

    fun applyWithdrawn(id: String, hlc: Hlc, caps: List<CapSource>) = setStatus(id, hlc, caps, STATUS_WITHDRAWN)

    fun applyStatus(id: String, hlc: Hlc, caps: List<CapSource>, after: String) = setStatus(id, hlc, caps, after)

    fun currentStatus(id: String): String? =
        q.selectPlanDraftById(id).executeAsOneOrNull()?.takeIf { it.field_hlc.contains("\"$GROUP_STATUS\"") }?.status

    fun clear() {
        q.deleteAllPlanDrafts()
    }

    private fun setStatus(id: String, hlc: Hlc, caps: List<CapSource>, status: String) =
        update(id, hlc, caps, GROUP_STATUS) { row ->
            row.copy(status = status, decided_at = if (status == STATUS_DRAFT) null else hlc.wallMs)
        }

    private fun update(id: String, hlc: Hlc, caps: List<CapSource>, group: String, change: (Plan_drafts) -> Plan_drafts) {
        val existing = q.selectPlanDraftById(id).executeAsOneOrNull()
            ?: Plan_drafts(id, "", "day", "[]", "[]", "[]", STATUS_DRAFT, "[]", 0L, null, "{}")
        val fieldHlc = EventCodec.json.decodeFromString<Map<String, String>>(existing.field_hlc).toMutableMap()
        // Provenance is a union over ALL events, independent of LWW (order-independent).
        val mergedCaps = EventCodec.encodeCaps(CapSource.merge(EventCodec.decodeCaps(existing.caps), caps))
        val h = hlc.toFixedWidth()
        val prev = fieldHlc[group]
        val next = if (prev != null && h <= prev) {
            existing
        } else {
            fieldHlc[group] = h
            change(existing)
        }
        q.upsertPlanDraft(
            next.id, next.day, next.scope, next.blocks, next.superseded, next.not_today, next.status, mergedCaps,
            next.created_at, next.decided_at,
            EventCodec.json.encodeToString(fieldHlc.entries.sortedBy { it.key }.associate { it.key to it.value }),
        )
    }

    companion object {
        const val GROUP_CONTENT = "content"
        const val GROUP_STATUS = "status"
        const val STATUS_DRAFT = "draft"
        const val STATUS_ACCEPTED = "accepted"
        const val STATUS_REJECTED = "rejected"
        const val STATUS_WITHDRAWN = "withdrawn"
    }
}
