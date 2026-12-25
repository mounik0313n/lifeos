package com.vaultflow.shared.engines

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonPrimitive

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
 * - Handles missed reminders once on `rearmAll()` (`selectMissedReminders`).
 * - Advances recurring series from the **scheduled `fire_at` anchor**, never from `firedAt`.
 * - Snooze creates a separate one-shot reminder so the recurring series never drifts.
 * - Falls back to inexact alarms + writes `local_warnings` row if `canScheduleExactAlarms()` is false.
 */
class ReminderEngine(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val scheduler: PlatformAlarmScheduler,
    private val deviceAffinity: String = "phone",
    private val clockNowMs: () -> Long,
    private val onMissedReminder: ((reminderId: String, scheduledFireAtMs: Long) -> Unit)? = null,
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

    suspend fun rearmAll(nowMs: Long = clockNowMs()) {
        // 1. Process missed reminders whose fire_at passed while not fired & not cancelled.
        val missed = queries.selectMissedReminders(deviceAffinity, nowMs).executeAsList()
        for (rem in missed) {
            val scheduledAnchor = rem.fire_at
            eventStore.append(
                commands = listOf(Command.RecordReminderFired(Id(rem.id), nowMs)),
                actor = Actor.SYSTEM,
            )
            queries.deleteLocalAlarmById(rem.id)
            onMissedReminder?.invoke(rem.id, scheduledAnchor)
            val rrule = rem.rrule
            if (rrule != null && rem.cancelled == 0L) {
                val nextMs = Rrule.nextOccurrence(rrule, anchorMs = scheduledAnchor, nowMs = nowMs)
                if (nextMs != null) {
                    eventStore.append(
                        commands = listOf(
                            Command.ScheduleReminder(
                                reminderId = Id(rem.id),
                                snapshot = ReminderSnapshot(
                                    itemId = rem.item_id,
                                    fireAt = nextMs,
                                    rrule = rrule,
                                    channel = rem.channel,
                                    deviceAffinity = rem.device_affinity,
                                    lastFired = nowMs,
                                ),
                            ),
                        ),
                        actor = Actor.SYSTEM,
                    )
                }
            }
        }

        // 2. Reconcile OS alarms with future armable reminders for this device's affinity.
        val armable = queries.selectArmableReminders(deviceAffinity, nowMs).executeAsList()
        val armableIds = armable.map { it.id }.toSet()

        val existing = queries.selectAllLocalAlarms().executeAsList()
        for (row in existing) {
            if (row.reminder_id !in armableIds) {
                scheduler.cancelAlarm(row.reminder_id, row.request_code.toInt())
                queries.deleteLocalAlarmById(row.reminder_id)
            }
        }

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
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull()
        val scheduledAnchor = rem?.fire_at ?: firedAtMs
        eventStore.append(
            commands = listOf(Command.RecordReminderFired(Id(reminderId), firedAtMs)),
            actor = Actor.SYSTEM,
        )
        queries.deleteLocalAlarmById(reminderId)
        val rrule = rem?.rrule
        if (rem != null && rrule != null && rem.cancelled == 0L) {
            // Compute next occurrence strictly from the SCHEDULED fire_at anchor, not firedAtMs.
            val nextMs = Rrule.nextOccurrence(rrule, anchorMs = scheduledAnchor, nowMs = firedAtMs)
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
                                lastFired = firedAtMs,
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

    /**
     * Notification "Done": cancels the reminder AND (Slice 5a) marks its linked task done via an undoable
     * `item.updated status open→done`, in the same append transaction. Only for one-shot reminders on an open,
     * non-deleted task: a recurring reminder's Done cancels the series as before but does not complete the task.
     */
    suspend fun markDone(reminderId: String) {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return
        val task = rem.item_id?.takeIf { rem.rrule.isNullOrBlank() }
            ?.let { queries.selectItemById(it).executeAsOneOrNull() }
            ?.takeIf { it.kind == "task" && it.deleted == 0L && it.status != "done" }
        val completeTask = task?.let {
            Command.UpdateItem(
                Id(it.id),
                mapOf("status" to FieldChange(JsonPrimitive(it.status), JsonPrimitive("done"))),
                listOf(CapSource.USER),
            )
        }
        eventStore.append(
            commands = listOfNotNull(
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
                completeTask,
            ),
            actor = Actor.USER,
        )
        scheduler.cancelAlarm(reminderId, stableRequestCode(reminderId))
        queries.deleteLocalAlarmById(reminderId)
    }

    /**
     * Snoozes by creating a **separate one-shot reminder** at `nowMs + 10m` so any
     * recurring series remains anchored to its scheduled `fire_at`.
     * Returns the new one-shot reminder ID.
     */
    suspend fun snooze10m(reminderId: String, nowMs: Long = clockNowMs()): String {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull()
        val snoozeId = Id.uuidv7(nowMs)
        val fireAt = nowMs + 10L * 60L * 1000L
        val affinity = rem?.device_affinity ?: deviceAffinity
        eventStore.append(
            commands = listOf(
                Command.ScheduleReminder(
                    reminderId = snoozeId,
                    snapshot = ReminderSnapshot(
                        itemId = rem?.item_id,
                        fireAt = fireAt,
                        rrule = null, // one-shot
                        channel = rem?.channel ?: "notification",
                        deviceAffinity = affinity,
                    ),
                ),
            ),
            actor = Actor.USER,
        )
        if (affinity == deviceAffinity) {
            armSingle(snoozeId.value, fireAt)
        }
        return snoozeId.value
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
