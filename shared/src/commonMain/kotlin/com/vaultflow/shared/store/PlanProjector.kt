package com.vaultflow.shared.store

import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanProposedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure projections for the planning read models (`plan_blocks`, `plan_days`, `fixed_events`,
 * `checkins`). Same rules as [Projector]:
 * - every field is last-writer-wins by event HLC (`field_hlc`), so any replay order converges;
 * - deletes are tombstones (`deleted = 1`), never physical deletes;
 * - no `now()`: only event payloads and HLCs are read.
 * `plan.proposed` never writes `locked`; only `plan.block.updated` does.
 */
internal class PlanProjector(private val queries: VaultFlowQueries) {

    fun applyPlanProposed(hlc: Hlc, payload: PlanProposedPayload) {
        for (b in payload.blocks) {
            applyBlockUpdate(
                id = b.blockId,
                hlc = hlc,
                changes = mapOf(
                    "day" to set(JsonPrimitive(b.day)),
                    "startAt" to set(JsonPrimitive(b.startAt)),
                    "endAt" to set(JsonPrimitive(b.endAt)),
                    "itemId" to set(b.itemId?.let(::JsonPrimitive)),
                    "kind" to set(JsonPrimitive(b.kind)),
                    "title" to set(JsonPrimitive(b.title)),
                    "reason" to set(JsonPrimitive(b.reason)),
                    "deleted" to set(JsonPrimitive(0L)),
                ),
            )
        }
        for (id in payload.supersededBlockIds) {
            applyBlockUpdate(id, hlc, mapOf("deleted" to set(JsonPrimitive(1L))))
        }
        val hlcText = hlc.toFixedWidth()
        val existing = queries.selectPlanDay(payload.day).executeAsOneOrNull()
        if (existing == null || hlcText > existing.hlc) {
            queries.upsertPlanDay(
                day = payload.day,
                not_today = EventCodec.json.encodeToString<List<NotTodaySnapshot>>(payload.notToday),
                plan_trigger = payload.trigger,
                hlc = hlcText,
            )
        }
    }

    fun applyBlockUpdate(id: String, hlc: Hlc, changes: Map<String, FieldChange>) {
        val existing = queries.selectPlanBlockById(id).executeAsOneOrNull()
        val hlcText = hlc.toFixedWidth()
        val fieldHlc = existing?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()

        // Placeholder defaults (kind = '') if an update arrives before the proposal that creates it.
        var day = existing?.day ?: ""
        var startAt = existing?.start_at ?: 0L
        var endAt = existing?.end_at ?: 0L
        var itemId = existing?.item_id
        var kind = existing?.kind ?: ""
        var locked = existing?.locked ?: 0L
        var reason = existing?.reason
        var title = existing?.title ?: ""
        var deleted = existing?.deleted ?: 0L

        for ((field, change) in changes) {
            val prev = fieldHlc[field]
            if (prev == null || hlcText > prev) {
                val v = change.after
                when (field) {
                    "day" -> day = v.str()
                    "startAt" -> startAt = v.long() ?: 0L
                    "endAt" -> endAt = v.long() ?: 0L
                    "itemId" -> itemId = v.strOrNull()
                    "kind" -> kind = v.str()
                    "locked" -> locked = v.flag()
                    "reason" -> reason = v.strOrNull()
                    "title" -> title = v.str()
                    "deleted" -> deleted = v.flag()
                    else -> continue
                }
                fieldHlc[field] = hlcText
            }
        }

        queries.upsertPlanBlock(
            id = id,
            day = day,
            start_at = startAt,
            end_at = endAt,
            item_id = itemId,
            kind = kind,
            locked = locked,
            reason = reason,
            title = title,
            field_hlc = encodeFieldHlc(fieldHlc),
            deleted = deleted,
        )
    }

    fun getBlockFieldValue(id: String, field: String): JsonElement? {
        val row = queries.selectPlanBlockById(id).executeAsOneOrNull() ?: return null
        return when (field) {
            "day" -> JsonPrimitive(row.day)
            "startAt" -> JsonPrimitive(row.start_at)
            "endAt" -> JsonPrimitive(row.end_at)
            "itemId" -> row.item_id?.let(::JsonPrimitive)
            "kind" -> JsonPrimitive(row.kind)
            "locked" -> JsonPrimitive(row.locked == 1L)
            "reason" -> row.reason?.let(::JsonPrimitive)
            "title" -> JsonPrimitive(row.title)
            "deleted" -> JsonPrimitive(row.deleted)
            else -> null
        }
    }

