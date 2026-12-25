package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Life areas + Coach (owner decision 2026-12-25): medications, wellbeing limits and coach cards.
 * Fitness and skills reuse `checkin.recorded` (kinds `fitness.<type>` / `skill.<slug>`, value = minutes),
 * skills also reuse goals + habits; medication reminders reuse `reminder.scheduled` (Flow D).
 *
 * - `med.added` ⇄ `med.removed` (tombstone; a remove affects ONLY `deleted`, an undo-generated add ONLY
 *   `deleted = 0`), `med.updated` / `med.stopped` carry per-field before/after → pure swap inverse.
 * - `dose.taken` / `dose.skipped` are Irreversible facts about one scheduled slot; per slot the latest
 *   statement (by HLC) wins, so the user can correct "skipped" with a later "taken".
 * - `wellbeing.limit.set` is Undoable (before/after minutes; null = no limit).
 * - `coach.card.issued` / `coach.card.dismissed` are Irreversible; card ids are deterministic
 *   (`coach:<kind>:<day>[:<ref>]`), so re-running the coach never duplicates a card.
 *
 * Sensitivity: every medication row is `health`. Card text is built in code from numbers and
 * USER-provenance medication names only; it never contains notification / OCR / note text.
 */
@Serializable
data class MedicationSnapshot(
    val name: String,
    val dose: String = "",
    /** IST times of day, `HH:mm`, sorted, distinct, 1..8 entries. */
    val times: List<String>,
    /** Day schedule in the habit format: `daily`, `weekdays`, or `mon,wed,fri`. */
    val schedule: String = "daily",
    /** First IST day (`YYYY-MM-DD`), inclusive. */
    val startDay: String,
    /** Last IST day, inclusive; null = ongoing. */
    val endDay: String? = null,
    /** Doses on hand when [pillsSetAt] was recorded; null = not tracked. */
    val pillsOnHand: Int? = null,
    val pillsSetAt: Long? = null,
    val withFood: Boolean = false,
    val status: String = MED_ACTIVE,
)

const val MED_ACTIVE = "active"
const val MED_STOPPED = "stopped"

@Serializable
@SerialName("med.added")
data class MedicationAddedPayload(val snapshot: MedicationSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = MedicationRemovedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "med.added"
    }
}

@Serializable
@SerialName("med.removed")
data class MedicationRemovedPayload(val snapshot: MedicationSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = MedicationAddedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "med.removed"
    }
}

/** Fields: name, dose, times (JSON array of `HH:mm`), schedule, startDay, endDay, pillsOnHand, pillsSetAt, withFood. */
@Serializable
@SerialName("med.updated")
data class MedicationUpdatedPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload, LifeFieldPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = MedicationUpdatedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "med.updated"
    }
}

/** `status` active → stopped (+ `endDay`). Its inverse (same type, swapped) resumes the medication. */
@Serializable
@SerialName("med.stopped")
data class MedicationStoppedPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload, LifeFieldPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = MedicationStoppedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "med.stopped"
    }
}

/** One scheduled slot taken. Entity id = `dose:<medId>:<slotAt>`. */
@Serializable
@SerialName("dose.taken")
data class DoseTakenPayload(val medId: String, val slotAt: Long, val at: Long) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "dose.taken"
    }
}

@Serializable
@SerialName("dose.skipped")
data class DoseSkippedPayload(val medId: String, val slotAt: Long, val at: Long) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "dose.skipped"
    }
}

/** Daily screen-time limit per category (minutes; null = none). Entity id = `wl:<category>`. */
@Serializable
@SerialName("wellbeing.limit.set")
data class WellbeingLimitSetPayload(val category: String, val before: Int?, val after: Int?) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = copy(before = after, after = before)

    companion object {
        const val TYPE_NAME = "wellbeing.limit.set"
    }
}

