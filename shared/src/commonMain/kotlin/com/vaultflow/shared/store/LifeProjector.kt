package com.vaultflow.shared.store

import com.vaultflow.shared.events.CoachCardDismissedPayload
import com.vaultflow.shared.events.CoachCardIssuedPayload
import com.vaultflow.shared.events.DoseSkippedPayload
import com.vaultflow.shared.events.DoseTakenPayload
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FoodLogSnapshot
import com.vaultflow.shared.events.FoodLoggedPayload
import com.vaultflow.shared.events.FoodRemovedPayload
import com.vaultflow.shared.events.LifeLogAddedPayload
import com.vaultflow.shared.events.LifeLogRemovedPayload
import com.vaultflow.shared.events.MedicationAddedPayload
import com.vaultflow.shared.events.MedicationRemovedPayload
import com.vaultflow.shared.events.MedicationSnapshot
import com.vaultflow.shared.events.MedicationStoppedPayload
import com.vaultflow.shared.events.MedicationUpdatedPayload
import com.vaultflow.shared.events.SlotTemplateAddedPayload
import com.vaultflow.shared.events.SlotTemplateRemovedPayload
import com.vaultflow.shared.events.SlotTemplateSnapshot
import com.vaultflow.shared.events.WellbeingLimitSetPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure projections for the life read models (`medications`, `med_doses`, `wellbeing_limits`, `life_cards`).
 * Same rules as [GoalsProjector]: per-field LWW by event HLC, tombstones, undo-generated add only
 * clears the tombstone, `created_at` = min wallMs; never `now()`. Doses / limits: latest HLC wins;
 * cards: earliest issue wins, dismiss is sticky. Any replay order converges.
 */
internal class LifeProjector(private val q: LifeQueries) {

    fun apply(event: Event) {
        val id = event.entityId.value
        when (val p = event.payload) {
            is MedicationAddedPayload -> applyMed(id, event.hlc, event.caps, if (event.undoOf != null) flag(0) else medFields(p.snapshot))
            is MedicationRemovedPayload -> applyMed(id, event.hlc, event.caps, flag(1))
            is MedicationUpdatedPayload -> applyMed(id, event.hlc, event.caps, p.changes)
            is MedicationStoppedPayload -> applyMed(id, event.hlc, event.caps, p.changes)
            is DoseTakenPayload -> q.upsertDoseLatestWins(id, p.medId, p.slotAt, STATUS_TAKEN, p.at, event.hlc.toFixedWidth())
            is DoseSkippedPayload -> q.upsertDoseLatestWins(id, p.medId, p.slotAt, STATUS_SKIPPED, p.at, event.hlc.toFixedWidth())
            is WellbeingLimitSetPayload -> q.upsertLimitLatestWins(p.category, p.after?.toLong(), event.hlc.toFixedWidth())
            is CoachCardIssuedPayload -> q.upsertCardEarliestWins(
                id, p.kind, p.day, p.title, p.body, p.severity, p.ref, event.hlc.wallMs, EventCodec.encodeCaps(event.caps), event.hlc.toFixedWidth(),
            )
            is CoachCardDismissedPayload -> q.dismissCard(p.cardId)
            is LifeLogAddedPayload -> q.upsertLifeLogLatestWins(id, p.snapshot.area, p.snapshot.key, p.snapshot.minutes.toLong(), p.snapshot.at, 0L, event.hlc.toFixedWidth())
            is LifeLogRemovedPayload -> q.upsertLifeLogLatestWins(id, p.snapshot.area, p.snapshot.key, p.snapshot.minutes.toLong(), p.snapshot.at, 1L, event.hlc.toFixedWidth())
            is FoodLoggedPayload -> food(id, p.snapshot, 0L, event.hlc)
            is FoodRemovedPayload -> food(id, p.snapshot, 1L, event.hlc)
            is SlotTemplateAddedPayload -> slot(id, p.snapshot, 0L, event.hlc)
            is SlotTemplateRemovedPayload -> slot(id, p.snapshot, 1L, event.hlc)
            else -> error("LifeProjector cannot project ${p.typeName}")
        }
    }

    fun clear() {
        q.deleteAllMedications()
        q.deleteAllDoses()
        q.deleteAllLimits()
        q.deleteAllLifeCards()
        q.deleteAllLifeLogs()
        q.deleteAllFoodLogs()
        q.deleteAllSlotTemplates()
    }

    /** Current value for the undo conflict check (`current == event.after`). */
    fun currentFieldValue(entityId: String, field: String): JsonElement? {
        val r = q.selectMedicationById(entityId).executeAsOneOrNull() ?: return null
        return when (field) {
            "name" -> JsonPrimitive(r.name)
            "dose" -> JsonPrimitive(r.dose)
            "times" -> EventCodec.json.parseToJsonElement(r.times)
            "schedule" -> JsonPrimitive(r.schedule)
            "startDay" -> JsonPrimitive(r.start_day)
            "endDay" -> r.end_day?.let(::JsonPrimitive)
            "pillsOnHand" -> r.pills_on_hand?.let(::JsonPrimitive)
            "pillsSetAt" -> r.pills_set_at?.let(::JsonPrimitive)
            "withFood" -> JsonPrimitive(r.with_food != 0L)
            "status" -> JsonPrimitive(r.status)
            else -> null
        }
    }

