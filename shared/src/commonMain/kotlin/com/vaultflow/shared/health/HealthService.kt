package com.vaultflow.shared.health

import com.vaultflow.shared.companion.CheckinCards
import com.vaultflow.shared.companion.CheckinDue
import com.vaultflow.shared.companion.CompanionPhraser
import com.vaultflow.shared.companion.WeekInputs
import com.vaultflow.shared.companion.WeeklyCompanion
import com.vaultflow.shared.companion.WeeklySummary
import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.HealthCommand
import com.vaultflow.shared.store.Health_records
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** One health record as the UI / coach sees it. [trusted] = provenance is entirely USER. */
data class HealthRecordView(
    val id: String,
    val kind: String,
    val subkind: String,
    val at: Long,
    val v1: Double?,
    val v2: Double?,
    val v3: Double?,
    val label: String,
    val note: String,
    val followUpAt: Long?,
    val sensitivity: String,
    val trusted: Boolean,
) {
    fun reading(): VitalReading? = if (kind == HealthService.KIND_VITAL && v1 != null) VitalReading(subkind, v1, v2, v3) else null
}

data class VitalSeries(val kind: String, val points: List<Pair<Long, Double>>, val latest: HealthRecordView?, val latestFlag: VitalFlag?)

/** A gentle card for an out-of-range reading in the last [HealthService.FLAG_WINDOW_MS]. */
data class HealthCard(val recordId: String, val at: Long, val flag: VitalFlag)

data class RoutineView(val routine: HealthRoutine, val enabled: Boolean, val suggested: Boolean)

/** Everything the health screen shows (and the coach / dashboard may read; see [HealthReadPort]). */
data class HealthView(
    val profile: HealthProfile,
    val latestWeightKg: Double?,
    val bmi: BmiResult?,
    val healthyWeightKg: Pair<Double, Double>?,
    val waistNote: String?,
    val suggestions: List<TargetSuggestion>,
    val conditions: List<HealthRecordView>,
    val allergies: List<HealthRecordView>,
    val visits: List<HealthRecordView>,
    val vitals: List<VitalSeries>,
    val recentVitals: List<HealthRecordView>,
    val cards: List<HealthCard>,
    val routines: List<RoutineView>,
    val morningToday: HealthRecordView?,
    val eveningToday: HealthRecordView?,
    val checkinDue: CheckinDue?,
    val weekly: WeeklySummary,
    /** Dashboard numbers (steps / sleep / activity / water / doses), read models only. */
    val dash: HealthDash = HealthDash(),
    /** Tracked sleep (last night, 7 nights vs goal); docs/plans/sleep-inactivity.md. */
    val sleep: com.vaultflow.shared.sleep.SleepSummary? = null,
)

/** Result of one health action: the events it appended (undo them in reverse order) + a short message. */
data class HealthOutcome(
    val eventIds: List<Id> = emptyList(),
    val message: String? = null,
    val flags: List<VitalFlag> = emptyList(),
    val error: String? = null,
) {
    val ok: Boolean get() = error == null
}

/**
 * Read port for the coach / dashboard (owned by other agents). Deterministic numbers for display; an LLM
 * that needs health context must use [HealthPlannerContext] instead (consent-gated, §12 governance).
 */
interface HealthReadPort {
    fun view(nowMs: Long): HealthView
}

/**
 * Health profile + vitals + companion check-ins over the event store (no direct read-model writes: every
 * change is a `health.*`, `item.*` or `reminder.*` event via [EventStore.append]). All events are Undoable.
 */
