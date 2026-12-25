package com.vaultflow.shared.store

import com.vaultflow.shared.events.CoachCardDismissedPayload
import com.vaultflow.shared.events.CoachCardIssuedPayload
import com.vaultflow.shared.events.DoseSkippedPayload
import com.vaultflow.shared.events.DoseTakenPayload
import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FoodLogSnapshot
import com.vaultflow.shared.events.FoodLoggedPayload
import com.vaultflow.shared.events.LifeLogAddedPayload
import com.vaultflow.shared.events.LifeLogSnapshot
import com.vaultflow.shared.events.MedicationAddedPayload
import com.vaultflow.shared.events.MedicationSnapshot
import com.vaultflow.shared.events.MedicationStoppedPayload
import com.vaultflow.shared.events.MedicationUpdatedPayload
import com.vaultflow.shared.events.SlotTemplateAddedPayload
import com.vaultflow.shared.events.SlotTemplateRemovedPayload
import com.vaultflow.shared.events.SlotTemplateSnapshot
import com.vaultflow.shared.events.WellbeingLimitSetPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Life areas + Coach commands (owner decision 2026-12-25). A sealed sub-family of [Command] so
 * `EventStore.append()` has a single dispatch branch; each names its entity, id, caps and payload.
 */
sealed interface LifeCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): EventPayload

    data class AddMedication(val medId: Id, val snapshot: MedicationSnapshot, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_MED
        override val entityId get() = medId
        override fun payload() = MedicationAddedPayload(snapshot)
    }

    data class UpdateMedication(val medId: Id, val changes: Map<String, FieldChange>, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_MED
        override val entityId get() = medId
        override fun payload() = MedicationUpdatedPayload(changes)
    }

    data class StopMedication(val medId: Id, val changes: Map<String, FieldChange>, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_MED
        override val entityId get() = medId
        override fun payload() = MedicationStoppedPayload(changes)
    }

    data class RecordDose(
        val medId: String,
        val slotAt: Long,
        val taken: Boolean,
        val at: Long,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : LifeCommand {
        override val entity get() = ENTITY_DOSE
        override val entityId get() = Id(doseId(medId, slotAt))
        override fun payload(): EventPayload = if (taken) DoseTakenPayload(medId, slotAt, at) else DoseSkippedPayload(medId, slotAt, at)
    }

    data class SetWellbeingLimit(val category: String, val before: Int?, val after: Int?, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_LIMIT
        override val entityId get() = Id("wl:$category")
        override fun payload() = WellbeingLimitSetPayload(category, before, after)
    }

    data class IssueCard(val cardId: String, val card: CoachCardIssuedPayload, override val caps: List<CapSource>) : LifeCommand {
        override val entity get() = ENTITY_CARD
        override val entityId get() = Id(cardId)
        override fun payload() = card
    }

    /** Workout or skill session (`life.log.added`, Undoable). */
    data class AddLog(val logId: Id, val snapshot: LifeLogSnapshot, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_LOG
        override val entityId get() = logId
        override fun payload() = LifeLogAddedPayload(snapshot)
    }

    /** Meal item or water (`food.logged`, Undoable). */
    data class AddFood(val logId: Id, val snapshot: FoodLogSnapshot, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_FOOD
        override val entityId get() = logId
        override fun payload() = FoodLoggedPayload(snapshot)
    }

    /** Ideal-week slot template (`slot.template.added`, Undoable; remove = undo or [RemoveSlotTemplate]). */
    data class AddSlotTemplate(val templateId: Id, val snapshot: SlotTemplateSnapshot, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_SLOT
        override val entityId get() = templateId
        override fun payload() = SlotTemplateAddedPayload(snapshot)
    }

    data class RemoveSlotTemplate(val templateId: Id, val snapshot: SlotTemplateSnapshot, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_SLOT
        override val entityId get() = templateId
        override fun payload() = SlotTemplateRemovedPayload(snapshot)
    }

    data class DismissCard(val cardId: String, override val caps: List<CapSource> = listOf(CapSource.USER)) : LifeCommand {
        override val entity get() = ENTITY_CARD
        override val entityId get() = Id(cardId)
        override fun payload() = CoachCardDismissedPayload(cardId)
    }

    companion object {
        const val ENTITY_MED = "medication"
        const val ENTITY_DOSE = "med_dose"
        const val ENTITY_LIMIT = "wellbeing_limit"
        const val ENTITY_CARD = "coach_card"
        const val ENTITY_LOG = "life_log"
        const val ENTITY_FOOD = "food_log"
        const val ENTITY_SLOT = "slot_template"

        /** Daily targets reuse `wellbeing.limit.set` (Undoable, LWW) under a `target.` category. */
        const val TARGET_KCAL = "target.kcal"
        const val TARGET_PROTEIN = "target.protein"
        const val TARGET_WATER = "target.water"
        const val TARGET_PREFIX = "target."

        fun doseId(medId: String, slotAt: Long) = "dose:$medId:$slotAt"
    }
}