    /** Create (full snapshot) or undo-generated create (only `deleted = 0`). */
    fun applyFixedEventCreated(id: String, hlc: Hlc, caps: List<CapSource>, snapshot: FixedEventSnapshot, isUndo: Boolean) {
        val changes = if (isUndo) {
            mapOf("deleted" to set(JsonPrimitive(0L)))
        } else {
            mapOf(
                "title" to set(JsonPrimitive(snapshot.title)),
                "startAt" to set(JsonPrimitive(snapshot.startAt)),
                "endAt" to set(JsonPrimitive(snapshot.endAt)),
                "deleted" to set(JsonPrimitive(0L)),
            )
        }
        applyFixedEventUpdate(id, hlc, caps, changes)
    }

    /** Delete affects ONLY `deleted` (its snapshot is informational), like `ItemDeleted`. */
    fun applyFixedEventDeleted(id: String, hlc: Hlc, caps: List<CapSource>) {
        applyFixedEventUpdate(id, hlc, caps, mapOf("deleted" to set(JsonPrimitive(1L))))
    }

    fun applyCheckin(id: String, payload: CheckinRecordedPayload) {
        queries.insertCheckinIfAbsent(
            id = id,
            kind = payload.kind,
            value_ = payload.value.toLong(),
            at = payload.at,
        )
    }

    fun clear() {
        queries.deleteAllPlanBlocks()
        queries.deleteAllPlanDays()
        queries.deleteAllFixedEvents()
        queries.deleteAllCheckins()
    }

    private fun applyFixedEventUpdate(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val existing = queries.selectFixedEventById(id).executeAsOneOrNull()
        val hlcText = hlc.toFixedWidth()
        val fieldHlc = existing?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var title = existing?.title ?: ""
        var startAt = existing?.start_at ?: 0L
        var endAt = existing?.end_at ?: 0L
        var deleted = existing?.deleted ?: 0L
        val mergedCaps = CapSource.merge(existing?.let { EventCodec.decodeCaps(it.caps) } ?: emptyList(), caps)

        for ((field, change) in changes) {
            val prev = fieldHlc[field]
            if (prev == null || hlcText > prev) {
                val v = change.after
                when (field) {
                    "title" -> title = v.str()
                    "startAt" -> startAt = v.long() ?: 0L
                    "endAt" -> endAt = v.long() ?: 0L
                    "deleted" -> deleted = v.flag()
                    else -> continue
                }
                fieldHlc[field] = hlcText
            }
        }
        queries.upsertFixedEvent(
            id = id,
            title = title,
            start_at = startAt,
            end_at = endAt,
            caps = EventCodec.encodeCaps(mergedCaps),
            field_hlc = encodeFieldHlc(fieldHlc),
            deleted = deleted,
        )
    }

    private fun set(value: JsonElement?) = FieldChange(before = null, after = value)

    private fun encodeFieldHlc(map: Map<String, String>): String =
        EventCodec.json.encodeToString(map.entries.sortedBy { it.key }.associate { it.key to it.value })

    private fun decodeFieldHlc(raw: String): Map<String, String> =
        if (raw.isBlank()) emptyMap() else EventCodec.json.decodeFromString(raw)

    private fun JsonElement?.strOrNull(): String? =
        if (this == null || this is JsonNull) null else (this as JsonPrimitive).content

    private fun JsonElement?.str(): String = strOrNull() ?: ""

    private fun JsonElement?.long(): Long? {
        if (this == null || this is JsonNull) return null
        val p = this as JsonPrimitive
        return p.longOrNull ?: p.content.toLongOrNull()
    }

    /** Booleans and 0/1 integers both map to the 0/1 column value. */
    private fun JsonElement?.flag(): Long {
        if (this == null || this is JsonNull) return 0L
        val p = this as JsonPrimitive
        p.booleanOrNull?.let { return if (it) 1L else 0L }
        return if ((p.longOrNull ?: 0L) != 0L) 1L else 0L
    }
}
