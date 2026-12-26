package com.vaultflow.shared.sleep

import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.health.HealthFields
import com.vaultflow.shared.health.HealthProjector
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.HealthCommand
import com.vaultflow.shared.store.Health_records
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * One tracked night as every screen (and the overnight day review) sees it. [day] = the IST date the night ended
 * on. Times are UTC ms. [corrected] = the owner fixed the times (or entered the night by hand).
 */
data class SleepNight(
    val id: String,
    val day: LocalDate,
    val bedMs: Long,
    val wakeMs: Long,
    val asleepMin: Int,
    val awakeMin: Int,
    val interruptions: Int,
    val confidence: SleepConfidence,
    val source: SleepSource,
) {
    val inBedMin: Int get() = ((wakeMs - bedMs) / SleepEstimator.MIN_MS).toInt()
    val corrected: Boolean get() = source == SleepSource.MANUAL
}

/** The sleep target in minutes. [fromUser] = the owner set it (health target or a "Sleep 7 hours" goal). */
data class SleepGoal(val minutes: Int, val fromUser: Boolean)

/** One bar of the 7-night chart (oldest first, the last one is the night that ended today). */
data class SleepBar(val day: LocalDate, val asleepMin: Int?, val metGoal: Boolean, val today: Boolean)

/** Everything the sleep card shows. Read models only. */
data class SleepSummary(
    val lastNight: SleepNight?,
    val bars: List<SleepBar>,
    val avgMin: Int?,
    val goal: SleepGoal,
    val nightsMet: Int,
    val nightsTracked: Int,
    /** Typical distance of a bedtime from the median bedtime, minutes (null with < 3 nights). */
    val bedtimeSpreadMin: Int?,
    /** Set by the phone composition: usage access is missing, so nights cannot be tracked automatically. */
    val needsUsageAccess: Boolean = false,
    /** This device can track nights itself (the phone); false on Desk (nights arrive by sync). */
    val tracksHere: Boolean = false,
)

/**
 * Read side of tracked sleep (the interface the overnight day review and the dashboards use). Backed by the
 * `health_records` read model (kind `sleep`, one row per night, id `sleep:<YYYY-MM-DD>`), which only the
 * HealthProjector writes from `health.record.*` events.
 */
interface SleepRepository {
    /** Tracked nights that ended in the last [n] IST days (today included), newest first. */
    fun lastNights(n: Int, nowMs: Long): List<SleepNight>

    /** The night that ended on [day], or null. */
    fun night(day: LocalDate): SleepNight?
}

/** Row mapping: at = wake, v1 = minutes in bed, v2 = minutes asleep, v3 = wake-ups, subkind = source, label = confidence. */
class SleepReadModel(private val database: VaultFlowDatabase) : SleepRepository {
    private val q = database.healthQueries

    override fun lastNights(n: Int, nowMs: Long): List<SleepNight> {
        val today = SleepEstimator.istDay(nowMs)
        val from = today - (n - 1).coerceAtLeast(0)
        return q.selectVisibleHealthRecordsSince(KIND, SleepEstimator.istDayStartMs(from) - SleepEstimator.DAY_MS).executeAsList()
            .mapNotNull(::toNight).filter { it.day.toEpochDays() in from..today }
            .sortedByDescending { it.day }
    }

    override fun night(day: LocalDate): SleepNight? =
        q.selectHealthRecordById(idOf(day)).executeAsOneOrNull()?.takeIf { it.deleted == 0L && it.kind == KIND }?.let(::toNight)

    /** Minutes asleep per IST day for [days] (ISO dates), for charts that also have a Health Connect total. */
    fun asleepByDay(fromDay: LocalDate, toDay: LocalDate): Map<String, Int> =
        q.selectVisibleHealthRecordsSince(KIND, SleepEstimator.istDayStartMs(fromDay.toEpochDays()) - SleepEstimator.DAY_MS).executeAsList()
            .mapNotNull(::toNight).filter { it.day in fromDay..toDay }.associate { it.day.toString() to it.asleepMin }

