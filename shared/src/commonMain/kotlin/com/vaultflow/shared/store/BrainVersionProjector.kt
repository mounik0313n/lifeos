package com.vaultflow.shared.store

import com.vaultflow.shared.events.BrainApprovalDecidedPayload
import com.vaultflow.shared.events.BrainStageChangedPayload
import com.vaultflow.shared.events.BrainVersionProposedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString

/**
 * Pure projection of `brain_versions` + `brain_stage_history` (Slice 9c). Four LWW groups in
 * `field_hlc`, each won by the highest event HLC:
 * - `proposed`: component / key / scope / node / parent / artifact / reason / created_at;
 * - `stage`: stage / stage_at / stage_reason (from `brain.version_proposed`'s initial stage or `brain.stage_changed`);
 * - `eval`: eval_report (only stage changes that carry a report);
 * - `approval`: approval (initial value from the proposal, then `brain.approval_decided`).
 * A stage change or decision that arrives before its proposal creates a placeholder row (`component = ''`,
 * hidden from every query), so any delivery order converges. `brain_stage_history` is keyed by event id.
 * All timestamps come from event HLCs, never now().
 */
class BrainVersionProjector(private val q: SelfUpdateQueries) {
    fun applyProposed(id: String, node: String, hlc: Hlc, p: BrainVersionProposedPayload) {
        update(id, hlc, mapOf(PROPOSED to true, STAGE to true, APPROVAL to true)) { row, take ->
            var r = row
            if (take.getValue(PROPOSED)) {
                r = r.copy(
                    component = p.component, comp_key = p.key, scope = p.scope, node = node, parent = p.parent,
                    artifact_hash = p.artifactHash, artifact = p.artifact, reason = p.reason, created_at = hlc.wallMs,
                )
            }
            if (take.getValue(STAGE)) r = r.copy(stage = p.stage, stage_at = hlc.wallMs, stage_reason = "proposed")
            if (take.getValue(APPROVAL)) r = r.copy(approval = p.approval)
            r
        }
    }

    fun applyStageChanged(eventId: String, id: String, hlc: Hlc, p: BrainStageChangedPayload) {
        q.insertStageHistory(eventId, p.versionId, p.from, p.to, p.reason, hlc.wallMs)
        val groups = if (p.evalReport != null) mapOf(STAGE to true, EVAL to true) else mapOf(STAGE to true)
        update(id, hlc, groups) { row, take ->
            var r = row
            if (take.getValue(STAGE)) r = r.copy(stage = p.to, stage_at = hlc.wallMs, stage_reason = p.reason)
            if (take[EVAL] == true && p.evalReport != null) r = r.copy(eval_report = p.evalReport)
            r
        }
    }

    fun applyApproval(id: String, hlc: Hlc, p: BrainApprovalDecidedPayload) {
        update(id, hlc, mapOf(APPROVAL to true)) { row, take ->
            if (take.getValue(APPROVAL)) row.copy(approval = p.decision) else row
        }
    }

    fun clear() {
        q.deleteAllBrainVersions()
        q.deleteAllStageHistory()
    }

    /** [groups] = the LWW groups this event writes; the lambda gets, per group, whether this event wins it. */
    private fun update(
        id: String,
        hlc: Hlc,
        groups: Map<String, Boolean>,
        change: (Brain_versions, Map<String, Boolean>) -> Brain_versions,
    ) {
        val existing = q.selectBrainVersionById(id).executeAsOneOrNull() ?: placeholder(id)
        val fh = EventCodec.json.decodeFromString<Map<String, String>>(existing.field_hlc).toMutableMap()
        val h = hlc.toFixedWidth()
        val take = groups.keys.associateWith { g -> fh[g].let { it == null || h > it } }
        if (take.values.none { it }) return
        for ((g, t) in take) if (t) fh[g] = h
        val next = change(existing, take)
        val sorted = fh.entries.sortedBy { it.key }.associate { it.key to it.value }
        q.upsertBrainVersion(
            next.id, next.component, next.comp_key, next.scope, next.node, next.parent, next.artifact_hash, next.artifact,
            next.reason, next.approval, next.stage, next.stage_at, next.stage_reason, next.eval_report, next.created_at,
            EventCodec.json.encodeToString(sorted),
        )
    }

    private fun placeholder(id: String) = Brain_versions(
        id = id, component = "", comp_key = "", scope = "", node = "", parent = null, artifact_hash = "", artifact = "",
        reason = "", approval = "pending", stage = "candidate", stage_at = 0L, stage_reason = "", eval_report = "",
        created_at = 0L, field_hlc = "{}",
    )

    companion object {
        const val PROPOSED = "proposed"
        const val STAGE = "stage"
        const val EVAL = "eval"
        const val APPROVAL = "approval"
    }
}
