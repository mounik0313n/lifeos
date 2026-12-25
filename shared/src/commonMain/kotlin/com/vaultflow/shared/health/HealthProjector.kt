package com.vaultflow.shared.health

import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.HealthEventPayload
import com.vaultflow.shared.events.HealthProfileUpdatedPayload
import com.vaultflow.shared.events.HealthRecordAddedPayload
import com.vaultflow.shared.events.HealthRecordRemovedPayload
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.events.HealthRecordUpdatedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.HealthQueries
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure projection of `health.*` events into `health_profile` / `health_records` (same rules as the
 * Goals projector):
 * - per-field last-writer-wins by event HLC (profile: one HLC per field row; records: `field_hlc`), so any
 *   replay order converges;
 * - removes are tombstones (`deleted`), an undo-generated add only clears the tombstone;
 * - `created_at` = min event wallMs seen (commutative); never `now()`;
 * - `caps` = sorted union of every contributing event's caps (an untrusted touch stays visible).
 */
internal class HealthProjector(private val q: HealthQueries) {

    fun apply(event: Event) {
        val p = event.payload as HealthEventPayload
        when (p) {
            is HealthProfileUpdatedPayload -> applyProfile(event.hlc, event.caps, p.changes)
            is HealthRecordAddedPayload -> applyRecord(
                event.entityId.value, event.hlc, event.caps,
                if (event.undoOf != null) mapOf(F_DELETED to change(JsonPrimitive(0L))) else snapshotFields(p.snapshot),
            )
            is HealthRecordRemovedPayload -> applyRecord(event.entityId.value, event.hlc, event.caps, mapOf(F_DELETED to change(JsonPrimitive(1L))))
            is HealthRecordUpdatedPayload -> applyRecord(event.entityId.value, event.hlc, event.caps, p.changes)
        }
    }

    fun clear() {
        q.deleteAllProfile()
        q.deleteAllHealthRecords()
    }

    /** Current read-model value of [field] for the undo conflict check (`current == event.after`). */
    fun currentFieldValue(payload: HealthEventPayload, entityId: String, field: String): JsonElement? = when (payload) {
        is HealthProfileUpdatedPayload -> q.selectProfileField(field).executeAsOneOrNull()?.let { decode(it.value_json) }
        is HealthRecordUpdatedPayload -> q.selectHealthRecordById(entityId).executeAsOneOrNull()?.let { r ->
            when (field) {
                "kind" -> JsonPrimitive(r.kind)
                "subkind" -> JsonPrimitive(r.subkind)
                "at" -> JsonPrimitive(r.at)
                "v1" -> r.v1?.let(::JsonPrimitive)
                "v2" -> r.v2?.let(::JsonPrimitive)
                "v3" -> r.v3?.let(::JsonPrimitive)
                "label" -> JsonPrimitive(r.label)
                "note" -> JsonPrimitive(r.note)
                "followUpAt" -> r.follow_up_at?.let(::JsonPrimitive)
                "sensitivity" -> JsonPrimitive(r.sensitivity)
                else -> null
            }
        }
        else -> null
    }

    private fun applyProfile(hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val h = hlc.toFixedWidth()
        for ((field, c) in changes) {
            val existing = q.selectProfileField(field).executeAsOneOrNull()
            // Equal HLC = the same event replayed: re-applying it is idempotent.
            if (existing != null && existing.hlc > h) continue
            val mergedCaps = if (existing == null) caps.distinct().sorted() else CapSource.merge(EventCodec.decodeCaps(existing.caps), caps)
            q.upsertProfileField(field, encode(c.after), h, EventCodec.encodeCaps(mergedCaps))
        }
    }

    private fun applyRecord(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val r = q.selectHealthRecordById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var kind = r?.kind ?: ""
        var subkind = r?.subkind ?: ""
        var at = r?.at ?: 0L
        var v1 = r?.v1
        var v2 = r?.v2
        var v3 = r?.v3
        var label = r?.label ?: ""
        var note = r?.note ?: ""
        var followUpAt = r?.follow_up_at
        var sensitivity = r?.sensitivity ?: HealthRecordSnapshot.SENSITIVITY_HEALTH
        var deleted = r?.deleted ?: 0L
        val h = hlc.toFixedWidth()
        for ((field, c) in changes) {
            val prev = fh[field]
            if (prev != null && prev > h) continue
            val v = c.after
            when (field) {
                "kind" -> kind = v.str()
                "subkind" -> subkind = v.str()
                "at" -> at = v.long() ?: 0L
                "v1" -> v1 = v.dbl()
                "v2" -> v2 = v.dbl()
                "v3" -> v3 = v.dbl()
                "label" -> label = v.str()
                "note" -> note = v.str()
                "followUpAt" -> followUpAt = v.long()
                "sensitivity" -> sensitivity = v.str().ifEmpty { HealthRecordSnapshot.SENSITIVITY_HEALTH }
                F_DELETED -> deleted = v.long() ?: 0L
                else -> continue
            }
            fh[field] = h
        }
        val mergedCaps = if (r == null) caps.distinct().sorted() else CapSource.merge(EventCodec.decodeCaps(r.caps), caps)
        val createdAt = if (r == null || r.created_at == 0L) hlc.wallMs else minOf(r.created_at, hlc.wallMs)
        q.upsertHealthRecord(
            id = id, kind = kind, subkind = subkind, at = at, v1 = v1, v2 = v2, v3 = v3, label = label, note = note,
            follow_up_at = followUpAt, sensitivity = sensitivity, caps = EventCodec.encodeCaps(mergedCaps),
            field_hlc = EventCodec.json.encodeToString(fh.entries.sortedBy { it.key }.associate { it.key to it.value }), deleted = deleted, created_at = createdAt,
        )
    }

    private fun snapshotFields(s: HealthRecordSnapshot): Map<String, FieldChange> = mapOf(
        "kind" to change(JsonPrimitive(s.kind)),
        "subkind" to change(JsonPrimitive(s.subkind)),
        "at" to change(JsonPrimitive(s.at)),
        "v1" to change(s.v1?.let(::JsonPrimitive)),
        "v2" to change(s.v2?.let(::JsonPrimitive)),
        "v3" to change(s.v3?.let(::JsonPrimitive)),
        "label" to change(JsonPrimitive(s.label)),
        "note" to change(JsonPrimitive(s.note)),
        "followUpAt" to change(s.followUpAt?.let(::JsonPrimitive)),
        "sensitivity" to change(JsonPrimitive(s.sensitivity)),
        F_DELETED to change(JsonPrimitive(0L)),
    )

    private fun change(after: JsonElement?) = FieldChange(null, after)

    private fun decodeFieldHlc(raw: String): Map<String, String> =
        if (raw.isBlank()) emptyMap() else EventCodec.json.decodeFromString<Map<String, String>>(raw)

    private fun JsonElement?.str(): String = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: ""
    private fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
    private fun JsonElement?.dbl(): Double? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    companion object {
        private const val F_DELETED = "deleted"

        fun encode(e: JsonElement?): String = EventCodec.json.encodeToString(e ?: JsonNull)
        fun decode(raw: String): JsonElement? = EventCodec.json.parseToJsonElement(raw).takeIf { it !is JsonNull }
    }
}
