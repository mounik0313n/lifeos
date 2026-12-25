package com.vaultflow.shared.store

import com.vaultflow.shared.events.ActionDecidedPayload
import com.vaultflow.shared.events.ActionQueuedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Order-independent projection of `action_queue` (Slice 8c). Two LWW field groups keyed by HLC
 * in `field_hlc`: `queued` (run/step/tool/args/caps/diff/risk/created/expires) and `status`
 * (status + decided_at). `ActionQueued` writes status `needs_approval` only if its HLC beats
 * the stored status HLC, so a decision that arrives FIRST (placeholder row) is never reset, and
 * two decisions resolve by HLC, not by apply order. Timestamps come from event HLC only.
 */
class ActionQueueProjector(
    private val vf: VaultFlowQueries,
    private val brain: BrainQueries,
) {
    private val mapSer = MapSerializer(String.serializer(), String.serializer())

    fun applyQueued(actionId: String, hlc: Hlc, caps: List<CapSource>, p: ActionQueuedPayload) {
        val existing = vf.selectActionQueueById(actionId).executeAsOneOrNull()
        val fh = decode(existing?.field_hlc).toMutableMap()
        val h = hlc.toFixedWidth()
        val takeQueued = fh[QUEUED].let { it == null || h > it }
        val takeStatus = fh[STATUS].let { it == null || h > it }
        if (takeQueued) fh[QUEUED] = h
        if (takeStatus) fh[STATUS] = h
        brain.upsertActionQueueLww(
            id = actionId,
            run_id = if (takeQueued) p.runId else existing?.run_id.orEmpty(),
            plan_step = if (takeQueued) p.planStep else existing?.plan_step.orEmpty(),
            tool = if (takeQueued) p.tool else existing?.tool.orEmpty(),
            args = if (takeQueued) p.argsJson else existing?.args ?: "{}",
            caps = if (takeQueued) EventCodec.encodeCaps(caps) else existing?.caps ?: "[]",
            diff = if (takeQueued) p.diff else existing?.diff.orEmpty(),
            risk = if (takeQueued) p.risk else existing?.risk.orEmpty(),
            status = if (takeStatus) STATUS_PENDING else existing?.status ?: STATUS_PENDING,
            created_at = if (takeQueued) hlc.wallMs else existing?.created_at ?: hlc.wallMs,
            decided_at = if (takeStatus) null else existing?.decided_at,
            expires_at = if (takeQueued) p.expiresAt else existing?.expires_at ?: 0L,
            field_hlc = encode(fh),
        )
    }

    fun applyDecided(hlc: Hlc, p: ActionDecidedPayload) {
        val existing = vf.selectActionQueueById(p.actionId).executeAsOneOrNull()
        val fh = decode(existing?.field_hlc).toMutableMap()
        val h = hlc.toFixedWidth()
        if (fh[STATUS]?.let { h <= it } == true) return
        fh[STATUS] = h
        brain.upsertActionQueueLww(
            id = p.actionId,
            // Placeholder fields (decision arrived before the queue event); filled by applyQueued.
            run_id = existing?.run_id.orEmpty(),
            plan_step = existing?.plan_step.orEmpty(),
            tool = existing?.tool.orEmpty(),
            args = existing?.args ?: "{}",
            caps = existing?.caps ?: "[]",
            diff = existing?.diff.orEmpty(),
            risk = existing?.risk.orEmpty(),
            status = p.status,
            created_at = existing?.created_at ?: 0L,
            decided_at = hlc.wallMs,
            expires_at = existing?.expires_at ?: 0L,
            field_hlc = encode(fh),
        )
    }

    private fun decode(raw: String?): Map<String, String> =
        if (raw.isNullOrBlank()) emptyMap() else EventCodec.json.decodeFromString(mapSer, raw)

    private fun encode(m: Map<String, String>): String =
        EventCodec.json.encodeToString(mapSer, m.entries.sortedBy { it.key }.associate { it.key to it.value })

    companion object {
        const val QUEUED = "queued"
        const val STATUS = "status"
        const val STATUS_PENDING = "needs_approval"
    }
}