    /**
     * The minutes a chart should show for a day: a Health Connect or owner-fixed night first, then the Health
     * Connect daily total, then the screen-based night.
     */
    fun preferredMinutes(day: String, healthConnectMin: Long?): Long? {
        val n = runCatching { night(LocalDate.parse(day)) }.getOrNull()
        return when {
            n != null && n.source != SleepSource.SCREEN -> n.asleepMin.toLong()
            healthConnectMin != null -> healthConnectMin
            else -> n?.asleepMin?.toLong()
        }
    }

    companion object {
        const val KIND = "sleep"

        fun idOf(day: LocalDate): String = "sleep:$day"

        fun toNight(r: Health_records): SleepNight? {
            if (r.kind != KIND) return null
            val day = runCatching { LocalDate.parse(r.id.removePrefix("sleep:")) }.getOrNull() ?: return null
            val inBed = r.v1?.toLong() ?: return null
            val asleep = r.v2?.toInt() ?: inBed.toInt()
            return SleepNight(
                id = r.id, day = day, bedMs = r.at - inBed * SleepEstimator.MIN_MS, wakeMs = r.at,
                asleepMin = asleep, awakeMin = (inBed.toInt() - asleep).coerceAtLeast(0), interruptions = r.v3?.toInt() ?: 0,
                confidence = SleepConfidence.fromCode(r.label), source = SleepSource.fromCode(r.subkind),
            )
        }
    }
}

data class SleepOutcome(val eventIds: List<Id> = emptyList(), val message: String? = null, val error: String? = null) {
    val ok: Boolean get() = error == null
}

/**
 * Result of one automatic run: IST dates recorded / upgraded (screen → Health Connect) / re-estimated (a screen
 * night worked out again with newer data or rules), and why the others were skipped (codes only).
 */
data class SleepRunResult(
    val recorded: List<String>,
    val upgraded: List<String>,
    val skipped: Map<String, String>,
    val reestimated: List<String> = emptyList(),
) {
    /** Log line for the connector worker / debug hook (counts and codes only). */
    fun summary(): String = "recorded=${recorded.size} upgraded=${upgraded.size} reestimated=${reestimated.size} skipped=${skipped.values.joinToString("|")}"
}

/**
 * Writes tracked nights through the event store (never the read model): `health.record.added` once per night
 * (deterministic id, so it is idempotent across runs and devices), `health.record.updated` for an owner fix or a
 * Health Connect upgrade of a screen-based night, `health.record.removed` (tombstone) for "not sleep". All are
 * Undoable. Device estimates carry SENSOR provenance (never USER), owner fixes carry USER.
 */