class HealthService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String = "phone",
    private val phraser: CompanionPhraser? = null,
) : HealthReadPort {
    private val q = database.healthQueries
    private val mutex = Mutex()
    private val user = listOf(CapSource.USER)

    // ---------------------------------------------------------------- reads

    fun profileFields(): Map<String, JsonElement?> =
        q.selectAllProfile().executeAsList().associate { it.field_key to HealthProjector.decode(it.value_json) }

    fun profile(): HealthProfile = HealthProfile.from(profileFields())

    fun records(kind: String): List<HealthRecordView> = q.selectVisibleHealthRecords(kind).executeAsList().map { it.toView() }

    fun conditionKeys(): Set<String> = records(KIND_CONDITION).map { it.subkind.ifEmpty { CUSTOM } }.toSet()

    override fun view(nowMs: Long): HealthView {
        val profile = profile()
        val conditions = records(KIND_CONDITION)
        val condKeys = conditions.map { it.subkind }.toSet()
        val vitalsAll = q.selectVisibleHealthRecordsSince(KIND_VITAL, nowMs - SERIES_WINDOW_MS).executeAsList().map { it.toView() }
        val latestWeight = records(KIND_VITAL).firstOrNull { it.subkind == VitalKind.WEIGHT }?.v1
        val bmi = HealthMath.bmiResult(latestWeight, profile.heightCm, profile.bmiStandard)
        val today = IstTime.toLocalDateTime(nowMs).date
        val year = today.year
        val avgSteps = runCatching {
            HealthDailyReader(database).range(today.minus(DatePeriod(days = 7)), today.minus(DatePeriod(days = 1)), nowMs)
                .mapNotNull { it.steps }.takeIf { it.isNotEmpty() }?.let { (it.sum() / it.size).toInt() }
        }.getOrNull()
        val series = VitalKind.ALL.mapNotNull { kind ->
            val rows = vitalsAll.filter { it.subkind == kind }
            if (rows.isEmpty()) return@mapNotNull null
            val latest = rows.maxBy { it.at }
            VitalSeries(kind, rows.sortedBy { it.at }.mapNotNull { r -> r.v1?.let { r.at to it } }, latest, latest.reading()?.let { VitalRanges.evaluate(it, profile, condKeys) })
        }
        val cards = vitalsAll.filter { it.at >= nowMs - FLAG_WINDOW_MS }.sortedByDescending { it.at }.mapNotNull { r ->
            r.reading()?.let { VitalRanges.evaluate(it, profile, condKeys) }?.let { HealthCard(r.id, r.at, it) }
        }.take(MAX_CARDS)
        val morning = q.selectHealthRecordById(checkinId(HealthRoutines.CHECKIN_MORNING, today)).executeAsOneOrNull()?.takeIf { it.deleted == 0L && it.kind == KIND_CHECKIN }?.toView()
        val evening = q.selectHealthRecordById(checkinId(HealthRoutines.CHECKIN_EVENING, today)).executeAsOneOrNull()?.takeIf { it.deleted == 0L && it.kind == KIND_CHECKIN }?.toView()
        val suggested = HealthRoutines.suggestedFor(condKeys).map { it.key }.toSet()
        return HealthView(
            profile = profile,
            latestWeightKg = latestWeight,
            bmi = bmi,
            healthyWeightKg = profile.heightCm?.takeIf { it in 90.0..250.0 }?.let { HealthMath.healthyWeightKg(it, profile.bmiStandard) },
            waistNote = HealthMath.waistNote(profile.waistCm, profile.sex, profile.bmiStandard),
            suggestions = HealthMath.suggestTargets(profile, latestWeight, condKeys, year, avgSteps),
            conditions = conditions,
            allergies = records(KIND_ALLERGY),
            visits = records(KIND_VISIT),
            vitals = series,
            recentVitals = vitalsAll.sortedByDescending { it.at }.take(RECENT_VITALS),
            cards = cards,
            routines = HealthRoutines.ALL.map { RoutineView(it, it.key in profile.routines, it.key in suggested) },
            morningToday = morning,
            eveningToday = evening,
            checkinDue = CheckinCards.due(IstTime.toLocalDateTime(nowMs).hour, morning != null, evening != null),
            weekly = weekly(nowMs, profile, condKeys),
            dash = runCatching { HealthDashboardReader(database, eventStore).build(nowMs, profile, vitalsAll) }.getOrDefault(HealthDash()),
            sleep = runCatching { com.vaultflow.shared.sleep.SleepService(database, eventStore, clockNowMs).summary(nowMs) }.getOrNull(),
        )
    }

    /** The last 7 IST days (ending yesterday-or-today) as a gentle summary. */
    fun weekly(nowMs: Long, profile: HealthProfile = profile(), condKeys: Set<String> = conditionKeys()): WeeklySummary {
        val today = IstTime.toLocalDateTime(nowMs).date
        val from = today.minus(DatePeriod(days = WEEK_DAYS - 1))
        val days = (0 until WEEK_DAYS).map { from.plus(DatePeriod(days = it)).toString() }
        val sinceMs = IstTime.toEpochMs(LocalDateTime(from, LocalTime(0, 0)))
        val checkins = q.selectVisibleHealthRecordsSince(KIND_CHECKIN, sinceMs).executeAsList()
        val vitals = q.selectVisibleHealthRecordsSince(KIND_VITAL, sinceMs).executeAsList()
        val morning = checkins.filter { it.subkind == HealthRoutines.CHECKIN_MORNING }
        val evening = checkins.filter { it.subkind == HealthRoutines.CHECKIN_EVENING }
        fun dayOf(at: Long) = IstTime.toLocalDateTime(at).date.toString()
        val adherence = WeeklyCompanion.enabledRoutines(profile.routines).map { r ->
            val logDays = when {
                r.vitalKind != null -> vitals.filter { it.subkind == r.vitalKind }.map { dayOf(it.at) }.toSet()
                else -> checkins.filter { it.subkind == r.checkinKind }.map { dayOf(it.at) }.toSet()
            }
            WeeklyCompanion.adherence(r, logDays, days)
        }
        val sensor = runCatching { HealthDailyReader(database).range(from, today, nowMs) }.getOrDefault(emptyList())
        return WeeklyCompanion.summarize(
            WeekInputs(
                days = WEEK_DAYS,
                morningCheckins = morning.size,
                eveningCheckins = evening.size,
                sleepQuality = morning.mapNotNull { it.v1?.toInt() },
                energy = morning.mapNotNull { it.v2?.toInt() } + vitals.filter { it.subkind == VitalKind.ENERGY }.mapNotNull { it.v1?.toInt() },
                mood = evening.mapNotNull { it.v3?.toInt() } + vitals.filter { it.subkind == VitalKind.MOOD }.mapNotNull { it.v1?.toInt() },
                vitalsLogged = vitals.filter { it.subkind != VitalKind.MOOD && it.subkind != VitalKind.ENERGY }.groupingBy { it.subkind }.eachCount(),
                flagsRaised = vitals.count { r -> r.v1 != null && VitalRanges.evaluate(VitalReading(r.subkind, r.v1, r.v2, r.v3), profile, condKeys) != null },
                adherence = adherence,
                sensorSleepMin = sensor.mapNotNull { it.sleepMin }.takeIf { it.isNotEmpty() }?.let { it.sum() / it.size },
                sensorSteps = sensor.mapNotNull { it.steps }.takeIf { it.isNotEmpty() }?.let { it.sum() / it.size },
            ),
            phraser,
        )
    }

    // ---------------------------------------------------------------- writes

    /** Sets profile fields (value null = clear). Unchanged fields are skipped; nothing to change = no event. */
    suspend fun setProfile(values: Map<String, JsonElement?>): HealthOutcome = mutex.withLock {
        val current = profileFields()
        val changes = values.filter { (k, v) -> current[k] != v }.mapValues { (k, v) -> FieldChange(current[k], v) }
        if (changes.isEmpty()) return@withLock HealthOutcome(message = "No change")
        append(listOf(HealthCommand.UpdateProfile(changes, user)), "Profile saved")
    }

    /** Same as [setProfile] for plain values (String / Number / Boolean / null) — no JSON types needed by callers. */
    suspend fun setProfileValues(values: Map<String, Any?>): HealthOutcome = setProfile(
        values.mapValues { (_, v) ->
            when (v) {
                null -> null
                is String -> JsonPrimitive(v)
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    suspend fun setPlannerConsent(on: Boolean): HealthOutcome = setProfile(mapOf(HealthFields.CONSENT_PLANNER to JsonPrimitive(on)))

    suspend fun acceptTarget(s: TargetSuggestion): HealthOutcome {
        val v = s.value ?: return HealthOutcome(error = "no_value")
        val json = if (s.key == HealthFields.TARGET_SLEEP_H) JsonPrimitive(v) else JsonPrimitive(v.toInt())
        return setProfile(mapOf(s.key to json))
    }

    suspend fun logReading(r: VitalReading, at: Long = clockNowMs()): HealthOutcome {
        if (!r.plausible()) return HealthOutcome(error = "implausible:${r.kind}")
        return logReadings(listOf(r), at)
    }

    /** Quick-log text ("bp 130/85 vachindi"). NotALog → error `not_a_log` (the caller files it as a capture). */
    suspend fun quickLog(text: String, at: Long = clockNowMs()): HealthOutcome = when (val p = HealthQuickLog.parse(text)) {
        HealthQuickLog.Result.NotALog -> HealthOutcome(error = ERR_NOT_A_LOG)
        is HealthQuickLog.Result.Implausible -> HealthOutcome(error = "implausible:${p.kind}", message = "That ${VitalKind.label(p.kind).let { l -> if (l == "SpO2") l else l.lowercase() }} reading looks unusual; nothing saved.")
        is HealthQuickLog.Result.Readings -> logReadings(p.readings, at)
    }

    private suspend fun logReadings(readings: List<VitalReading>, at: Long): HealthOutcome = mutex.withLock {
        val profile = profile()
        val cond = conditionKeys()
        val cmds = readings.map { r ->
            HealthCommand.AddRecord(Id.uuidv7(at), HealthRecordSnapshot(KIND_VITAL, r.kind, at, r.v1, r.v2, r.v3), user)
        }
        val flags = readings.mapNotNull { VitalRanges.evaluate(it, profile, cond) }
        val msg = "Logged " + readings.joinToString(", ") { "${shortLabel(it.kind)} ${it.display()}" }
        append(cmds, flags.firstOrNull()?.message ?: msg).copy(flags = flags)
    }

    suspend fun addCondition(key: String?, label: String): HealthOutcome = addSimple(KIND_CONDITION, key?.takeIf { ConditionPresets.label(it) != null } ?: CUSTOM, label.trim().ifEmpty { key?.let(ConditionPresets::label) ?: "" })

    suspend fun addAllergy(label: String): HealthOutcome = addSimple(KIND_ALLERGY, "", label.trim())

    private suspend fun addSimple(kind: String, subkind: String, label: String): HealthOutcome = mutex.withLock {
        if (label.isEmpty()) return@withLock HealthOutcome(error = "empty")
        if (records(kind).any { it.label.equals(label, ignoreCase = true) }) return@withLock HealthOutcome(message = "Already listed")
        val now = clockNowMs()
        append(listOf(HealthCommand.AddRecord(Id.uuidv7(now), HealthRecordSnapshot(kind, subkind, now, label = label.take(MAX_LABEL)), user)), "Added $label")
    }

    /**
     * A doctor visit (past or planned). With [followUpDay], a one-shot follow-up task + reminder at 09:00 IST
     * that day is created through the existing reminder engine.
     */
    suspend fun addVisit(label: String, atMs: Long, followUpDay: LocalDate? = null): HealthOutcome = mutex.withLock {
        val text = label.trim().take(MAX_LABEL)
        if (text.isEmpty()) return@withLock HealthOutcome(error = "empty")
        val now = clockNowMs()
        val recordId = Id.uuidv7(now)
        val followAt = followUpDay?.let { IstTime.toEpochMs(LocalDateTime(it, LocalTime(9, 0))) }
        val cmds = mutableListOf<Command>(HealthCommand.AddRecord(recordId, HealthRecordSnapshot(KIND_VISIT, "", atMs, label = text, followUpAt = followAt), user))
        if (followAt != null && followAt > now) {
            val itemId = Id("health:visit:${recordId.value}")
            cmds += Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = "Doctor follow-up: $text", area = "health", dueAt = followAt, sensitivity = SENSITIVITY), user)
            cmds += Command.ScheduleReminder(Id("health:visitrem:${recordId.value}"), ReminderSnapshot(itemId = itemId.value, fireAt = followAt, deviceAffinity = deviceAffinity), user)
        }
        append(cmds, if (followAt != null && followAt > now) "Visit saved · follow-up reminder set" else "Visit saved")
    }

    suspend fun removeRecord(recordId: String): HealthOutcome = mutex.withLock {
        val r = q.selectHealthRecordById(recordId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return@withLock HealthOutcome(error = "not_found")
        val snap = HealthRecordSnapshot(r.kind, r.subkind, r.at, r.v1, r.v2, r.v3, r.label, r.note, r.follow_up_at, r.sensitivity)
        append(listOf(HealthCommand.RemoveRecord(Id(recordId), snap, user)), "Removed")
    }

    /** Turns a condition-aware routine on (item + recurring reminder) or off (cancel + tombstone). */
    suspend fun setRoutine(key: String, enabled: Boolean): HealthOutcome = mutex.withLock {
        val routine = HealthRoutines.byKey(key) ?: return@withLock HealthOutcome(error = "unknown_routine")
        val field = HealthFields.ROUTINE_PREFIX + key
        val before = profileFields()[field]
        val isOn = (before as? JsonPrimitive)?.content == "true"
        if (isOn == enabled) return@withLock HealthOutcome(message = "No change")
        val now = clockNowMs()
        val itemSnap = ItemSnapshot(kind = "note", title = routine.title, area = "health", sensitivity = SENSITIVITY)
        val fireAt = routine.firstFireAt(now)
        val remSnap = ReminderSnapshot(itemId = routine.itemId, fireAt = fireAt, rrule = routine.rrule, deviceAffinity = deviceAffinity)
        val cmds = mutableListOf<Command>(HealthCommand.UpdateProfile(mapOf(field to FieldChange(before, JsonPrimitive(enabled))), user))
        if (enabled) {
            cmds += Command.CreateItem(Id(routine.itemId), itemSnap, user)
            cmds += Command.ScheduleReminder(Id(routine.reminderId), remSnap, user)
        } else {
            val rem = database.vaultFlowQueries.selectReminderById(routine.reminderId).executeAsOneOrNull()
            cmds += Command.CancelReminder(
                Id(routine.reminderId),
                rem?.let { ReminderSnapshot(itemId = it.item_id, fireAt = it.fire_at, rrule = it.rrule, channel = it.channel, deviceAffinity = it.device_affinity, lastFired = it.last_fired) } ?: remSnap,
                user,
            )
            cmds += Command.DeleteItem(Id(routine.itemId), itemSnap, user)
        }
        append(cmds, if (enabled) "${routine.title} at ${routine.time} — reminder on" else "${routine.title} — reminder off")
    }

    /**
     * Daily check-in. Morning: [a] = sleep quality 1–5, [b] = energy 1–5. Evening: [c] = mood 1–5 and an
     * optional one-line [journal] (sensitivity `intimate`: kept in the vault, never sent to the Planner or
     * promoted to facts). One per IST day per kind (deterministic id); a second one replaces the first.
     */
    suspend fun checkIn(kind: String, a: Int? = null, b: Int? = null, c: Int? = null, journal: String = ""): HealthOutcome = mutex.withLock {
        if (kind != HealthRoutines.CHECKIN_MORNING && kind != HealthRoutines.CHECKIN_EVENING) return@withLock HealthOutcome(error = "bad_kind")
        if (listOfNotNull(a, b, c).any { it !in 1..5 }) return@withLock HealthOutcome(error = "out_of_scale")
        val now = clockNowMs()
        val day = IstTime.toLocalDateTime(now).date
        val line = journal.trim().replace(Regex("\\s+"), " ").take(MAX_JOURNAL)
        val snap = HealthRecordSnapshot(
            kind = KIND_CHECKIN, subkind = kind, at = now, v1 = a?.toDouble(), v2 = b?.toDouble(), v3 = c?.toDouble(), note = line,
            sensitivity = if (line.isNotEmpty()) HealthRecordSnapshot.SENSITIVITY_INTIMATE else HealthRecordSnapshot.SENSITIVITY_HEALTH,
        )
        append(listOf(HealthCommand.AddRecord(Id(checkinId(kind, day)), snap, user)), if (kind == HealthRoutines.CHECKIN_MORNING) "Morning check-in saved" else "Evening check-in saved — rest well")
    }

    /** Undoes [eventIds] in reverse order (one user action). Stops at the first conflict. */
    suspend fun undo(eventIds: List<Id>): HealthOutcome = mutex.withLock {
        val undone = mutableListOf<Id>()
        for (id in eventIds.reversed()) {
            when (val out = eventStore.append(listOf(Command.Undo(id)), Actor.USER).single()) {
                is AppendOutcome.Applied -> undone += out.event.id
                is AppendOutcome.Conflict -> return@withLock HealthOutcome(undone, "Changed since — not undone", error = "undo_conflict")
                is AppendOutcome.Refused -> return@withLock HealthOutcome(undone, "Can't undo", error = "undo_refused")
            }
        }
        HealthOutcome(undone, "Undone")
    }

    private suspend fun append(cmds: List<Command>, message: String): HealthOutcome {
        val outs = eventStore.append(cmds, Actor.USER)
        val ids = outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }
        return if (ids.size == cmds.size) HealthOutcome(ids, message) else HealthOutcome(ids, "Not saved", error = "append_failed")
    }

    private fun Health_records.toView() = HealthRecordView(
        id, kind, subkind, at, v1, v2, v3, label, note, follow_up_at, sensitivity, CapSource.isTrustedOnly(EventCodec.decodeCaps(caps)),
    )

    private fun shortLabel(kind: String) = when (kind) {
        VitalKind.BP -> "BP"
        VitalKind.SUGAR_FASTING -> "fasting sugar"
        VitalKind.SUGAR_POST -> "after-meal sugar"
        VitalKind.SUGAR_RANDOM -> "sugar"
        else -> VitalKind.label(kind).lowercase()
    }

    companion object {
        const val KIND_VITAL = "vital"
        const val KIND_CONDITION = "condition"
        const val KIND_ALLERGY = "allergy"
        const val KIND_VISIT = "visit"
        const val KIND_CHECKIN = "checkin"
        const val CUSTOM = "custom"
        const val SENSITIVITY = "health"
        const val ERR_NOT_A_LOG = "not_a_log"
        const val WEEK_DAYS = 7
        const val FLAG_WINDOW_MS = 72L * 3_600_000L
        const val SERIES_WINDOW_MS = 30L * 86_400_000L
        const val MAX_CARDS = 3
        const val RECENT_VITALS = 12
        const val MAX_LABEL = 80
        const val MAX_JOURNAL = 200

        fun checkinId(kind: String, day: LocalDate): String = "checkin:$kind:$day"
    }
}
