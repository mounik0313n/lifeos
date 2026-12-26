package com.vaultflow.desk

import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.engines.CoroutineAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.ui.IstFormatter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Device affinity of this node: only reminders with `device_affinity = desk` are armed here. */
internal const val DESK_AFFINITY = "desk"

/** A tray notification. Text is shown locally only; it is never logged. */
internal data class DeskNotice(val title: String, val message: String, val kind: Kind) {
    enum class Kind { INFO, REMINDER, NUDGE, WARNING }
}

/** Unlimited queue so notices raised before the tray exists (missed reminders at start) are kept. */
/** A reminder that rang (or was reported missed) and has not been handled yet: the tray offers its actions. */
internal data class FiredReminder(val reminderId: String, val title: String, val atMs: Long)

internal class DeskNotices {
    val channel = Channel<DeskNotice>(Channel.UNLIMITED)
    fun post(n: DeskNotice) {
        channel.trySend(n)
    }
}

/**
 * Flow D on Desk (Slice 6): [ReminderEngine] with `deviceAffinity = desk` over a
 * [CoroutineAlarmScheduler]. Fire → `ReminderFired` event via the engine (+ recurrence re-arm) and
 * a tray notification. Start → `rearmAll()`, which also posts every reminder missed while Desk
 * was closed exactly once (the engine records `ReminderFired` for it).
 */
internal class DeskReminders(
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val notices: DeskNotices,
    private val maxSleepMs: Long = 30_000L,
) {
    private val engineDeferred = CompletableDeferred<ReminderEngine>()

    /** H2 Guardian: the in-process timers (DESK_SCHEDULER component compares them with the registry). */
    @Volatile var scheduler: CoroutineAlarmScheduler? = null
        private set

    @Volatile private var ready: DbState.Ready? = null
    @Volatile private var changed: () -> Unit = {}

    private val _fired = MutableStateFlow<FiredReminder?>(null)

    /** §7 Done · Snooze 10m · Reschedule on Desk: the last reminder that rang (tray menu actions act on it). */
    val fired: StateFlow<FiredReminder?> = _fired.asStateFlow()

    private fun handled(reminderId: String) {
        if (_fired.value?.reminderId == reminderId) _fired.value = null
        changed()
    }

    /** Done: one-shot → cancel + task done; a recurring/medication series records the dose and keeps going. */
    suspend fun done(reminderId: String) {
        engineDeferred.await().markDone(reminderId)
        handled(reminderId)
    }

    /** Snooze 10 min: a separate one-shot reminder (a series stays anchored). Returns the new reminder id. */
    suspend fun snooze(reminderId: String): String {
        val id = engineDeferred.await().snooze10m(reminderId, clockNowMs())
        handled(reminderId)
        return id
    }

    /** Reschedule: moves the reminder (and the open task's due) to [atMs], undoable together; null = refused. */
    suspend fun reschedule(reminderId: String, atMs: Long): String? {
        val id = engineDeferred.await().rescheduleWithItem(reminderId, atMs, clockNowMs())
        if (id != null) handled(reminderId)
        return id
    }

    /** The Reschedule sheet's quick choices (wake time from onboarding). */
    fun rescheduleOptions(nowMs: Long = clockNowMs()): List<com.vaultflow.shared.onboarding.RescheduleOptions.Option> {
        val profile = ready?.let { r -> runCatching { UserProfileReader(r.database).read() }.getOrNull() }
        return if (profile != null) {
            com.vaultflow.shared.onboarding.RescheduleOptions.quick(nowMs, profile)
        } else {
            com.vaultflow.shared.onboarding.RescheduleOptions.quick(nowMs)
        }
    }

    /** H2 Guardian restart rung (same path as app start). */
    suspend fun rearmAll() {
        engineDeferred.await().rearmAll(clockNowMs())
    }

    /** VaultFlowRuntime `onRemindersChanged` (audit #4): re-sync timers after undo / approval / sync / task done. */
    suspend fun reconcile() {
        engineDeferred.await().reconcile(clockNowMs())
    }

    /** VaultFlowRuntime callback: a capture scheduled a reminder (affinity already `desk`). */
    fun onScheduled(reminderId: String, fireAtMs: Long) {
        scope.launch { engineDeferred.await().armSingle(reminderId, fireAtMs, alarmClock = true) }
    }

    /** VaultFlowRuntime callback: an undone capture cancelled its reminder → drop the timer. */
    fun onCancelled(reminderId: String) {
        scope.launch { engineDeferred.await().disarm(reminderId) }
    }

    suspend fun start(ready: DbState.Ready, onChanged: () -> Unit): ReminderEngine {
        this.ready = ready
        this.changed = onChanged
        val q = ready.database.vaultFlowQueries
        fun titleOf(reminderId: String): String {
            val itemId = q.selectReminderById(reminderId).executeAsOneOrNull()?.item_id
            val med = itemId?.let { ready.database.lifeQueries.selectMedicationById(it).executeAsOneOrNull() } // Life areas
            if (med != null) return "Medication: ${med.name} ${med.dose}".trim() + if (med.with_food != 0L) " (with food)" else ""
            return itemId?.let { q.selectItemById(it).executeAsOneOrNull()?.title }?.ifBlank { null } ?: "Reminder"
        }
        // UI language for notice chrome (titles stay as the owner typed them).
        fun lang(): UiLang = runCatching { UiLang.fromCode(UserProfileReader(ready.database).read().language) }.getOrDefault(UiLang.EN)
        lateinit var engine: ReminderEngine
        val scheduler = CoroutineAlarmScheduler(
            scope = scope,
            clockNowMs = clockNowMs,
            onFire = { reminderId, _ ->
                // false = already fired / cancelled / item deleted: no notification for ghosts.
                if (engine.onFired(reminderId, clockNowMs())) {
                    val title = titleOf(reminderId)
                    _fired.value = FiredReminder(reminderId, title, clockNowMs())
                    notices.post(DeskNotice(S.REM_NOTICE.of(lang()), title, DeskNotice.Kind.REMINDER))
                }
                onChanged()
            },
            maxSleepMs = maxSleepMs,
        )
        this.scheduler = scheduler
        engine = ReminderEngine(
            database = ready.database,
            eventStore = ready.eventStore,
            scheduler = scheduler,
            deviceAffinity = DESK_AFFINITY,
            clockNowMs = clockNowMs,
            onMissedReminder = { reminderId, scheduledAtMs ->
                _fired.value = FiredReminder(reminderId, titleOf(reminderId), scheduledAtMs)
                notices.post(
                    DeskNotice(
                        S.REM_MISSED.of(lang()),
                        "${titleOf(reminderId)} (was due ${IstFormatter.formatShort(scheduledAtMs)})",
                        DeskNotice.Kind.REMINDER,
                    ),
                )
            },
        )
        engineDeferred.complete(engine)
        engine.rearmAll(clockNowMs())
        onChanged()
        return engine
    }
}
