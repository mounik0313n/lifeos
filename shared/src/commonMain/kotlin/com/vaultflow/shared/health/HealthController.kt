package com.vaultflow.shared.health

import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonElement
import com.vaultflow.shared.model.IstTime

data class HealthUiState(
    val view: HealthView? = null,
    val message: String? = null,
    /** Events of the last action (undone together, in reverse order). */
    val undo: List<Id> = emptyList(),
    val busy: Boolean = false,
    /** Life events of the last dashboard action (water / walk); Undo reverts these first. */
    val lifeUndo: List<String> = emptyList(),
)

/** UI intents of the health screen (Desk + phone share them). */
sealed interface HealthAction {
    data class QuickLog(val text: String) : HealthAction
    data class SaveProfile(val values: Map<String, JsonElement?>) : HealthAction
    data class AcceptTarget(val suggestion: TargetSuggestion) : HealthAction
    data class SetPlannerConsent(val on: Boolean) : HealthAction
    data class AddCondition(val key: String?, val label: String) : HealthAction
    data class AddAllergy(val label: String) : HealthAction
    data class Remove(val recordId: String) : HealthAction
    data class AddVisit(val label: String, val followUpInDays: Int?) : HealthAction
    data class SetRoutine(val key: String, val on: Boolean) : HealthAction
    data class CheckIn(val kind: String, val a: Int? = null, val b: Int? = null, val c: Int? = null, val journal: String = "") : HealthAction
    /** Dashboard one-taps (LifeService appends): +1 glass of water, a dose Taken / Skipped, a walk of [minutes]. */
    data object AddWater : HealthAction
    data class Dose(val medId: String, val slotAt: Long, val taken: Boolean) : HealthAction
    data class LogActivity(val type: String, val minutes: Int) : HealthAction
    /** Sleep card: "Fix times" / add a night by hand, "Not sleep", and the usage-access prompt (phone). */
    data class Sleep(val action: com.vaultflow.shared.sleep.SleepCardAction) : HealthAction
    data object Undo : HealthAction
    data object DismissMessage : HealthAction
    data object Refresh : HealthAction
}

/**
 * State holder for the health screen, built on the running [VaultFlowRuntime] (composition roots: Desk
 * `DeskApp`, phone `MainActivity`). Reminders it schedules are armed by the platform reconciler that runs
 * after every local append (`onRemindersChanged`), exactly like captured reminders.
 */