class SleepService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    val reader = SleepReadModel(database)
    private val q = database.healthQueries
    private val mutex = Mutex()

    /**
     * Estimates the nights that ended today and yesterday (IST) from [events] / [sessions] covering
     * [fromMs, nowMs] and records the ones not recorded yet. A screen-based night that is already recorded is
     * worked out again and updated (system `health.record.updated`, SENSOR caps, undoable) when the numbers differ,
     * so newer rules or later data (going back to sleep after a first wake) correct it. A night the owner fixed
     * (`manual`), removed (tombstone) or that came from Health Connect is never touched.
     */
    suspend fun recordFromDevice(events: List<ScreenEvent>, sessions: List<SleepSession>, fromMs: Long, nowMs: Long = clockNowMs()): SleepRunResult = mutex.withLock {
        val recorded = mutableListOf<String>()
        val upgraded = mutableListOf<String>()
        val reestimated = mutableListOf<String>()
        val skipped = linkedMapOf<String, String>()
        val intervals = ScreenTimeline.intervals(events, fromMs, nowMs)
        val today = SleepEstimator.istDay(nowMs)
        for (day in listOf(today - 1, today)) {
            val date = LocalDate.fromEpochDays(day)
            if (events.isEmpty() && sessions.isEmpty()) { skipped[date.toString()] = "no_data"; continue }
            val est = SleepEstimator.estimate(day, intervals, fromMs, nowMs, sessions)
            if (est == null) { skipped[date.toString()] = "no_night"; continue }
            val id = SleepReadModel.idOf(date)
            val row = q.selectHealthRecordById(id).executeAsOneOrNull()
            val caps = ConnectorIds.caps(if (est.source == SleepSource.HEALTH_CONNECT) ConnectorIds.HEALTH else ConnectorIds.USAGE)
            when {
                row == null -> {
                    if (append(listOf(HealthCommand.AddRecord(Id(id), snapshot(est), caps)), Actor.SYSTEM).isNotEmpty()) recorded += date.toString()
                }
                row.deleted != 0L -> skipped[date.toString()] = "removed_by_owner"
                row.subkind == SleepSource.SCREEN.code && est.source == SleepSource.HEALTH_CONNECT -> {
                    val changes = changes(row, est.wakeMs, est.wakeMs - est.bedMs, est.asleepMin, est.interruptions, est.source, est.confidence)
                    if (append(listOf(HealthCommand.UpdateRecord(Id(id), changes, caps)), Actor.SYSTEM).isNotEmpty()) upgraded += date.toString()
                }
                row.subkind == SleepSource.SCREEN.code && est.source == SleepSource.SCREEN -> {
                    val changes = changes(row, est.wakeMs, est.wakeMs - est.bedMs, est.asleepMin, est.interruptions, est.source, est.confidence)
                    when {
                        changes.isEmpty() -> skipped[date.toString()] = "already_recorded"
                        append(listOf(HealthCommand.UpdateRecord(Id(id), changes, caps)), Actor.SYSTEM).isNotEmpty() -> reestimated += date.toString()
                        else -> skipped[date.toString()] = "append_failed"
                    }
                }
                row.subkind == SleepSource.MANUAL.code -> skipped[date.toString()] = "fixed_by_owner"
                else -> skipped[date.toString()] = "already_recorded"
            }
        }
        SleepRunResult(recorded, upgraded, skipped, reestimated)
    }

    /**
     * Owner "Fix times": sets bedtime and wake time of the night that ended on [day] (adds the night when none was
     * tracked). Minutes awake keep their tracked value (capped to the new length). Undoable.
     */
    suspend fun fixTimes(day: LocalDate, bedMs: Long, wakeMs: Long): SleepOutcome = mutex.withLock {
        val now = clockNowMs()
        val length = wakeMs - bedMs
        when {
            length < SleepEstimator.HOUR_MS -> return@withLock SleepOutcome(error = "too_short", message = "Sleep needs to be at least 1 hour")
            length > 16 * SleepEstimator.HOUR_MS -> return@withLock SleepOutcome(error = "too_long", message = "That is more than 16 hours")
            wakeMs > now + 5 * SleepEstimator.MIN_MS -> return@withLock SleepOutcome(error = "future", message = "Wake time is in the future")
        }
        val id = SleepReadModel.idOf(day)
        val row = q.selectHealthRecordById(id).executeAsOneOrNull()
        val lengthMin = (length / SleepEstimator.MIN_MS).toInt()
        val cmd = if (row == null || row.deleted != 0L || row.kind != SleepReadModel.KIND) {
            val est = SleepEstimate(day.toEpochDays(), bedMs, wakeMs, lengthMin, 0, 0, 1.0, SleepSource.MANUAL)
            // A new night, or one the owner removed earlier: a fresh add (all fields, clears the tombstone; undo = remove).
            HealthCommand.AddRecord(Id(id), snapshot(est), USER)
        } else {
            val night = SleepReadModel.toNight(row)
            val awake = (night?.awakeMin ?: 0).coerceAtMost(lengthMin / 2)
            HealthCommand.UpdateRecord(Id(id), changes(row, wakeMs, length, lengthMin - awake, night?.interruptions ?: 0, SleepSource.MANUAL, SleepConfidence.HIGH), USER)
        }
        val ids = append(listOf(cmd), Actor.USER)
        if (ids.isEmpty()) SleepOutcome(error = "append_failed", message = "Not saved") else SleepOutcome(ids, "Sleep times saved")
    }

    /** "Not sleep": tombstones the night (undoable); automatic runs will not add it again. */
    suspend fun remove(day: LocalDate): SleepOutcome = mutex.withLock {
        val r = q.selectHealthRecordById(SleepReadModel.idOf(day)).executeAsOneOrNull()?.takeIf { it.deleted == 0L }
            ?: return@withLock SleepOutcome(error = "not_found")
        val snap = HealthRecordSnapshot(r.kind, r.subkind, r.at, r.v1, r.v2, r.v3, r.label, r.note, r.follow_up_at, r.sensitivity)
        val ids = append(listOf(HealthCommand.RemoveRecord(Id(r.id), snap, USER)), Actor.USER)
        if (ids.isEmpty()) SleepOutcome(error = "append_failed", message = "Not saved") else SleepOutcome(ids, "Night removed")
    }

    suspend fun undo(eventIds: List<Id>): SleepOutcome = mutex.withLock {
        val undone = mutableListOf<Id>()
        for (id in eventIds.reversed()) {
            when (val out = eventStore.append(listOf(Command.Undo(id)), Actor.USER).single()) {
                is AppendOutcome.Applied -> undone += out.event.id
                is AppendOutcome.Conflict -> return@withLock SleepOutcome(undone, "Changed since — not undone", "undo_conflict")
                is AppendOutcome.Refused -> return@withLock SleepOutcome(undone, "Can't undo", "undo_refused")
            }
        }
        SleepOutcome(undone, "Undone")
    }

    /** The sleep target: health profile target → a "Sleep N hours" goal → 7 h (suggested, the low end of 7–9 h). */
    fun goal(): SleepGoal = SleepGoals.resolve(database)

    fun summary(nowMs: Long = clockNowMs(), goal: SleepGoal = goal()): SleepSummary {
        val nights = reader.lastNights(DAYS, nowMs)
        val today = SleepEstimator.istDay(nowMs)
        val byDay = nights.associateBy { it.day.toEpochDays() }
        val bars = (DAYS - 1 downTo 0).map { back ->
            val d = today - back
            val n = byDay[d]
            SleepBar(LocalDate.fromEpochDays(d), n?.asleepMin, n != null && n.asleepMin >= goal.minutes, back == 0)
        }
        val tracked = bars.mapNotNull { it.asleepMin }
        val bedOffsets = nights.map { ((SleepEstimator.istMinuteOfDay(it.bedMs) - 18 * 60) + 1440) % 1440 }.sorted()
        val spread = if (bedOffsets.size < 3) null else {
            val median = bedOffsets[bedOffsets.size / 2]
            bedOffsets.sumOf { kotlin.math.abs(it - median) } / bedOffsets.size
        }
        return SleepSummary(
            lastNight = byDay[today] ?: byDay[today - 1],
            bars = bars,
            avgMin = tracked.takeIf { it.isNotEmpty() }?.let { it.sum() / it.size },
            goal = goal,
            nightsMet = bars.count { it.metGoal },
            nightsTracked = tracked.size,
            bedtimeSpreadMin = spread,
        )
    }

    private suspend fun append(cmds: List<Command>, actor: Actor): List<Id> {
        val outs = eventStore.append(cmds, actor)
        val ids = outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }
        return if (ids.size == cmds.size) ids else emptyList()
    }

    private fun snapshot(e: SleepEstimate) = HealthRecordSnapshot(
        kind = SleepReadModel.KIND, subkind = e.source.code, at = e.wakeMs,
        v1 = ((e.wakeMs - e.bedMs) / SleepEstimator.MIN_MS).toDouble(), v2 = e.asleepMin.toDouble(), v3 = e.interruptions.toDouble(),
        label = e.confidence.code,
    )

    private fun changes(r: Health_records, wakeMs: Long, lengthMs: Long, asleepMin: Int, wakes: Int, source: SleepSource, conf: SleepConfidence): Map<String, FieldChange> {
        val after = linkedMapOf<String, Pair<JsonElement?, JsonElement>>(
            "at" to (JsonPrimitive(r.at) to JsonPrimitive(wakeMs)),
            "v1" to (r.v1?.let(::JsonPrimitive) to JsonPrimitive((lengthMs / SleepEstimator.MIN_MS).toDouble())),
            "v2" to (r.v2?.let(::JsonPrimitive) to JsonPrimitive(asleepMin.toDouble())),
            "v3" to (r.v3?.let(::JsonPrimitive) to JsonPrimitive(wakes.toDouble())),
            "subkind" to (JsonPrimitive(r.subkind) to JsonPrimitive(source.code)),
            "label" to (JsonPrimitive(r.label) to JsonPrimitive(conf.code)),
        )
        return after.filter { (_, v) -> !same(v.first, v.second) }.mapValues { (_, v) -> FieldChange(v.first, v.second) }
    }

    private fun same(a: JsonElement?, b: JsonElement): Boolean {
        val pa = a as? JsonPrimitive ?: return false
        val pb = b as? JsonPrimitive ?: return false
        val da = pa.doubleOrNull
        val db = pb.doubleOrNull
        return if (!pa.isString && !pb.isString && da != null && db != null) da == db else pa.content == pb.content
    }

    companion object {
        const val DAYS = 7
        private val USER = listOf(CapSource.USER)
    }
}

