package com.vaultflow.shared.engines

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * [PlatformAlarmScheduler] for Desk (Flow D on the laptop, Slice 6): one coroutine timer per
 * reminder, no OS alarm service.
 * - Timers wake at most every [maxSleepMs] and compare against the WALL clock, so laptop
 *   sleep/hibernate or a clock change fires late-but-once instead of never.
 * - All arm/cancel/fire bookkeeping runs on one actor coroutine (commands through an unlimited
 *   [Channel], processed in order), so no locks are needed and re-arming the same id from inside
 *   [onFire] never cancels the in-flight fire handler.
 * - "Exact" and "inexact" are the same here: a desktop process has no Doze; it can only fire while
 *   it is running. Reminders that came due while Desk was closed are handled by
 *   [ReminderEngine.rearmAll] (missed-reminder path) on the next start.
 */
class CoroutineAlarmScheduler(
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val onFire: suspend (reminderId: String, fireAtMs: Long) -> Unit,
    private val maxSleepMs: Long = 30_000L,
) : PlatformAlarmScheduler {
    private sealed interface Op {
        data class Arm(val id: String, val fireAtMs: Long) : Op
        data class Cancel(val id: String) : Op
        data class Fired(val id: String, val job: Job) : Op
    }

    private val ops = Channel<Op>(Channel.UNLIMITED)
    private val jobs = mutableMapOf<String, Pair<Long, Job>>()
    private val _armed = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** reminderId → fireAtMs currently armed (observable for UI/tests). */
    val armed: StateFlow<Map<String, Long>> = _armed.asStateFlow()

    init {
        scope.launch {
            for (op in ops) {
                when (op) {
                    is Op.Arm -> {
                        jobs.remove(op.id)?.second?.cancel()
                        jobs[op.id] = op.fireAtMs to startTimer(op.id, op.fireAtMs)
                    }
                    is Op.Cancel -> jobs.remove(op.id)?.second?.cancel()
                    is Op.Fired -> {
                        val current = jobs[op.id]
                        if (current != null && current.second === op.job) {
                            jobs.remove(op.id)
                            val fireAt = current.first
                            scope.launch { onFire(op.id, fireAt) }
                        }
                    }
                }
                _armed.value = jobs.mapValues { it.value.first }
            }
        }
    }

    private fun startTimer(id: String, fireAtMs: Long): Job = scope.launch {
        while (true) {
            val remaining = fireAtMs - clockNowMs()
            if (remaining <= 0) break
            delay(minOf(remaining, maxSleepMs))
        }
        ops.trySend(Op.Fired(id, coroutineContext.job))
    }

    override fun canScheduleExactAlarms(): Boolean = true

    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) {
        ops.trySend(Op.Arm(reminderId, fireAtMs))
    }

    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        ops.trySend(Op.Arm(reminderId, fireAtMs))
    }

    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        ops.trySend(Op.Arm(reminderId, fireAtMs))
    }

    override fun cancelAlarm(reminderId: String, requestCode: Int) {
        ops.trySend(Op.Cancel(reminderId))
    }
}
