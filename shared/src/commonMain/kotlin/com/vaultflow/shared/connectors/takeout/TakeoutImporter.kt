package com.vaultflow.shared.connectors.takeout

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.connectors.SignalIds
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.connectors.SignalMinimizer
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PersonSnapshot
import com.vaultflow.shared.jobs.sha256Hex
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PeopleCommand
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Options the owner picks per import. */
data class TakeoutOptions(
    /** "Also store phone numbers and emails" (OFF by default: only names + relation reach `people`). */
    val includeContactDetails: Boolean = false,
)

/** Content-free counts of one import (the summary card). Device-local, newest first in [TakeoutImporter.history]. */
@Serializable
data class TakeoutImportSummary(
    val importId: String,
    val at: Long,
    val filesRead: Int = 0,
    val filesRejected: Int = 0,
    val tasksAdded: Int = 0,
    val notesAdded: Int = 0,
    val eventsAdded: Int = 0,
    val eventsRemoved: Int = 0,
    val eventsSkipped: Int = 0,
    val fitDays: Int = 0,
    val peopleAdded: Int = 0,
    val alreadyImported: Int = 0,
    val unknownTimeZones: Int = 0,
    val undone: Boolean = false,
    val error: String? = null,
) {
    val added: Int get() = tasksAdded + notesAdded + eventsAdded + peopleAdded
}

data class TakeoutUndoResult(val undone: Int, val conflicts: Int, val refused: Int)

/**
 * Offline Google bridge: a Google Takeout export the owner downloaded and picked on Desk becomes VaultFlow data,
 * with no network, OAuth or tokens (docs/plans/connectors-google.md "Offline bridge").
 *
 * - Tasks → `task` items (done when completed), Keep → `note` items, Calendar → planner `fixed_events` for the next
 *   [CALENDAR_DAYS] days (recurrences expanded), Fit → `health.daily` signals (same shape as Health Connect,
 *   last [FIT_DAYS] days only, §12 health governance), Contacts → `people` (name + relation; phone/email only
 *   when [TakeoutOptions.includeContactDetails]).
 * - **Provenance:** every row carries `IMPORT:google.<product>` caps (Keep also `NOTE:google.keep`), never USER,
 *   so imported text never reaches the planner context; it is reachable only via `query_reader`.
 * - **Idempotent:** ids are hashes of a stable import key (task id, note creation time, event UID + start…);
 *   a re-import adds only what is new and never overwrites the owner's edits. A row undone earlier comes back.
 * - **Undo import:** all undoable events of one import share a saga id ([TakeoutImportSummary.importId]); undo
 *   appends the inverse of each (pure `inverse()`, newest first). Health signals are Irreversible observations
 *   (expire after 30 days) and are not part of the saga.
 * - Every write is an `EventStore.append()`; the only direct write is the device-local summary in `local_health`.
 */