/** Resolves the sleep target from what the owner already set; deterministic, read models only. */
object SleepGoals {
    const val DEFAULT_MIN = 7 * 60
    private val HOURS = Regex("""(\d+(?:\.\d+)?)\s*(?:h\b|hr|hrs|hour|hours|గం|घंट)""", RegexOption.IGNORE_CASE)

    fun resolve(database: VaultFlowDatabase): SleepGoal {
        val profile = database.healthQueries.selectProfileField(HealthFields.TARGET_SLEEP_H).executeAsOneOrNull()
            ?.let { HealthProjector.decode(it.value_json) as? JsonPrimitive }?.doubleOrNull
        if (profile != null && profile in 4.0..12.0) return SleepGoal((profile * 60).toInt(), true)
        val fromGoal = database.goalsQueries.selectVisibleGoals().executeAsList().filter { it.status == "active" }
            .firstNotNullOfOrNull { g -> hoursOf(g.title, g.metric, g.target) }
        if (fromGoal != null) return SleepGoal(fromGoal, true)
        return SleepGoal(DEFAULT_MIN, false)
    }

    /** Minutes of a sleep goal ("Sleep 7 hours", metric "hours of sleep" target "7.5"), or null if not a sleep goal. */
    fun hoursOf(title: String, metric: String, target: String): Int? {
        val text = "$title $metric $target"
        if (!isSleepGoal(title, metric)) return null
        val h = HOURS.find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: target.trim().toDoubleOrNull() ?: return null
        return if (h in 4.0..12.0) (h * 60).toInt() else null
    }

