package com.vaultflow.shared.connectors

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject

/**
 * ARCHITECTURE §10 connector contract (Slice 10). Platform code implements [Connector] (thin OS
 * adapters); everything after `pull()` — minimisation, events, ledger, rules — is shared.
 * Times are UTC epoch ms (the spec's `Instant`/`Duration` are expressed as `Long` ms, AGENTS.md).
 */
interface Connector {
    val id: String

    /** Android permission / special-access names this connector needs (shown on Settings → Connectors). */
    val permissions: List<String>

    /** One-line purpose shown next to the permission request. */
    val purpose: String

    /** Hot-tier TTL for the signals this connector produces. */
    val retentionMs: Long

    suspend fun status(): ConnectorStatus

    /** Normalised, minimised signals observed since [sinceMs]. Must not throw for "no data". */
    suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal>
}

enum class ConnectorState { READY, NEEDS_PERMISSION, UNAVAILABLE }

data class ConnectorStatus(val state: ConnectorState, val detail: String = "")

/** §10 `Signal`. [data] holds numbers/short strings only; [SignalMinimizer] enforces the per-kind shape. */
data class Signal(
    val id: Id,
    val source: String,
    val kind: String,
    val at: Long,
    val data: JsonObject,
    val sensitivity: String = SENSITIVITY_NORMAL,
) {
    companion object {
        const val SENSITIVITY_NORMAL = "normal"
        const val SENSITIVITY_MONEY = "money"
        const val SENSITIVITY_HEALTH = "health"
    }
}

/** A signal after it was recorded as `signal.recorded` (what the rules engine sees). */
data class RecordedSignal(val signal: Signal, val caps: List<CapSource>)

/** §10 SignalBus: in-process fan-out of freshly recorded signals to the rules engine. */
class SignalBus {
    private val flow = MutableSharedFlow<RecordedSignal>(extraBufferCapacity = 64)
    val signals: SharedFlow<RecordedSignal> = flow.asSharedFlow()

    suspend fun emit(s: RecordedSignal) = flow.emit(s)
}

/** Signal kinds produced by the Slice 10 phone connectors. */
object SignalKinds {
    const val MONEY_UPI = "money.upi"
    const val USAGE_APPS = "usage.apps"
    const val CALENDAR_EVENT = "calendar.event"
    const val DEVICE_BATTERY = "device.battery"
    const val DEVICE_STORAGE = "device.storage"
    const val HEALTH_DAILY = "health.daily"

    /** Phone call metadata (direction, start, duration, hashed contact key); owner decision 2026-12-26. */
    const val CALL_LOG = "call.log"

    /** Mail-app notification counted per IST hour (no title/text); owner decision 2026-12-26. */
    const val EMAIL_RECEIVED = "email.received"

    /** Desk drift (§17): bus-only, derived from already-recorded work.activity signals; never stored. */
    const val WORK_DRIFT = "work.drift"
}

/** Connector ids (also the `SENSOR:<id>` / health component suffix). */
object ConnectorIds {
    const val NOTIFICATIONS = "android.notifications"
    const val USAGE = "android.usage"
    const val CALENDAR = "android.calendar"
    const val DEVICE = "android.device"
    const val HEALTH = "android.health"
    const val CALL_LOG = "android.calllog"

    /** Call-log provenance tag (untrusted, never USER). */
    val CALLLOG_CAP = CapSource("CALLLOG")

    /** Provenance of a connector's signals: external, never USER, so never planner context. */
    fun caps(connectorId: String): List<CapSource> =
        if (connectorId == CALL_LOG) listOf(CALLLOG_CAP) else listOf(CapSource("SENSOR:$connectorId"))
}