class HealthController(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String,
    /** Phone only: tracks sleep from screen-off time (usage access); null on Desk (nights arrive by sync). */
    private val sleepPlatform: com.vaultflow.shared.sleep.SleepPlatform? = null,
) {
    private val _state = MutableStateFlow(HealthUiState())
    val state: StateFlow<HealthUiState> = _state.asStateFlow()
    private val lock = Mutex()
    private var service: HealthService? = null
    private var life: com.vaultflow.shared.life.LifeService? = null

    /** Water / dose / activity writes from the health dashboard (same events as the Life screen). */
    private suspend fun life(): com.vaultflow.shared.life.LifeService = lock.withLock {
        life ?: runtime.awaitReady().let { com.vaultflow.shared.life.LifeService(it.database, it.eventStore, clockNowMs, deviceAffinity) }.also { life = it }
    }

    private suspend fun lifeAct(ok: String, undoable: Boolean, block: suspend (com.vaultflow.shared.life.LifeService) -> com.vaultflow.shared.life.LifeResult) {
        when (val r = block(life())) {
            is com.vaultflow.shared.life.LifeResult.Ok -> _state.update { it.copy(message = ok, lifeUndo = if (undoable) r.eventIds else emptyList(), undo = if (undoable) emptyList() else it.undo) }
            is com.vaultflow.shared.life.LifeResult.Rejected -> _state.update { it.copy(message = "Not saved: ${r.reason.replace('_', ' ')}") }
        }
    }

    suspend fun service(): HealthService = lock.withLock {
        service ?: runtime.awaitReady().let { HealthService(it.database, it.eventStore, clockNowMs, deviceAffinity) }.also { service = it }
    }

    fun handle(action: HealthAction): Job = scope.launch(Dispatchers.Default) {
        val svc = service()
        val out: HealthOutcome? = when (action) {
            is HealthAction.QuickLog -> svc.quickLog(action.text).let {
                if (it.error == HealthService.ERR_NOT_A_LOG) it.copy(message = "Try \"bp 130/85\", \"sugar 110 fasting\", \"weight 72.5\" or \"mood 4\".") else it
            }
            is HealthAction.SaveProfile -> svc.setProfile(action.values)
            is HealthAction.AcceptTarget -> svc.acceptTarget(action.suggestion)
            is HealthAction.SetPlannerConsent -> svc.setPlannerConsent(action.on)
            is HealthAction.AddCondition -> svc.addCondition(action.key, action.label)
            is HealthAction.AddAllergy -> svc.addAllergy(action.label)
            is HealthAction.Remove -> svc.removeRecord(action.recordId)
            is HealthAction.AddVisit -> {
                val now = clockNowMs()
                svc.addVisit(action.label, now, action.followUpInDays?.let { IstTime.toLocalDateTime(now).date.plus(DatePeriod(days = it)) })
            }
            is HealthAction.SetRoutine -> svc.setRoutine(action.key, action.on)
            is HealthAction.CheckIn -> svc.checkIn(action.kind, action.a, action.b, action.c, action.journal)
            HealthAction.AddWater -> { lifeAct("Logged 1 glass of water", true) { it.logFood(com.vaultflow.shared.life.FoodCaptureIntent.Water(1)) }; null }
            is HealthAction.Dose -> { lifeAct(if (action.taken) "Marked taken" else "Marked skipped", false) { it.recordDose(action.medId, action.slotAt, action.taken) }; null }
            is HealthAction.LogActivity -> { lifeAct("Logged ${action.minutes} min ${action.type}", true) { it.logWorkout(action.type, action.minutes) }; null }
            is HealthAction.Sleep -> sleepAct(action.action)
            HealthAction.Undo -> {
                val lu = _state.value.lifeUndo
                if (lu.isNotEmpty()) {
                    val r = life().undoAll(lu)
                    _state.update { it.copy(lifeUndo = emptyList(), message = if (r is com.vaultflow.shared.life.LifeResult.Ok) "Undone" else "Can't undo") }
                    null
                } else svc.undo(_state.value.undo).copy(eventIds = emptyList())
            }
            HealthAction.DismissMessage -> {
                _state.update { it.copy(message = null) }
                null
            }
            HealthAction.Refresh -> null
        }
        if (out != null) _state.update { it.copy(message = out.message, undo = if (out.ok) out.eventIds else it.undo, lifeUndo = if (out.ok && out.eventIds.isNotEmpty()) emptyList() else it.lifeUndo) }
        refreshNow(svc)
        runtime.refreshState() // Inbox / Now show the routine notes and follow-up tasks
    }

    fun refresh(): Job = handle(HealthAction.Refresh)

    private fun refreshNow(svc: HealthService) {
        val view = svc.view(clockNowMs())
        val p = sleepPlatform
        val sleep = view.sleep?.let { if (p == null) it else it.copy(tracksHere = true, needsUsageAccess = !p.hasUsageAccess()) }
        _state.update { it.copy(view = view.copy(sleep = sleep)) }
    }

    private suspend fun sleepAct(a: com.vaultflow.shared.sleep.SleepCardAction): HealthOutcome? {
        val ready = runtime.awaitReady()
        val sleep = com.vaultflow.shared.sleep.SleepService(ready.database, ready.eventStore, clockNowMs)
        val out = when (a) {
            is com.vaultflow.shared.sleep.SleepCardAction.Fix -> sleep.fixTimes(a.day, a.bedMs, a.wakeMs)
            is com.vaultflow.shared.sleep.SleepCardAction.Remove -> sleep.remove(a.day)
            com.vaultflow.shared.sleep.SleepCardAction.AllowUsageAccess -> { sleepPlatform?.requestUsageAccess(); return null }
        }
        return HealthOutcome(out.eventIds, out.message, error = out.error)
    }

    /**
     * Main capture bar hook: a quick-log text ("bp 130/85 vachindi") is logged as a vital instead of a task.
     * Returns null when the text is not a quick log (the caller captures it as usual).
     */
    suspend fun quickLogFromCapture(raw: String): HealthOutcome? = withContext(Dispatchers.Default) {
        if (HealthQuickLog.parse(raw) == HealthQuickLog.Result.NotALog) return@withContext null
        val svc = service()
        val out = svc.quickLog(raw)
        if (out.ok) _state.update { it.copy(undo = out.eventIds, message = out.message) }
        refreshNow(svc)
        out
    }
}
