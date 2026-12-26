package com.vaultflow.shared.connectors

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.jobs.sha256Hex
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordLedgerEntryCommand
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Content-free per-connector counters (device-local `local_health`, component `connector.<id>`). */
data class ConnectorCounters(
    val recorded: Long = 0,
    val deduped: Long = 0,
    val invalid: Long = 0,
    val droppedSensitive: Long = 0,
    val ignoredPackage: Long = 0,
    val notTransaction: Long = 0,
    val fixedCreated: Long = 0,
    val fixedRemoved: Long = 0,
    val lastPullAt: Long? = null,
    val lastError: String? = null,
)

data class IngestReport(
    val recorded: List<RecordedSignal> = emptyList(),
    val ledgerEntries: Int = 0,
    val fixedCreated: Int = 0,
    val fixedRemoved: Int = 0,
)

/**
 * Slice 10 connector hub (ARCHITECTURE §10): connector `pull()` / notification → [SignalMinimizer] →
 * ONE `EventStore.append()` (`signal.recorded`, plus `ledger.recorded` for UPI, plus `fixed.created` /
 * `fixed.deleted` for calendar) → Projector → read models → [SignalBus] (rules engine).
 * Never writes a read model itself; only the device-local `local_health` counters.
 * Raw notification text never leaves [onNotification]: OTP/PIN texts only bump a drop counter.
 */
