package com.vaultflow.shared.engines

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * - **Single-flight:** arm / rearmAll / onFired / markDone / snooze / reschedule / disarm run under one
 *   [Mutex], so a fire racing a cold-start `rearmAll` can't produce two `ReminderFired` events.
 * - **Idempotent fire:** `onFired` records nothing for an occurrence that is already fired
 *   (`last_fired >= fire_at`), cancelled, whose item is deleted, or (one-shot) whose item is done / archived
 *   (it disarms those instead), nor
 *   for a delivery > 1 min before the current `fire_at` (recurring series already advanced).
 * - **Missed grace:** reminders due within the last [MISSED_GRACE_MS] are armed (they fire at once
 *   as a normal fire) instead of being relabelled "missed" while their alarm is being delivered.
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
    private val lock = Mutex()

    /** fire_at last handed to the OS per reminder in this process (lets [reconcile] skip unchanged alarms). */
    private val armedFireAt = mutableMapOf<String, Long>()

    /** Arms one reminder (callback path after a capture / schedule). Skips ghosts (deleted item, cancelled). */
    suspend fun armSingle(
        reminderId: String,
        fireAtMs: Long,
        alarmClock: Boolean = true,
    ): Unit = lock.withLock {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull()
        if (rem != null && (rem.cancelled != 0L || isItemInactive(reminderId))) {
            disarmLocked(reminderId)
        } else {
            armLocked(reminderId, fireAtMs, alarmClock)
        }
    }

    /** Cancels the OS/desk alarm and forgets it locally (e.g. after its capture was undone). */
    suspend fun disarm(reminderId: String): Unit = lock.withLock { disarmLocked(reminderId) }

    private fun disarmLocked(reminderId: String) {
        scheduler.cancelAlarm(reminderId, stableRequestCode(reminderId))
        queries.deleteLocalAlarmById(reminderId)
        armedFireAt.remove(reminderId)
    }

    /** Audit #3: deleted item, or a one-shot reminder whose item is done / archived → must not fire. */
    private fun isItemInactive(reminderId: String): Boolean =
        queries.isReminderItemInactive(reminderId).executeAsOne() > 0L

    private fun armLocked(
        reminderId: String,
        fireAtMs: Long,
        alarmClock: Boolean,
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
        armedFireAt[reminderId] = fireAtMs
    }

    /**
     * Audit 2026-12-26 #4: cheap, idempotent re-sync of OS alarms with the reminder read model after ANY committed
     * change (local append incl. undo / approval / task done / editor, or an applied sync batch). Arms armable
     * reminders that are not armed (or armed at another time) and disarms registered alarms that are no longer
     * armable. Unlike [rearmAll] it never posts "missed" notices or advances series (that stays on start / boot).
     * Stable request codes make every call safe to repeat.
     */
    suspend fun reconcile(nowMs: Long = clockNowMs()): Unit = lock.withLock {
        val armable = queries.selectArmableReminders(deviceAffinity, nowMs - MISSED_GRACE_MS).executeAsList()
        val armableIds = armable.map { it.id }.toSet()
        val registered = queries.selectAllLocalAlarms().executeAsList()
        for (row in registered) {
            if (row.reminder_id !in armableIds) {
                scheduler.cancelAlarm(row.reminder_id, row.request_code.toInt())
                queries.deleteLocalAlarmById(row.reminder_id)
                armedFireAt.remove(row.reminder_id)
            }
        }
        val registeredIds = registered.filter { it.os_registered == 1L }.map { it.reminder_id }.toSet()
        for (rem in armable) {
            if (rem.id in registeredIds && armedFireAt[rem.id] == rem.fire_at) continue
            armLocked(reminderId = rem.id, fireAtMs = rem.fire_at, alarmClock = true)
        }
    }

    suspend fun rearmAll(nowMs: Long = clockNowMs()): Unit = lock.withLock {
        // 1. Process missed reminders whose fire_at passed (before the grace window) while not
        //    fired, not cancelled, and whose item still exists (and, for one-shots, is not done).
        val missed = queries.selectMissedReminders(deviceAffinity, nowMs - MISSED_GRACE_MS).executeAsList()
        for (rem in missed) {
            val scheduledAnchor = rem.fire_at
            eventStore.append(
                commands = listOf(Command.RecordReminderFired(Id(rem.id), nowMs)),
                actor = Actor.SYSTEM,
            )
            queries.deleteLocalAlarmById(rem.id)
            armedFireAt.remove(rem.id)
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

        // 2. Reconcile OS alarms with armable reminders for this device's affinity (future, or due
        //    within the grace window → fires at once). Ghosts (deleted item) are disarmed here.
        val armable = queries.selectArmableReminders(deviceAffinity, nowMs - MISSED_GRACE_MS).executeAsList()
        val armableIds = armable.map { it.id }.toSet()

        val existing = queries.selectAllLocalAlarms().executeAsList()
        for (row in existing) {
            if (row.reminder_id !in armableIds) {
                scheduler.cancelAlarm(row.reminder_id, row.request_code.toInt())
                queries.deleteLocalAlarmById(row.reminder_id)
                armedFireAt.remove(row.reminder_id)
            }
        }

        for (rem in armable) {
            armLocked(reminderId = rem.id, fireAtMs = rem.fire_at, alarmClock = true)
        }
    }

    fun checkInvariant(nowMs: Long = clockNowMs()): ReminderInvariantResult {
        val expected = queries.selectArmableReminders(deviceAffinity, nowMs - MISSED_GRACE_MS).executeAsList().size
        val armed = queries.selectAllLocalAlarms().executeAsList().count { it.os_registered == 1L }
        return ReminderInvariantResult(
            expectedCount = expected,
            armedCount = armed,
            ok = expected == armed,
        )
    }

    /**
     * Records the fire of the current occurrence. Returns `false` (and records nothing) when the
     * occurrence was already fired, the reminder is cancelled, or its item is deleted — callers
     * should then not show a notification.
     */
    suspend fun onFired(reminderId: String, firedAtMs: Long = clockNowMs()): Boolean = lock.withLock {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull()
        if (rem != null) {
            val lastFired = rem.last_fired
            val alreadyFired = lastFired != null && rem.fire_at > 0L && lastFired >= rem.fire_at
            if (rem.cancelled != 0L || isItemInactive(reminderId) || alreadyFired) {
                if (rem.cancelled != 0L || isItemInactive(reminderId)) disarmLocked(reminderId)
                return@withLock false
            }
            // Delivery for an earlier occurrence (a recurring series already advanced by a
            // concurrent fire) or a stale alarm after a reschedule: keep the correct alarm.
            if (rem.fire_at > 0L && firedAtMs + EARLY_FIRE_TOLERANCE_MS < rem.fire_at) {
                if (rem.device_affinity == deviceAffinity) armLocked(reminderId, rem.fire_at, alarmClock = true)
                return@withLock false
            }
        }
        val scheduledAnchor = rem?.fire_at ?: firedAtMs
        eventStore.append(
            commands = listOf(Command.RecordReminderFired(Id(reminderId), firedAtMs)),
            actor = Actor.SYSTEM,
        )
        queries.deleteLocalAlarmById(reminderId)
        armedFireAt.remove(reminderId)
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
                    armLocked(reminderId, nextMs, alarmClock = true)
                }
            }
        }
        true
    }

    /**
     * Notification "Done": cancels the reminder AND (Slice 5a) marks its linked task done via an undoable
     * `item.updated status open→done`, in the same append transaction. Only for one-shot reminders on an open,
     * non-deleted task: a recurring reminder's Done cancels the series as before but does not complete the task.
     */
    suspend fun markDone(reminderId: String): Unit = lock.withLock {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return@withLock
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
        disarmLocked(reminderId)
    }

    /**
     * Snoozes by creating a **separate one-shot reminder** at `nowMs + 10m` so any
     * recurring series remains anchored to its scheduled `fire_at`.
     * Returns the new one-shot reminder ID.
     */
    suspend fun snooze10m(reminderId: String, nowMs: Long = clockNowMs()): String = lock.withLock {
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
            armLocked(snoozeId.value, fireAt, alarmClock = true)
        }
        snoozeId.value
    }

    suspend fun reschedule(reminderId: String, newFireAtMs: Long): Unit = lock.withLock {
        val rem = queries.selectReminderById(reminderId).executeAsOneOrNull() ?: return@withLock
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
            armLocked(reminderId, newFireAtMs, alarmClock = true)
        }
    }

    companion object {
        const val WARN_EXACT_ALARM_FALLBACK = "exact_alarm_fallback"

        /** Reminders due less than this long ago are fired normally on rearm, never labelled "missed". */
        const val MISSED_GRACE_MS: Long = 2L * 60L * 1000L

        /** A fire more than this far before the reminder's current `fire_at` is stale and ignored. */
        const val EARLY_FIRE_TOLERANCE_MS: Long = 60L * 1000L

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
