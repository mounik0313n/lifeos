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
import kotlinx.coroutines.launch

/** Device affinity of this node: only reminders with `device_affinity = desk` are armed here. */
internal const val DESK_AFFINITY = "desk"

/** A tray notification. Text is shown locally only; it is never logged. */
internal data class DeskNotice(val title: String, val message: String, val kind: Kind) {
    enum class Kind { INFO, REMINDER, NUDGE, WARNING }
}

/** Unlimited queue so notices raised before the tray exists (missed reminders at start) are kept. */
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
                    notices.post(DeskNotice(S.REM_NOTICE.of(lang()), titleOf(reminderId), DeskNotice.Kind.REMINDER))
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