    private fun food(id: String, s: FoodLogSnapshot, deleted: Long, hlc: Hlc) =
        q.upsertFoodLogLatestWins(id, s.meal, s.name, s.qty, s.kcal.toLong(), s.proteinG, s.at, deleted, hlc.toFixedWidth())

    private fun slot(id: String, s: SlotTemplateSnapshot, deleted: Long, hlc: Hlc) =
        q.upsertSlotTemplateLatestWins(id, s.area, s.label, s.days.joinToString(","), s.startMin.toLong(), s.endMin.toLong(), hlc.wallMs, deleted, hlc.toFixedWidth())

    fun currentLimit(category: String): Int? = q.selectLimit(category).executeAsOneOrNull()?.limit_min?.toInt()

    private fun applyMed(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val r = q.selectMedicationById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var name = r?.name ?: ""
        var dose = r?.dose ?: ""
        var times = r?.times ?: "[]"
        var schedule = r?.schedule ?: "daily"
        var startDay = r?.start_day ?: ""
        var endDay = r?.end_day
        var pills = r?.pills_on_hand
        var pillsSetAt = r?.pills_set_at
        var withFood = r?.with_food ?: 0L
        var status = r?.status ?: "active"
        var deleted = r?.deleted ?: 0L
        val hlcText = hlc.toFixedWidth()
        for ((field, change) in changes) {
            val prev = fh[field]
            if (prev != null && hlcText <= prev) continue
            val v = change.after
            when (field) {
                "name" -> name = v.str()
                "dose" -> dose = v.str()
                "times" -> times = if (v is JsonArray) EventCodec.json.encodeToString(JsonArray.serializer(), v) else "[]"
                "schedule" -> schedule = v.str().ifEmpty { "daily" }
                "startDay" -> startDay = v.str()
                "endDay" -> endDay = v.strOrNull()
                "pillsOnHand" -> pills = v.long()
                "pillsSetAt" -> pillsSetAt = v.long()
                "withFood" -> withFood = v.flag()
                "status" -> status = v.str().ifEmpty { "active" }
                "deleted" -> deleted = v.flag()
                else -> continue
            }
            fh[field] = hlcText
        }
        q.upsertMedication(
            id = id, name = name, dose = dose, times = times, schedule = schedule, start_day = startDay, end_day = endDay,
            pills_on_hand = pills, pills_set_at = pillsSetAt, with_food = withFood, status = status,
            created_at = if (r == null || r.created_at == 0L) hlc.wallMs else minOf(r.created_at, hlc.wallMs),
            caps = EventCodec.encodeCaps(CapSource.merge(EventCodec.decodeCaps(r?.caps), caps)),
            field_hlc = EventCodec.json.encodeToString(fh.entries.sortedBy { it.key }.associate { it.key to it.value }),
            deleted = deleted,
        )
    }

    private fun medFields(s: MedicationSnapshot): Map<String, FieldChange> = mapOf(
        "name" to set(JsonPrimitive(s.name)),
        "dose" to set(JsonPrimitive(s.dose)),
        "times" to set(JsonArray(s.times.map(::JsonPrimitive))),
        "schedule" to set(JsonPrimitive(s.schedule)),
        "startDay" to set(JsonPrimitive(s.startDay)),
        "endDay" to set(s.endDay?.let(::JsonPrimitive)),
        "pillsOnHand" to set(s.pillsOnHand?.let(::JsonPrimitive)),
        "pillsSetAt" to set(s.pillsSetAt?.let(::JsonPrimitive)),
        "withFood" to set(JsonPrimitive(s.withFood)),
        "status" to set(JsonPrimitive(s.status)),
        "deleted" to set(JsonPrimitive(0L)),
    )

    private fun flag(v: Long) = mapOf("deleted" to set(JsonPrimitive(v)))
    private fun set(value: JsonElement?) = FieldChange(before = null, after = value)

    private fun decodeFieldHlc(raw: String): Map<String, String> =
        if (raw.isBlank()) emptyMap() else EventCodec.json.decodeFromString(raw)

    private fun JsonElement?.strOrNull(): String? = if (this == null || this is JsonNull) null else (this as? JsonPrimitive)?.content
    private fun JsonElement?.str(): String = strOrNull() ?: ""
    private fun JsonElement?.long(): Long? {
        if (this == null || this is JsonNull) return null
        val p = this as? JsonPrimitive ?: return null
        return p.longOrNull ?: p.content.toLongOrNull()
    }
    private fun JsonElement?.flag(): Long {
        if (this == null || this is JsonNull) return 0L
        val p = this as? JsonPrimitive ?: return 0L
        p.booleanOrNull?.let { return if (it) 1L else 0L }
        return if ((p.longOrNull ?: 0L) != 0L) 1L else 0L
    }

    companion object {
        const val STATUS_TAKEN = "taken"
        const val STATUS_SKIPPED = "skipped"
    }
}