    /**
     * Goals tab: a sleep goal ("Sleep 7 hours") gets measured progress = nights at or above its target among the
     * last 7 (tracked by the phone, Health Connect or fixed by the owner). Other goals are unchanged.
     */
    fun withMeasures(state: com.vaultflow.shared.ui.GoalsUiState, database: VaultFlowDatabase, nowMs: Long): com.vaultflow.shared.ui.GoalsUiState {
        if (state.goals.none { isSleepGoal(it.title, it.metric) }) return state
        val nights = SleepReadModel(database).lastNights(SleepService.DAYS, nowMs)
        val fallback = resolve(database).minutes
        return state.copy(goals = state.goals.map { g ->
            if (!isSleepGoal(g.title, g.metric)) return@map g
            val target = hoursOf(g.title, g.metric, g.target) ?: fallback
            val met = nights.count { it.asleepMin >= target }
            val label = if (nights.isEmpty()) "No nights tracked yet" else "$met/${SleepService.DAYS} nights ≥ ${if (target % 60 == 0) "${target / 60}h" else "${target / 60}h ${target % 60}m"}"
            g.copy(measure = com.vaultflow.shared.ui.GoalMeasureUi(met, SleepService.DAYS, label))
        })
    }

    fun isSleepGoal(title: String, metric: String): Boolean {
        val t = "$title $metric".lowercase()
        return "sleep" in t || "నిద్ర" in t || "नींद" in t
    }
}
