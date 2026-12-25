package com.vaultflow.shared.life

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.SlotTemplateDraft
import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FoodLogSnapshot
import com.vaultflow.shared.events.SlotTemplateSnapshot
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.LIFE_LOG_FITNESS
import com.vaultflow.shared.events.LIFE_LOG_SKILL
import com.vaultflow.shared.events.LifeLogSnapshot
import com.vaultflow.shared.events.MED_ACTIVE
import com.vaultflow.shared.events.MED_STOPPED
import com.vaultflow.shared.events.MedicationSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** What the user typed to add / edit a medication (all text; validated here). */
data class MedicationInput(
    val name: String,
    val dose: String = "",
    val times: String,
    val schedule: String = "daily",
    val startDay: String? = null,
    val endDay: String? = null,
    val pillsOnHand: Int? = null,
    val withFood: Boolean = false,
)

sealed interface LifeResult {
    data class Ok(val id: String, val eventIds: List<String>) : LifeResult
    data class Rejected(val reason: String) : LifeResult
}

/**
 * Life areas write side (owner decision 2026-12-25). Every change is a command through
 * [EventStore.append]; reminders reuse Flow D (`reminder.scheduled` with channel [MedSchedule.CHANNEL]).
 * [reconcileReminders] is the single place that makes the reminder rows match the medications
 * (add, edit times, stop, course end, undo, sync arrival), so every mutation ends with it.
 */
