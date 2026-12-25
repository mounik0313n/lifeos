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
) {
    private val _state = MutableStateFlow(HealthUiState())
    val state: StateFlow<HealthUiState> = _state.asStateFlow()
    private val lock = Mutex()
    private var service: HealthService? = null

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
            HealthAction.Undo -> svc.undo(_state.value.undo).copy(eventIds = emptyList())
            HealthAction.DismissMessage -> {
                _state.update { it.copy(message = null) }
                null
            }
            HealthAction.Refresh -> null
        }
        if (out != null) _state.update { it.copy(message = out.message, undo = if (out.ok) out.eventIds else it.undo) }
        refreshNow(svc)
        runtime.refreshState() // Inbox / Now show the routine notes and follow-up tasks
    }

    fun refresh(): Job = handle(HealthAction.Refresh)

    private fun refreshNow(svc: HealthService) {
        _state.update { it.copy(view = svc.view(clockNowMs())) }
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
