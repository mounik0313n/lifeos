package com.vaultflow.shared.store

import com.vaultflow.shared.events.ClarifyRequestedPayload
import com.vaultflow.shared.events.ClarifyResolvedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString

/**
 * Pure projection of `clarify_cards` (Slice 9a). Two LWW groups keyed in `field_hlc`:
 * - `req`: item_id / head / question / options / created_at, from `clarify.requested`;
 * - `res`: status / choice, from `clarify.resolved` (latest resolve by HLC wins).
 * A resolve that arrives before its request creates a placeholder row (no `req` key), so any
 * delivery order converges. created_at comes from the event HLC, never now().
 */
class ClarifyProjector(private val q: RetrievalQueries) {
    fun applyRequested(id: String, hlc: Hlc, p: ClarifyRequestedPayload) = update(id, hlc, "req") { row ->
        row.copy(item_id = p.itemId, head = p.head, question = p.question, options = EventCodec.json.encodeToString(p.options), created_at = hlc.wallMs)
    }

    fun applyResolved(id: String, hlc: Hlc, p: ClarifyResolvedPayload) = update(id, hlc, "res") { row ->
        row.copy(status = if (p.choice == null) STATUS_DISMISSED else STATUS_ANSWERED, choice = p.choice)
    }

    fun clear() {
        q.deleteAllClarify()
    }

    private fun update(id: String, hlc: Hlc, group: String, change: (Clarify_cards) -> Clarify_cards) {
        val existing = q.selectClarifyById(id).executeAsOneOrNull()
            ?: Clarify_cards(id, "", "", "", "[]", STATUS_OPEN, null, 0L, "{}")
        val fieldHlc = EventCodec.json.decodeFromString<Map<String, String>>(existing.field_hlc).toMutableMap()
        val h = hlc.toFixedWidth()
        val prev = fieldHlc[group]
        if (prev != null && h <= prev) return
        fieldHlc[group] = h
        val next = change(existing)
        q.upsertClarify(
            next.id, next.item_id, next.head, next.question, next.options, next.status, next.choice, next.created_at,
            EventCodec.json.encodeToString(fieldHlc.toSortedMap()),
        )
    }

    private fun <V> Map<String, V>.toSortedMap(): Map<String, V> = entries.sortedBy { it.key }.associate { it.key to it.value }

    companion object {
        const val STATUS_OPEN = "open"
        const val STATUS_ANSWERED = "answered"
        const val STATUS_DISMISSED = "dismissed"
    }
}