class TakeoutImporter(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val vf = database.vaultFlowQueries
    private val conn = database.connectorsQueries
    private val people = database.peopleQueries
    private val night = database.nightQueries
    private val brain = database.brainQueries
    private val mutex = Mutex()

    /** Parsed export (pure; no database access). */
    data class Parsed(
        val tasks: List<TakeoutTask> = emptyList(),
        val notes: List<TakeoutNote> = emptyList(),
        val calendarFiles: Int = 0,
        val occurrences: List<IcsOccurrence> = emptyList(),
        val eventsSkipped: Int = 0,
        val unknownTimeZones: Int = 0,
        val fitDays: List<FitDay> = emptyList(),
        val contacts: List<TakeoutContact> = emptyList(),
        val unreadable: Int = 0,
    )

    fun parse(files: List<TakeoutFile>, nowMs: Long): Parsed {
        val (from, to) = calendarWindow(nowMs)
        val tasks = ArrayList<TakeoutTask>()
        val notes = ArrayList<TakeoutNote>()
        val occ = ArrayList<IcsOccurrence>()
        val summaryFit = LinkedHashMap<String, FitDay>()
        val dayFit = LinkedHashMap<String, FitDay>()
        val contacts = ArrayList<TakeoutContact>()
        var calendars = 0
        var skipped = 0
        var unknownTz = 0
        var unreadable = 0
        for (f in files) {
            when (TakeoutPaths.kindOf(f.path)) {
                TakeoutKind.TASKS -> GoogleTasksParser.parse(f.text)?.let(tasks::addAll) ?: unreadable++
                TakeoutKind.KEEP -> GoogleKeepParser.parse(f.path, f.text)?.let(notes::add)
                TakeoutKind.CALENDAR -> {
                    calendars++
                    val r = IcsCalendar.expand(f.text, from, to)
                    occ += r.occurrences
                    skipped += r.skippedAllDay + r.skippedCancelled + r.skippedFree + r.invalid
                    unknownTz += r.unknownTimeZones
                }
                TakeoutKind.FIT_SUMMARY -> GoogleFitCsvParser.parseSummary(f.text).forEach { summaryFit[it.day] = it }
                TakeoutKind.FIT_DAY -> GoogleFitCsvParser.parseDay(f.path, f.text)?.let { dayFit[it.day] = it }
                TakeoutKind.CONTACTS -> contacts += VcfParser.parse(f.text)
                null -> Unit
            }
        }
        val today = IstTime.toLocalDateTime(nowMs).date
        val oldest = today.plus(DatePeriod(days = -FIT_DAYS))
        val fit = (dayFit + summaryFit).values
            .filter { d -> runCatching { LocalDate.parse(d.day) }.getOrNull()?.let { it >= oldest && it < today } == true }
            .sortedBy { it.day }
        return Parsed(
            tasks = tasks.take(MAX_ROWS), notes = notes.take(MAX_ROWS), calendarFiles = calendars,
            occurrences = occ.take(MAX_ROWS), eventsSkipped = skipped, unknownTimeZones = unknownTz,
            fitDays = fit, contacts = contacts.take(MAX_ROWS), unreadable = unreadable,
        )
    }

    /** Parses [files] and appends everything new as one undoable saga. [rejectedFiles] = files the reader refused. */
    suspend fun import(files: List<TakeoutFile>, options: TakeoutOptions = TakeoutOptions(), rejectedFiles: Int = 0): TakeoutImportSummary =
        mutex.withLock {
            val nowMs = clockNowMs()
            val parsed = parse(files, nowMs)
            val importId = Id("tko-imp-" + Id.uuidv7(nowMs).value)
            val cmds = ArrayList<Command>()
            var already = 0

            var tasks = 0
            val seen = HashSet<String>()
            for (t in parsed.tasks) {
                val id = itemId(TASK_PREFIX, "tasks|${t.listId}|${t.taskId}")
                if (!seen.add(id)) continue
                if (itemExists(id)) { already++; continue }
                val due = t.dueDay?.let { IstTime.toEpochMs(LocalDateTime(LocalDate.parse(it), DUE_TIME)) }
                cmds += Command.CreateItem(
                    Id(id),
                    ItemSnapshot(kind = "task", title = t.title, body = t.notes, status = if (t.completed) "done" else "open", dueAt = due),
                    CAPS_TASKS,
                )
                tasks++
            }
            var notes = 0
            for (n in parsed.notes) {
                val id = itemId(NOTE_PREFIX, "keep|${n.key}")
                if (!seen.add(id)) continue
                if (itemExists(id)) { already++; continue }
                cmds += Command.CreateItem(Id(id), ItemSnapshot(kind = "note", title = n.title, body = n.body), CAPS_KEEP)
                notes++
            }
            var eventsAdded = 0
            var eventsRemoved = 0
            if (parsed.calendarFiles > 0) {
                val wanted = LinkedHashMap<String, FixedEventSnapshot>()
                for (o in parsed.occurrences) {
                    val title = o.title.replace('\n', ' ').take(80)
                    wanted[CAL_PREFIX + sha256Hex("${o.uid}|${o.startMs}|${o.endMs}|$title").take(24)] = FixedEventSnapshot(title, o.startMs, o.endMs)
                }
                for ((id, snap) in wanted) {
                    if (vf.selectFixedEventById(id).executeAsOneOrNull()?.deleted == 0L) { already++; continue }
                    cmds += Command.CreateFixedEvent(Id(id), snap, CAPS_CALENDAR); eventsAdded++
                }
                // A newer export is the calendar's current truth: imported events that moved or vanished go away.
                val (from, to) = calendarWindow(nowMs)
                for (row in vf.selectActiveFixedEventsBetween(from, to).executeAsList()) {
                    if (row.id.startsWith(CAL_PREFIX) && row.id !in wanted) {
                        cmds += Command.DeleteFixedEvent(Id(row.id), FixedEventSnapshot(row.title, row.start_at, row.end_at), CAPS_CALENDAR)
                        eventsRemoved++
                    }
                }
            }
            var peopleAdded = 0
            for (c in parsed.contacts) {
                val id = PEOPLE_PREFIX + sha256Hex("contacts|" + c.name.lowercase()).take(24)
                if (!seen.add(id)) continue
                val row = people.selectPersonById(id).executeAsOneOrNull()
                if (row != null && row.deleted == 0L && row.snap_hlc.isNotEmpty()) { already++; continue }
                val snap = PersonSnapshot(
                    name = c.name,
                    relation = c.relation,
                    phone = c.phone.takeIf { options.includeContactDetails },
                    email = c.email.takeIf { options.includeContactDetails },
                )
                cmds += PeopleCommand.CreatePerson(Id(id), snap, CAPS_CONTACTS)
                peopleAdded++
            }

            var error: String? = null
            try {
                for (chunk in cmds.chunked(BATCH)) {
                    val bad = eventStore.append(chunk, Actor.SYSTEM, importId).firstOrNull { it !is AppendOutcome.Applied }
                    if (bad != null) { error = "append_" + (bad::class.simpleName ?: "failed"); break }
                }
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                error = "error:" + (e::class.simpleName ?: "Exception")
            }
            if (error != null) {
                undoSagaLocked(importId.value) // compensate: an import is all or nothing
                tasks = 0; notes = 0; eventsAdded = 0; eventsRemoved = 0; peopleAdded = 0
            }
            val fitDays = if (error == null) recordFit(parsed.fitDays, nowMs) else 0

            val summary = TakeoutImportSummary(
                importId = importId.value, at = nowMs,
                filesRead = files.size, filesRejected = rejectedFiles + parsed.unreadable,
                tasksAdded = tasks, notesAdded = notes, eventsAdded = eventsAdded, eventsRemoved = eventsRemoved,
                eventsSkipped = parsed.eventsSkipped, fitDays = fitDays, peopleAdded = peopleAdded,
                alreadyImported = already, unknownTimeZones = parsed.unknownTimeZones, error = error,
            )
            saveHistory(listOf(summary) + history().filter { it.importId != summary.importId })
            summary
        }

    /** Undo one import: inverse of every not-yet-undone event of its saga, newest first. */
    suspend fun undoImport(importId: String): TakeoutUndoResult = mutex.withLock {
        val r = undoSagaLocked(importId)
        saveHistory(history().map { if (it.importId == importId) it.copy(undone = true) else it })
        r
    }

    fun canUndo(importId: String): Boolean = brain.selectUndoableSagaEvents(importId).executeAsList().isNotEmpty()

    /** Device-local import history (content-free counts), newest first. */
    fun history(): List<TakeoutImportSummary> {
        val raw = night.selectHealth(COMPONENT).executeAsOneOrNull()?.metric_json ?: return emptyList()
        return runCatching { EventCodec.json.decodeFromString(ListSerializer(TakeoutImportSummary.serializer()), raw) }.getOrDefault(emptyList())
    }

    private suspend fun undoSagaLocked(importId: String): TakeoutUndoResult {
        var undone = 0; var conflicts = 0; var refused = 0
        for (id in brain.selectUndoableSagaEvents(importId).executeAsList()) {
            when (eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER).single()) {
                is AppendOutcome.Applied -> undone++
                is AppendOutcome.Conflict -> conflicts++
                is AppendOutcome.Refused -> refused++
            }
        }
        return TakeoutUndoResult(undone, conflicts, refused)
    }

    private suspend fun recordFit(days: List<FitDay>, nowMs: Long): Int {
        val cmds = ArrayList<Command>()
        for (d in days) {
            val raw = Signal(
                id = SignalIds.of(SignalKinds.HEALTH_DAILY, "takeout|${d.day}|${d.steps}|${d.sleepMin}|${d.restingHr}|${d.activeMin}"),
                source = SOURCE_FIT,
                kind = SignalKinds.HEALTH_DAILY,
                at = nowMs,
                data = buildJsonObject {
                    put("day", d.day)
                    d.steps?.let { put("steps", it) }
                    d.sleepMin?.let { put("sleep_min", it) }
                    d.restingHr?.let { put("resting_hr", it) }
                    d.activeMin?.let { put("active_min", it) }
                },
            )
            val s = SignalMinimizer.minimize(raw) ?: continue
            if (conn.selectSignalById(s.id.value).executeAsOneOrNull() != null) continue
            cmds += RecordSignalCommand(s.id, s.source, s.kind, s.at, s.data, nowMs + HealthDailyReader.RETENTION_MS, s.sensitivity, CAPS_FIT)
        }
        if (cmds.isNotEmpty()) eventStore.append(cmds, Actor.SYSTEM)
        return cmds.size
    }

    private fun itemExists(id: String): Boolean {
        val row = vf.selectItemByIdRaw(id).executeAsOneOrNull() ?: return false
        return row.kind.isNotEmpty() && row.deleted == 0L
    }

    private fun itemId(prefix: String, key: String): String = prefix + sha256Hex(key).take(24)

    private fun saveHistory(list: List<TakeoutImportSummary>) {
        val json = EventCodec.json.encodeToString(ListSerializer(TakeoutImportSummary.serializer()), list.take(MAX_HISTORY))
        night.upsertHealth(COMPONENT, clockNowMs(), null, json, clockNowMs())
    }

    companion object {
        const val COMPONENT = "connector.google.takeout"
        const val CALENDAR_DAYS = 60
        const val FIT_DAYS = 30
        const val MAX_ROWS = 20_000
        const val MAX_HISTORY = 10
        private const val BATCH = 250
        val DUE_TIME = LocalTime(9, 0)

        const val TASK_PREFIX = "tko-task-"
        const val NOTE_PREFIX = "tko-keep-"
        const val CAL_PREFIX = "tko-cal-"
        const val PEOPLE_PREFIX = "tko-ppl-"
        const val SOURCE_FIT = "import.google.fit"

        /** External provenance: never USER, so never planner context (ARCHITECTURE §5 [2], §19). */
        val CAPS_TASKS: List<CapSource> = listOf(CapSource("IMPORT:google.tasks"))
        val CAPS_KEEP: List<CapSource> = listOf(CapSource("IMPORT:google.keep"), CapSource.note("google.keep"))
        val CAPS_CALENDAR: List<CapSource> = listOf(CapSource("IMPORT:google.calendar"))
        val CAPS_FIT: List<CapSource> = listOf(CapSource("IMPORT:google.fit"))
        val CAPS_CONTACTS: List<CapSource> = listOf(CapSource("IMPORT:google.contacts"))

        /** [start of today IST, +[CALENDAR_DAYS] days). */
        fun calendarWindow(nowMs: Long): Pair<Long, Long> {
            val today = IstTime.toLocalDateTime(nowMs).date
            val from = IstTime.toEpochMs(LocalDateTime(today, LocalTime(0, 0)))
            return from to from + CALENDAR_DAYS * 86_400_000L
        }
    }
}