/** A coach card (evening review, weekly review, missed dose, low refill). Entity id = card id. */
@Serializable
@SerialName("coach.card.issued")
data class CoachCardIssuedPayload(
    val kind: String,
    val day: String,
    val title: String,
    val body: String,
    val severity: String = "info",
    val ref: String? = null,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "coach.card.issued"
        const val KIND_EVENING = "evening_review"
        const val KIND_WEEKLY = "weekly_review"
        const val KIND_MISSED_DOSE = "missed_dose"
        const val KIND_LOW_REFILL = "low_refill"
    }
}

@Serializable
@SerialName("coach.card.dismissed")
data class CoachCardDismissedPayload(val cardId: String) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "coach.card.dismissed"
    }
}

/** Marker so the undo conflict check routes life field updates to the life projector (not goals). */
interface LifeFieldPayload

/**
 * One logged session (workout or skill practice), minutes at [at]. Replaces `checkin.recorded` for life
 * logs so a mistaken "gym 45 min" can be undone: `life.log.added` ⇄ `life.log.removed`. Both carry the
 * immutable snapshot; only `deleted` is LWW by HLC, so any replay order converges.
 */
@Serializable
data class LifeLogSnapshot(
    /** [LIFE_LOG_FITNESS] or [LIFE_LOG_SKILL]. */
    val area: String,
    /** Slug: `gym`, `run`, `kotlin`, ... */
    val key: String,
    val minutes: Int,
    val at: Long,
)

const val LIFE_LOG_FITNESS = "fitness"
const val LIFE_LOG_SKILL = "skill"

@Serializable
@SerialName("life.log.added")
data class LifeLogAddedPayload(val snapshot: LifeLogSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = LifeLogRemovedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "life.log.added"
    }
}

@Serializable
@SerialName("life.log.removed")
data class LifeLogRemovedPayload(val snapshot: LifeLogSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = LifeLogAddedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "life.log.removed"
    }
}

/**
 * Food / water quick log (Wave 2). kcal and protein are per-serving ESTIMATES from the bundled offline
 * [com.vaultflow.shared.life.NutritionTable] times [qty], frozen at log time. Water uses [name] = [FOOD_WATER]
 * with [qty] = glasses. `food.logged` ⇄ `food.removed`: immutable snapshot, only `deleted` is LWW by HLC.
 */
@Serializable
data class FoodLogSnapshot(
    /** breakfast | lunch | snack | dinner | "" (water). */
    val meal: String,
    val name: String,
    val qty: Double,
    val kcal: Int,
    val proteinG: Double,
    val at: Long,
)

const val FOOD_WATER = "water"

@Serializable
@SerialName("food.logged")
data class FoodLoggedPayload(val snapshot: FoodLogSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = FoodRemovedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "food.logged"
    }
}

@Serializable
@SerialName("food.removed")
data class FoodRemovedPayload(val snapshot: FoodLogSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = FoodLoggedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "food.removed"
    }
}

/**
 * Ideal-week time-slot template (Wave 2): a recurring per-area soft reservation, e.g. gym MO/WE/FR
 * 07:00–08:00 IST. [days] are RFC 5545 codes (MO..SU), [startMin]/[endMin] are IST minutes of the day.
 * The DayPlanner places matching tasks / habits there and keeps others out unless capacity forces it.
 * `slot.template.added` ⇄ `slot.template.removed`; only `deleted` is LWW by HLC.
 */
@Serializable
data class SlotTemplateSnapshot(
    /** fitness | skills | work | health | wellbeing | other. "work" + a label containing "deep" = deep work. */
    val area: String,
    val label: String,
    val days: List<String>,
    val startMin: Int,
    val endMin: Int,
)

@Serializable
@SerialName("slot.template.added")
data class SlotTemplateAddedPayload(val snapshot: SlotTemplateSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SlotTemplateRemovedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "slot.template.added"
    }
}

@Serializable
@SerialName("slot.template.removed")
data class SlotTemplateRemovedPayload(val snapshot: SlotTemplateSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SlotTemplateAddedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "slot.template.removed"
    }
}