class ConnectorService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    val connectors: List<Connector>,
    private val bus: SignalBus = SignalBus(),
    private val onFixedEventsChanged: suspend () -> Unit = {},
    /**
     * Owner decision (2026-12-26): Money is removed from the app. When false, a parsed payment
     * notification is counted as `not_transaction` and nothing about it (amount, counterparty, app)
     * is stored. OTP/PIN text is still dropped first by the parser. Tests keep the old behaviour.
     */
    private val recordPayments: Boolean = true,
) {
    private val conn = database.connectorsQueries
    private val night = database.nightQueries
    private val vf = database.vaultFlowQueries
    private val mutex = Mutex()

    val signalBus: SignalBus get() = bus

    /** Flow G notifications path. Returns what happened (content-free). */
    suspend fun onNotification(n: RawNotification): UpiParseResult {
        // Mail apps: metadata only (pkg + IST hour). Title / text are never looked at on this path.
        if (MailNotificationMeta.isMailApp(n.pkg)) {
            MailNotificationMeta.signal(n)?.let { ingest(ConnectorIds.NOTIFICATIONS, listOf(it), listOf(CapSource.notif(n.pkg)), NOTIFICATION_RETENTION_MS) }
            return UpiParseResult.MailCounted
        }
        val result = UpiNotificationParser.parse(n)
        when (result) {
            UpiParseResult.DroppedSensitive -> bump(ConnectorIds.NOTIFICATIONS) { it.copy(droppedSensitive = it.droppedSensitive + 1) }
            UpiParseResult.IgnoredPackage -> bump(ConnectorIds.NOTIFICATIONS) { it.copy(ignoredPackage = it.ignoredPackage + 1) }
            UpiParseResult.NotTransaction -> bump(ConnectorIds.NOTIFICATIONS) { it.copy(notTransaction = it.notTransaction + 1) }
            UpiParseResult.MailCounted -> Unit
            is UpiParseResult.Transaction -> {
                if (!recordPayments) {
                    bump(ConnectorIds.NOTIFICATIONS) { it.copy(notTransaction = it.notTransaction + 1) }
                    return UpiParseResult.NotTransaction
                }
                val signal = Signal(
                    id = SignalIds.of(SignalKinds.MONEY_UPI, "${n.pkg}|${n.key}|${n.postedAt}"),
                    source = ConnectorIds.NOTIFICATIONS,
                    kind = SignalKinds.MONEY_UPI,
                    at = n.postedAt,
                    data = buildJsonObject {
                        put("amount_paise", result.amountPaise)
                        put("direction", result.direction)
                        put("counterparty", result.counterparty)
                        put("app", result.app)
                    },
                )
                ingest(ConnectorIds.NOTIFICATIONS, listOf(signal), listOf(CapSource.notif(n.pkg)), NOTIFICATION_RETENTION_MS)
            }
        }
        return result
    }

    suspend fun pull(connector: Connector, nowMs: Long = clockNowMs()): IngestReport {
        if (connector.status().state != ConnectorState.READY) return IngestReport()
        val since = counters(connector.id).lastPullAt ?: (nowMs - connector.retentionMs)
        val signals = try {
            connector.pull(since, nowMs)
        } catch (e: Exception) {
            bump(connector.id) { it.copy(lastError = e::class.simpleName ?: "error") }
            return IngestReport()
        }
        val report = if (connector.id == ConnectorIds.CALENDAR) {
            syncCalendar(signals, nowMs)
        } else {
            ingest(connector.id, signals, ConnectorIds.caps(connector.id), connector.retentionMs)
        }
        bump(connector.id) { it.copy(lastPullAt = nowMs, lastError = null) }
        return report
    }

    suspend fun pullAll(nowMs: Long = clockNowMs()): Map<String, IngestReport> = connectors.associate { it.id to pull(it, nowMs) }

    /** Minimise → dedupe → one append (signals + ledger) → bus. */
    suspend fun ingest(connectorId: String, raw: List<Signal>, caps: List<CapSource>, retentionMs: Long): IngestReport {
        val accepted = mutableListOf<Signal>()
        var invalid = 0
        var deduped = 0
        mutex.withLock {
            for (s in raw) {
                val m = SignalMinimizer.minimize(s)
                if (m == null || m.kind == SignalKinds.CALENDAR_EVENT) { invalid++; continue }
                if (conn.selectSignalById(m.id.value).executeAsOneOrNull() != null || accepted.any { it.id == m.id }) { deduped++; continue }
                accepted += m
            }
            if (accepted.isNotEmpty()) {
                val cmds = mutableListOf<Command>()
                for (s in accepted) {
                    cmds += RecordSignalCommand(s.id, s.source, s.kind, s.at, s.data, s.at + retentionMs, s.sensitivity, caps)
                    if (s.kind == SignalKinds.MONEY_UPI) cmds += ledgerCommand(s, caps)
                }
                eventStore.append(cmds, Actor.SYSTEM)
            }
        }
        bump(connectorId) { it.copy(recorded = it.recorded + accepted.size, deduped = it.deduped + deduped, invalid = it.invalid + invalid) }
        val recorded = accepted.map { RecordedSignal(it, caps) }
        recorded.forEach { bus.emit(it) }
        return IngestReport(recorded, ledgerEntries = accepted.count { it.kind == SignalKinds.MONEY_UPI })
    }

    /**
     * Calendar → planner fixed events (5b `fixed.created`) for [CalendarSync.window]: creates new ones,
     * deletes calendar-sourced ones that vanished (moved, renamed, cancelled). Idempotent; fixed-event
     * ids are hashes, so no provider ids are stored. Titles carry `SENSOR:android.calendar` caps.
     */
    suspend fun syncCalendar(raw: List<Signal>, nowMs: Long): IngestReport {
        val (from, to) = CalendarSync.window(nowMs)
        val caps = ConnectorIds.caps(ConnectorIds.CALENDAR)
        var created = 0
        var removed = 0
        var invalid = 0
        mutex.withLock {
            val wanted = linkedMapOf<String, FixedEventSnapshot>()
            for (s in raw) {
                val m = SignalMinimizer.minimize(s)?.takeIf { it.kind == SignalKinds.CALENDAR_EVENT }
                if (m == null) { invalid++; continue }
                val start = m.data.long("start_at")
                val end = m.data.long("end_at")
                if (end <= from || start >= to) continue
                val title = m.data["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                wanted[CalendarSync.fixedId(m.data.str("event_key"), start, end, title)] = FixedEventSnapshot(title, start, end)
            }
            val existing = vf.selectActiveFixedEventsBetween(from, to).executeAsList().filter { it.id.startsWith(CalendarSync.PREFIX) }
            val existingIds = existing.map { it.id }.toSet()
            val cmds = mutableListOf<Command>()
            for ((id, snap) in wanted) {
                if (id !in existingIds && vf.selectFixedEventById(id).executeAsOneOrNull()?.deleted != 0L) {
                    cmds += Command.CreateFixedEvent(Id(id), snap, caps); created++
                }
            }
            for (row in existing) {
                if (row.id !in wanted) {
                    cmds += Command.DeleteFixedEvent(Id(row.id), FixedEventSnapshot(row.title, row.start_at, row.end_at), caps); removed++
                }
            }
            if (cmds.isNotEmpty()) eventStore.append(cmds, Actor.SYSTEM)
        }
        bump(ConnectorIds.CALENDAR) { it.copy(fixedCreated = it.fixedCreated + created, fixedRemoved = it.fixedRemoved + removed, invalid = it.invalid + invalid) }
        if (created + removed > 0) onFixedEventsChanged()
        return IngestReport(fixedCreated = created, fixedRemoved = removed)
    }

    fun counters(connectorId: String): ConnectorCounters {
        val row = night.selectHealth(COMPONENT_PREFIX + connectorId).executeAsOneOrNull() ?: return ConnectorCounters()
        val j = runCatching { EventCodec.json.parseToJsonElement(row.metric_json.orEmpty()) as JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        fun n(k: String) = (j[k] as? JsonPrimitive)?.longOrNull ?: 0L
        return ConnectorCounters(
            recorded = n("recorded"), deduped = n("deduped"), invalid = n("invalid"),
            droppedSensitive = n("dropped_sensitive"), ignoredPackage = n("ignored_package"), notTransaction = n("not_transaction"),
            fixedCreated = n("fixed_created"), fixedRemoved = n("fixed_removed"),
            lastPullAt = row.last_ok, lastError = row.last_err,
        )
    }

    private suspend fun bump(connectorId: String, f: (ConnectorCounters) -> ConnectorCounters) = mutex.withLock {
        val c = f(counters(connectorId))
        val json = buildJsonObject {
            put("recorded", c.recorded); put("deduped", c.deduped); put("invalid", c.invalid)
            put("dropped_sensitive", c.droppedSensitive); put("ignored_package", c.ignoredPackage)
            put("not_transaction", c.notTransaction); put("fixed_created", c.fixedCreated); put("fixed_removed", c.fixedRemoved)
        }
        night.upsertHealth(COMPONENT_PREFIX + connectorId, c.lastPullAt, c.lastError, json.toString(), clockNowMs())
    }

    private fun ledgerCommand(s: Signal, caps: List<CapSource>): Command {
        val app = s.data.str("app")
        return RecordLedgerEntryCommand(
            entryId = Id("led-" + s.id.value.removePrefix("sig-")),
            payload = LedgerEntryRecordedPayload(
                at = s.at,
                amountPaise = s.data.long("amount_paise"),
                direction = s.data.str("direction"),
                counterparty = s.data.str("counterparty"),
                source = "upi.$app",
                rawRef = s.id.value,
            ),
            caps = caps,
        )
    }

    private fun JsonObject.long(k: String): Long = (this[k] as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.str(k: String): String = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()

    companion object {
        const val COMPONENT_PREFIX = "connector."
        const val NOTIFICATION_RETENTION_MS = 30L * 86_400_000L
    }
}

/** Calendar window + deterministic fixed-event ids (shared by the platform connector and the hub). */
object CalendarSync {
    const val PREFIX = "cal-"
    const val DAYS_AHEAD = 14

    /** [start of today IST, +[DAYS_AHEAD] days). */
    fun window(nowMs: Long): Pair<Long, Long> {
        val today = IstTime.toLocalDateTime(nowMs).date
        val from = IstTime.toEpochMs(LocalDateTime(today, LocalTime(0, 0)))
        return from to from + DAYS_AHEAD * 86_400_000L
    }

    fun fixedId(eventKey: String, start: Long, end: Long, title: String): String =
        PREFIX + sha256Hex("$eventKey|$start|$end|$title").take(24)
}