class LifeService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String = "phone",
    private val onReminderScheduled: (reminderId: String, fireAtMs: Long) -> Unit = { _, _ -> },
    private val onReminderCancelled: (reminderId: String) -> Unit = {},
) {
    private val life = database.lifeQueries
    private val vf = database.vaultFlowQueries
    private val goals = database.goalsQueries
    private val mutex = Mutex()

    fun medications(includeStopped: Boolean = true): List<Med> =
        life.selectLiveMedications().executeAsList().mapNotNull(Med::from).filter { includeStopped || it.active }

    // ---------------- medications ----------------

    suspend fun addMedication(input: MedicationInput): LifeResult {
        val now = clockNowMs()
        val snap = validate(input, now) ?: return LifeResult.Rejected(lastError)
        val id = Id.uuidv7(now)
        val r = append(LifeCommand.AddMedication(id, snap))
        if (r is LifeResult.Ok) reconcileReminders(now)
        return if (r is LifeResult.Ok) r.copy(id = id.value) else r
    }

    suspend fun updateMedication(medId: String, input: MedicationInput): LifeResult {
        val now = clockNowMs()
        val cur = life.selectMedicationById(medId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return LifeResult.Rejected("not_found")
        val snap = validate(input.copy(startDay = input.startDay ?: cur.start_day), now) ?: return LifeResult.Rejected(lastError)
        val changes = buildMap {
            fun put(f: String, before: kotlinx.serialization.json.JsonElement?, after: kotlinx.serialization.json.JsonElement?) {
                if (before != after) this[f] = FieldChange(before, after)
            }
            put("name", JsonPrimitive(cur.name), JsonPrimitive(snap.name))
            put("dose", JsonPrimitive(cur.dose), JsonPrimitive(snap.dose))
            put("times", JsonArray(MedSchedule.decodeTimes(cur.times).map { JsonPrimitive(MedSchedule.hhmm(it)) }), JsonArray(snap.times.map(::JsonPrimitive)))
            put("schedule", JsonPrimitive(cur.schedule), JsonPrimitive(snap.schedule))
            put("startDay", JsonPrimitive(cur.start_day), JsonPrimitive(snap.startDay))
            put("endDay", cur.end_day?.let(::JsonPrimitive), snap.endDay?.let(::JsonPrimitive))
            put("withFood", JsonPrimitive(cur.with_food != 0L), JsonPrimitive(snap.withFood))
            if (input.pillsOnHand != null && input.pillsOnHand.toLong() != cur.pills_on_hand) {
                put("pillsOnHand", cur.pills_on_hand?.let(::JsonPrimitive), JsonPrimitive(input.pillsOnHand))
                put("pillsSetAt", cur.pills_set_at?.let(::JsonPrimitive), JsonPrimitive(now))
            }
        }
        if (changes.isEmpty()) return LifeResult.Ok(medId, emptyList())
        val r = append(LifeCommand.UpdateMedication(Id(medId), changes))
        reconcileReminders(now)
        return r
    }

    /** Refill: sets doses on hand now (count restarts from this moment). */
    suspend fun setPillsOnHand(medId: String, pills: Int): LifeResult {
        if (pills !in 0..10_000) return LifeResult.Rejected("pills_out_of_range")
        val cur = life.selectMedicationById(medId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return LifeResult.Rejected("not_found")
        val now = clockNowMs()
        return append(
            LifeCommand.UpdateMedication(
                Id(medId),
                mapOf(
                    "pillsOnHand" to FieldChange(cur.pills_on_hand?.let(::JsonPrimitive), JsonPrimitive(pills)),
                    "pillsSetAt" to FieldChange(cur.pills_set_at?.let(::JsonPrimitive), JsonPrimitive(now)),
                ),
            ),
        )
    }

    suspend fun stopMedication(medId: String): LifeResult {
        val now = clockNowMs()
        val cur = life.selectMedicationById(medId).executeAsOneOrNull()?.takeIf { it.deleted == 0L && it.status == MED_ACTIVE }
            ?: return LifeResult.Rejected("not_active")
        val today = IstTime.toLocalDateTime(now).date.toString()
        val r = append(
            LifeCommand.StopMedication(
                Id(medId),
                mapOf(
                    "status" to FieldChange(JsonPrimitive(MED_ACTIVE), JsonPrimitive(MED_STOPPED)),
                    "endDay" to FieldChange(cur.end_day?.let(::JsonPrimitive), JsonPrimitive(today)),
                ),
            ),
        )
        reconcileReminders(now)
        return r
    }

    /** Taken / skipped for one slot (Life screen, capture, notification Done). Irreversible; a later statement wins. */
    suspend fun recordDose(medId: String, slotAt: Long, taken: Boolean): LifeResult {
        val med = life.selectMedicationById(medId).executeAsOneOrNull()?.let(Med::from) ?: return LifeResult.Rejected("not_found")
        val now = clockNowMs()
        if (slotAt > now + 60L * 60_000L) return LifeResult.Rejected("slot_in_future")
        if (slotAt !in MedSchedule.slots(med, slotAt, slotAt + 1)) return LifeResult.Rejected("not_a_slot")
        return append(LifeCommand.RecordDose(medId, slotAt, taken, now))
    }

    /** "took my BP tablet": the latest due slot of the best-matching active medication. */
    suspend fun recordTakenByName(query: String): LifeResult {
        val now = clockNowMs()
        val med = LifeCapture.matchMedication(query, medications(includeStopped = false)) ?: return LifeResult.Rejected("no_medication_match")
        // Latest UNMARKED slot from the last 24 h up to 60 min ahead (early "took it" counts for the coming slot).
        val marked = life.selectDosesBetween(now - 86_400_000L, now + 3_600_001L).executeAsList().filter { it.med_id == med.id }.map { it.slot_at }.toSet()
        val slot = MedSchedule.slots(med, now - 86_400_000L, now + 3_600_001L).filter { it !in marked }.maxOrNull()
            ?: return LifeResult.Rejected("nothing_due")
        return append(LifeCommand.RecordDose(med.id, slot, true, now))
    }

    /**
     * Makes Flow D match the medications: every time of an active, in-course medication has a live recurring
     * reminder; everything else is cancelled. Existing live reminders keep their device affinity.
     */
    suspend fun reconcileReminders(now: Long = clockNowMs()): Int = mutex.withLock {
        var changed = 0
        for (row in life.selectAllMedications().executeAsList()) {
            val med = Med.from(row)
            val wanted: Map<String, Long> = if (med == null || !med.active || row.deleted != 0L) emptyMap() else
                med.times.mapNotNull { t -> MedSchedule.nextFireAt(med, t, now)?.let { MedSchedule.reminderId(med.id, t) to it } }.toMap()
            val existing = database.lifeQueries.selectRemindersForItem(row.id).executeAsList()
            for (rem in existing) {
                val isSeries = MedSchedule.parseReminderId(rem.id) != null
                val stale = rem.id !in wanted && (isSeries || med == null || !med.active)
                if (stale && rem.cancelled == 0L) {
                    eventStore.append(listOf(Command.CancelReminder(Id(rem.id), ReminderSnapshot(rem.item_id, rem.fire_at, rem.rrule, rem.channel, rem.device_affinity, rem.last_fired))), Actor.SYSTEM)
                    onReminderCancelled(rem.id)
                    changed++
                }
            }
            val rrule = med?.let { MedSchedule.rrule(it.schedule) }
            for ((rid, fireAt) in wanted) {
                val rem = existing.firstOrNull { it.id == rid }
                if (rem != null && rem.cancelled == 0L && rem.rrule == rrule && rem.fire_at > now - MedSchedule.GRACE_MS) continue
                eventStore.append(
                    listOf(Command.ScheduleReminder(Id(rid), ReminderSnapshot(row.id, fireAt, rrule, MedSchedule.CHANNEL, rem?.device_affinity ?: MedSchedule.REMINDER_AFFINITY, rem?.last_fired))),
                    Actor.SYSTEM,
                )
                if ((rem?.device_affinity ?: MedSchedule.REMINDER_AFFINITY) == deviceAffinity) onReminderScheduled(rid, fireAt)
                changed++
            }
        }
        changed
    }

    // ---------------- fitness / skills ----------------

    suspend fun logWorkout(type: String, minutes: Int, at: Long = clockNowMs()): LifeResult {
        if (minutes !in 1..600) return LifeResult.Rejected("minutes_out_of_range")
        val slug = LifeCapture.slug(type).ifEmpty { "workout" }
        return appendCmd(LifeCommand.AddLog(Id.uuidv7(at), LifeLogSnapshot(LIFE_LOG_FITNESS, slug, minutes, at)))
    }

    /** Minutes on a skill; also ticks today's "Practice <skill>" habit when one exists. */
    suspend fun logSkill(skill: String, minutes: Int, at: Long = clockNowMs()): LifeResult {
        if (minutes !in 1..720) return LifeResult.Rejected("minutes_out_of_range")
        val slug = LifeCapture.slug(skill).ifEmpty { return LifeResult.Rejected("skill_required") }
        val cmds = mutableListOf<Command>(LifeCommand.AddLog(Id.uuidv7(at), LifeLogSnapshot(LIFE_LOG_SKILL, slug, minutes, at)))
        val day = IstTime.toLocalDateTime(at).date.toString()
        practiceHabitId(slug)?.let { hid ->
            val done = goals.selectHabitCheckinById(GoalsCommand.habitCheckinId(hid, day)).executeAsOneOrNull()?.done == 1L
            if (!done) cmds += GoalsCommand.SetHabitCheckin(hid, day, before = false, after = true)
        }
        return appendAll(cmds)
    }

    /** Skill = goal (area `skills`, target minutes/week) + practice habit. */
    suspend fun addSkill(name: String, weeklyTargetMin: Int, schedule: String = "daily", sessionMin: Int = 30): LifeResult {
        val clean = name.trim().take(60)
        if (clean.isEmpty()) return LifeResult.Rejected("skill_required")
        if (weeklyTargetMin !in 10..3000) return LifeResult.Rejected("target_out_of_range")
        val sched = HabitSchedule.normalize(schedule) ?: return LifeResult.Rejected("bad_schedule")
        val now = clockNowMs()
        val goalId = Id.uuidv7(now)
        return appendAll(
            listOf(
                GoalsCommand.CreateGoal(goalId, GoalSnapshot(clean, area = LifeAreas.SKILLS, metric = "minutes", target = "$weeklyTargetMin", period = "week")),
                GoalsCommand.CreateHabit(Id.uuidv7(now + 1), HabitSnapshot("Practice $clean", sched, "$sessionMin min", sessionMin)),
            ),
        ).let { if (it is LifeResult.Ok) it.copy(id = goalId.value) else it }
    }

    /** Weekly fitness target as a goal (area `fitness`). */
    suspend fun setFitnessTarget(weeklyMin: Int): LifeResult {
        if (weeklyMin !in 10..3000) return LifeResult.Rejected("target_out_of_range")
        val existing = goals.selectVisibleGoals().executeAsList().firstOrNull { it.area == LifeAreas.FITNESS && it.status == "active" }
        return if (existing == null) {
            appendCmd(GoalsCommand.CreateGoal(Id.uuidv7(clockNowMs()), GoalSnapshot("Move every week", LifeAreas.FITNESS, "minutes", "$weeklyMin", "week")))
        } else {
            appendCmd(GoalsCommand.UpdateGoal(Id(existing.id), mapOf("target" to FieldChange(JsonPrimitive(existing.target), JsonPrimitive("$weeklyMin")))))
        }
    }

    // ---------------- wellbeing ----------------

    suspend fun setLimit(category: String, minutes: Int?): LifeResult {
        if (category !in AppCategories.LIMITABLE) return LifeResult.Rejected("unknown_category")
        if (minutes != null && minutes !in 5..1440) return LifeResult.Rejected("limit_out_of_range")
        val before = life.selectLimit(category).executeAsOneOrNull()?.limit_min?.toInt()
        if (before == minutes) return LifeResult.Ok(category, emptyList())
        return append(LifeCommand.SetWellbeingLimit(category, before, minutes))
    }

    fun limits(): Map<String, Int> =
        life.selectAllLimits().executeAsList().filterNot { it.category.startsWith(LifeCommand.TARGET_PREFIX) }.mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()

    // ---------------- food / water / targets (Wave 2) ----------------

    /** Records a parsed meal (one undoable `food.logged` per item) or water glasses. Unlabeled meals use the IST hour. */
    suspend fun logFood(intent: FoodCaptureIntent, at: Long = clockNowMs()): LifeResult = when (intent) {
        is FoodCaptureIntent.Meal -> {
            val meal = intent.meal.ifEmpty { FoodCapture.mealAt(at) }
            if (intent.items.isEmpty() || intent.items.size > 12) {
                LifeResult.Rejected("items_out_of_range")
            } else {
                appendAll(intent.items.map { f -> LifeCommand.AddFood(Id.uuidv7(at), FoodLogSnapshot(meal, f.name, f.qty, f.kcal, f.proteinG, at)) })
            }
        }
        is FoodCaptureIntent.Water ->
            if (intent.glasses !in 1..15) LifeResult.Rejected("glasses_out_of_range")
            else appendCmd(LifeCommand.AddFood(Id.uuidv7(at), FoodLogSnapshot("", FOOD_WATER, intent.glasses.toDouble(), 0, 0.0, at)))
    }

    /** Daily kcal / protein / water target (null clears). Stored as an undoable `wellbeing.limit.set` under `target.*`. */
    suspend fun setTarget(key: String, value: Int?): LifeResult {
        val range = when (key) {
            LifeCommand.TARGET_KCAL -> 800..6000
            LifeCommand.TARGET_PROTEIN -> 10..400
            LifeCommand.TARGET_WATER -> 1..20
            else -> return LifeResult.Rejected("unknown_target")
        }
        if (value != null && value !in range) return LifeResult.Rejected("target_out_of_range")
        val before = life.selectLimit(key).executeAsOneOrNull()?.limit_min?.toInt()
        if (before == value) return LifeResult.Ok(key, emptyList())
        return append(LifeCommand.SetWellbeingLimit(key, before, value))
    }

    fun targets(): Map<String, Int> =
        life.selectAllLimits().executeAsList().filter { it.category.startsWith(LifeCommand.TARGET_PREFIX) }
            .mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()

    // ---------------- ideal-week slot templates (Wave 2) ----------------

    /** "gym mon wed fri 07:00-08:00" → one undoable `slot.template.added`. */
    suspend fun addSlotTemplate(text: String): LifeResult {
        val d = SlotTemplates.parse(text) ?: return LifeResult.Rejected("unparsed")
        return addSlotTemplate(d)
    }

    suspend fun addSlotTemplate(d: SlotTemplateDraft): LifeResult {
        if (d.area !in SlotTemplates.AREAS || d.label.isBlank() || d.label.length > 40) return LifeResult.Rejected("invalid_label")
        if (d.days.isEmpty() || d.days.any { it !in SlotTemplates.DAY_CODES }) return LifeResult.Rejected("invalid_days")
        if (d.startMin < 0 || d.endMin > 24 * 60 || d.endMin - d.startMin !in 15..360) return LifeResult.Rejected("invalid_time")
        val live = life.selectLiveSlotTemplates().executeAsList()
        if (live.size >= 30) return LifeResult.Rejected("too_many_templates")
        // The same days may not hold two overlapping slots (a soft reservation must be unambiguous).
        val clash = live.firstOrNull { r ->
            r.days.split(",").any { it in d.days } && r.start_min < d.endMin && d.startMin < r.end_min
        }
        if (clash != null) return LifeResult.Rejected("overlaps:${clash.label}")
        val snap = SlotTemplateSnapshot(d.area, d.label.trim(), SlotTemplates.DAY_CODES.filter { it in d.days }, d.startMin, d.endMin)
        return append(LifeCommand.AddSlotTemplate(Id.uuidv7(clockNowMs()), snap))
    }

    suspend fun removeSlotTemplate(id: String): LifeResult {
        val r = life.selectLiveSlotTemplates().executeAsList().firstOrNull { it.id == id } ?: return LifeResult.Rejected("not_found")
        val snap = SlotTemplateSnapshot(r.area, r.label, r.days.split(",").filter(String::isNotEmpty), r.start_min.toInt(), r.end_min.toInt())
        return append(LifeCommand.RemoveSlotTemplate(Id(id), snap))
    }

    // ---------------- cards / undo ----------------

    suspend fun dismissCard(cardId: String): LifeResult = append(LifeCommand.DismissCard(cardId))

    suspend fun undo(eventId: String): LifeResult = appendCmd(Command.Undo(Id(eventId))).also { reconcileReminders() }

    /** Undo a whole log (the `life.log.added` plus the habit tick it made), newest first. */
    suspend fun undoAll(eventIds: List<String>): LifeResult = appendAll(eventIds.reversed().map { Command.Undo(Id(it)) })

    // ---------------- internals ----------------

    private fun practiceHabitId(slug: String): String? =
        goals.selectVisibleHabits().executeAsList().firstOrNull { it.status == "active" && LifeCapture.slug(it.title.removePrefix("Practice ")) == slug }?.id

    private var lastError = ""

    private fun validate(input: MedicationInput, now: Long): MedicationSnapshot? {
        fun fail(code: String): MedicationSnapshot? { lastError = code; return null }
        val name = input.name.trim().take(60)
        if (name.isEmpty()) return fail("name_required")
        val times = MedSchedule.parseTimes(input.times) ?: return fail("bad_times")
        val schedule = HabitSchedule.normalize(input.schedule) ?: return fail("bad_schedule")
        val today = IstTime.toLocalDateTime(now).date
        val start = input.startDay?.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull() ?: return fail("bad_start_day") } ?: today
        val end = input.endDay?.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull() ?: return fail("bad_end_day") }
        if (end != null && end < start) return fail("end_before_start")
        if (input.pillsOnHand != null && input.pillsOnHand !in 0..10_000) return fail("pills_out_of_range")
        return MedicationSnapshot(
            name = name, dose = input.dose.trim().take(40), times = times, schedule = schedule, startDay = start.toString(),
            endDay = end?.toString(), pillsOnHand = input.pillsOnHand, pillsSetAt = input.pillsOnHand?.let { now },
            withFood = input.withFood, status = MED_ACTIVE,
        )
    }

    private suspend fun append(cmd: LifeCommand): LifeResult = appendCmd(cmd).let { if (it is LifeResult.Ok) it.copy(id = cmd.entityId.value) else it }

    private suspend fun appendCmd(cmd: Command): LifeResult = appendAll(listOf(cmd))

    private suspend fun appendAll(cmds: List<Command>): LifeResult {
        val outs = eventStore.append(cmds, Actor.USER)
        val refused = outs.firstOrNull { it !is AppendOutcome.Applied }
        if (refused != null) return LifeResult.Rejected(refused::class.simpleName ?: "refused")
        val ids = outs.map { (it as AppendOutcome.Applied).event.id.value }
        return LifeResult.Ok(ids.firstOrNull().orEmpty(), ids)
    }
}
