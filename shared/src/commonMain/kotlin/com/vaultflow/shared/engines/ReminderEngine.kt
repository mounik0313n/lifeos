package com.vaultflow.shared.engines

import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase

interface PlatformAlarmScheduler {
    fun canScheduleExactAlarms(): Boolean
    fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long)
    fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long)
    fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long)
    fun cancelAlarm(reminderId: String, requestCode: Int)
}

data class ReminderInvariantResult(
    val expectedCount: Int,
    val armedCount: Int,
    val ok: Boolean,
)

/**
 * Device-affinity-aware reminder engine (ARCHITECTURE §7).
 * - Never arms placeholder reminders (`selectArmableReminders`).
 * - Falls back to inexact alarms + writes `local_warnings` row if `canScheduleExactAlarms()` is false.
 * - Uses deterministic FNV-1a request codes so re-arming is idempotent.
 * - Armed state lives exclusively in device-local `local_alarm_registry`.
 */
class ReminderEngine(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val scheduler: PlatformAlarmScheduler,
    private val deviceAffinity: String = "phone",
    private val clockNowMs: () -> Long,
) {
    private val queries = database.vaultFlowQueries

    fun armSingle(
        reminderId: String,
        fireAtMs: Long,
        alarmClock: Boolean = true,
    ) {
        val nowMs = clockNowMs()
        val requestCode = stableRequestCode(reminderId)
        if (scheduler.canScheduleExactAlarms()) {
            if (alarmClock) {
                scheduler.scheduleExactAlarmClock(reminderId, requestCode, fireAtMs)
            } else {
                scheduler.scheduleExactWhileIdle(reminderId, requestCode, fireAtMs)
            }
            queries.resolveWarningByKindAndScope(
                resolved_at = nowMs,
                kind = WARN_EXACT_ALARM_FALLBACK,
                scope = deviceAffinity,
            )
        } else {
            scheduler.scheduleInexactWhileIdle(reminderId, requestCode, fireAtMs)
            queries.insertWarningIfAbsent(
                id = Id.uuidv7(nowMs).value,
                kind = WARN_EXACT_ALARM_FALLBACK,
                scope = deviceAffinity,
                severity = "warn",
                message_code = "exact_alarm_denied",
                created_at = nowMs,
            )
        }
        queries.upsertLocalAlarm(
            reminder_id = reminderId,
            os_registered = 1L,
            request_code = requestCode.toLong(),
            armed_at = nowMs,
        )
    }

    fun rearmAll(nowMs: Long = clockNowMs()) {
        val armable = queries.selectArmableReminders(deviceAffinity, nowMs).executeAsList()
        val armableIds = armable.map { it.id }.toSet()

        // Cancel stale OS alarms that are no longer armable.
        val existing = queries.selectAllLocalAlarms().executeAsList()
        for (row in existing) {
            if (row.reminder_id !in armableIds) {
                scheduler.cancelAlarm(row.reminder_id, row.request_code.toInt())
                queries.deleteLocalAlarmById(row.reminder_id)
            }
        }

        // Arm all future valid reminders for this device's affinity.
        for (rem in armable) {
            armSingle(reminderId = rem.id, fireAtMs = rem.fire_at, alarmClock = true)
        }
    }

    fun checkInvariant(nowMs: Long = clockNowMs()): ReminderInvariantResult {
        val expected = queries.selectArmableReminders(deviceAffinity, nowMs).executeAsList().size
        val armed = queries.selectAllLocalAlarms().executeAsList().count { it.os_registered == 1L }
        return ReminderInvariantResult(
            expectedCount = expected,
            armedCount = armed,
            ok = expected == armed,
        )
    }

    suspend fun onFired(reminderId: String, firedAtMs: Long = clockNowMs()) {
        eventStore.append(
            commands = listOf(Command.RecordReminderFired(Id(reminderId), firedAtMs)),
            actor = Actor.SYSTEM,
        )
        queries.deleteLocalAlarmById(reminderId)
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return
        val rrule = rem.rrule
        if (rrule != null && rem.cancelled == 0L) {
            val nextMs = Rrule.nextOccurrence(rrule, firedAtMs)
            if (nextMs != null) {
                eventStore.append(
                    commands = listOf(
                        Command.ScheduleReminder(
                            reminderId = Id(reminderId),
                            snapshot = ReminderSnapshot(
                                itemId = rem.item_id,
                                fireAt = nextMs,
                                rrule = rrule,
                                channel = rem.channel,
                                deviceAffinity = rem.device_affinity,
                            ),
                        ),
                    ),
                    actor = Actor.SYSTEM,
                )
                if (rem.device_affinity == deviceAffinity) {
                    armSingle(reminderId, nextMs)
                }
            }
        }
    }

    suspend fun markDone(reminderId: String) {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return
        eventStore.append(
            commands = listOf(
                Command.CancelReminder(
                    reminderId = Id(reminderId),
                    snapshot = ReminderSnapshot(
                        itemId = rem.item_id,
                        fireAt = rem.fire_at,
                        rrule = rem.rrule,
                        channel = rem.channel,
                        deviceAffinity = rem.device_affinity,
                        lastFired = rem.last_fired,
                    ),
                ),
            ),
            actor = Actor.USER,
        )
        scheduler.cancelAlarm(reminderId, stableRequestCode(reminderId))
        queries.deleteLocalAlarmById(reminderId)
    }

    suspend fun snooze10m(reminderId: String, nowMs: Long = clockNowMs()) {
        reschedule(reminderId, nowMs + 10L * 60L * 1000L)
    }

    suspend fun reschedule(reminderId: String, newFireAtMs: Long) {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return
        eventStore.append(
            commands = listOf(
                Command.ScheduleReminder(
                    reminderId = Id(reminderId),
                    snapshot = ReminderSnapshot(
                        itemId = rem.item_id,
                        fireAt = newFireAtMs,
                        rrule = rem.rrule,
                        channel = rem.channel,
                        deviceAffinity = rem.device_affinity,
                        lastFired = rem.last_fired,
                    ),
                ),
            ),
            actor = Actor.USER,
        )
        if (rem.device_affinity == deviceAffinity) {
            armSingle(reminderId, newFireAtMs)
        }
    }

    companion object {
        const val WARN_EXACT_ALARM_FALLBACK = "exact_alarm_fallback"

        /** Deterministic non-negative FNV-1a 32-bit hash of the reminder ID. */
        fun stableRequestCode(reminderId: String): Int {
            var hash = 0x811c9dc5.toInt()
            for (b in reminderId.encodeToByteArray()) {
                hash = hash xor (b.toInt() and 0xFF)
                hash *= 0x01000193
            }
            return hash and 0x7FFFFFFF
        }
    }
}
