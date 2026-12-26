package com.vaultflow.shared.skills

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.SkillCreatedPayload
import com.vaultflow.shared.events.SkillDeletedPayload
import com.vaultflow.shared.events.SkillPayload
import com.vaultflow.shared.events.SkillPlanBlock
import com.vaultflow.shared.events.SkillPlanProposedPayload
import com.vaultflow.shared.events.SkillPlanStatusPayload
import com.vaultflow.shared.events.SkillPlanWithdrawnPayload
import com.vaultflow.shared.events.SkillPracticeLoggedPayload
import com.vaultflow.shared.events.SkillPracticeRemovedPayload
import com.vaultflow.shared.events.SkillSuggestionHiddenPayload
import com.vaultflow.shared.events.SkillSuggestionRestoredPayload
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.events.SkillTargetSetPayload
import com.vaultflow.shared.events.SkillUpdatedPayload
import com.vaultflow.shared.model.CapSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** One decoded `skill.*` event (log order = HLC order). [wallMs] = the event's HLC wall time (never `now()`). */
data class SkillEventRecord(
    val eventId: String,
    val entityId: String,
    val wallMs: Long,
    val caps: List<CapSource>,
    val payload: SkillPayload,
)

data class SkillRow(
    val id: String,
    val name: String,
    val area: String,
    val level: Int,
    val keywords: List<String>,
    val caps: Set<CapSource>,
    val createdAt: Long,
    /** (wallMs, level) after every level change, oldest first. */
    val levelHistory: List<Pair<Long, Int>>,
) {
    val userOnly: Boolean get() = CapSource.isTrustedOnly(caps)
}

data class PracticeRow(val id: String, val skillId: String, val minutes: Int, val at: Long)

data class SkillPlanDraft(
    val id: String,
    val weekStart: String,
    val blocks: List<SkillPlanBlock>,
    val status: String,
    val proposedAt: Long,
)

data class SkillState(
    val skills: List<SkillRow>,
    val practice: List<PracticeRow>,
    val target: SkillTargetProfile?,
    val plans: List<SkillPlanDraft>,
    /** True when every `skill.target.set` event so far is USER provenance. */
    val targetUserOnly: Boolean = true,
    /** Suggestion keys the owner hid ("Hide" on a suggested skill; skill-map-dynamic). */
    val hidden: Set<String> = emptySet(),
) {
    val latestDraft: SkillPlanDraft? get() = plans.lastOrNull { it.status == SkillPlanStatusPayload.DRAFT }
}

/**
 * Pure fold of the `skill.*` event log into the skill read model. Deterministic: the same events in HLC order
 * always give the same state (later HLC wins per field = field-level LWW), deletes are tombstones, and an
 * undo-generated create only revives the row.
 */
object SkillFold {
    private class MutSkill(
        val id: String,
        var name: String,
        var area: String,
        var level: Int,
        var keywords: List<String>,
        val caps: MutableSet<CapSource>,
        val createdAt: Long,
        var deleted: Boolean = false,
        val history: MutableList<Pair<Long, Int>> = mutableListOf(),
    )

    private class MutPlan(val id: String, val weekStart: String, val blocks: List<SkillPlanBlock>, val at: Long) {
        var status = SkillPlanStatusPayload.DRAFT
        var withdrawn = false
    }

    fun fold(events: List<SkillEventRecord>): SkillState {
        val skills = LinkedHashMap<String, MutSkill>()
        val practice = LinkedHashMap<String, PracticeRow>()
        val plans = LinkedHashMap<String, MutPlan>()
        var target: SkillTargetProfile? = null
        var targetUserOnly = true
        val hidden = LinkedHashSet<String>()
        for (e in events) {
            when (val p = e.payload) {
                is SkillCreatedPayload -> {
                    val existing = skills[e.entityId]
                    if (existing != null) {
                        existing.deleted = false // undo of a delete revives the row only
                        existing.caps += e.caps
                    } else {
                        val s = p.snapshot
                        skills[e.entityId] = MutSkill(
                            e.entityId, s.name, s.area, s.level.coerceIn(0, MAX_LEVEL), s.keywords, e.caps.toMutableSet(), e.wallMs,
                        ).also { it.history += e.wallMs to it.level }
                    }
                }
                is SkillDeletedPayload -> skills[e.entityId]?.deleted = true
                is SkillUpdatedPayload -> skills[e.entityId]?.let { s ->
                    s.caps += e.caps
                    applyChanges(s, p.changes, e.wallMs)
                }
                is SkillPracticeLoggedPayload -> practice[e.entityId] = PracticeRow(e.entityId, p.skillId, p.minutes, p.at)
                is SkillPracticeRemovedPayload -> practice.remove(e.entityId)
                is SkillTargetSetPayload -> {
                    target = p.after
                    if (!CapSource.isTrustedOnly(e.caps)) targetUserOnly = false
                }
                is SkillPlanProposedPayload -> {
                    val existing = plans[e.entityId]
                    if (existing != null) existing.withdrawn = false else plans[e.entityId] = MutPlan(e.entityId, p.weekStart, p.blocks, e.wallMs)
                }
                is SkillPlanWithdrawnPayload -> plans[e.entityId]?.withdrawn = true
                is SkillPlanStatusPayload -> plans[e.entityId]?.status = p.after
                is SkillSuggestionHiddenPayload -> hidden += p.key
                is SkillSuggestionRestoredPayload -> hidden -= p.key
            }
        }
        return SkillState(
            skills = skills.values.filter { !it.deleted }.map {
                SkillRow(it.id, it.name, it.area, it.level, it.keywords, it.caps.toSet(), it.createdAt, it.history.toList())
            },
            practice = practice.values.filter { it.skillId in skills && skills.getValue(it.skillId).let { s -> !s.deleted } },
            target = target,
            plans = plans.values.filter { !it.withdrawn }.map { SkillPlanDraft(it.id, it.weekStart, it.blocks, it.status, it.at) },
            targetUserOnly = targetUserOnly,
            hidden = hidden.toSet(),
        )
    }

    private fun applyChanges(s: MutSkill, changes: Map<String, FieldChange>, wallMs: Long) {
        for ((field, change) in changes) {
            val v = change.after ?: JsonNull
            when (field) {
                FIELD_LEVEL -> (v as? JsonPrimitive)?.intOrNull?.let {
                    s.level = it.coerceIn(0, MAX_LEVEL)
                    s.history += wallMs to s.level
                }
                FIELD_AREA -> s.area = (v as? JsonPrimitive)?.contentOrNull.orEmpty()
                FIELD_NAME -> (v as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { s.name = it }
                FIELD_KEYWORDS -> s.keywords = keywordsOf(v)
            }
        }
    }

    private fun keywordsOf(v: JsonElement): List<String> =
        (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

    const val MAX_LEVEL = 5
    const val FIELD_LEVEL = "level"
    const val FIELD_AREA = "area"
    const val FIELD_NAME = "name"
    const val FIELD_KEYWORDS = "keywords"
}
