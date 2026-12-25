package com.vaultflow.shared.money

import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the Money screen draws. [summary] null = still loading. */
data class MoneyUiState(
    val summary: MoneySummary? = null,
    /** Event ids of the last change (category / budget / consent), for the one-tap Undo. */
    val undo: List<Id> = emptyList(),
    val undoLabel: String? = null,
    val message: String? = null,
)

/**
 * Money screen use-case layer (Desk + phone, shared). Opens [MoneyService] on the runtime's database once it
 * is ready; every change is an Undoable event through [EventStore.append] (never a direct table write).
 */
class MoneyController(
    private val runtime: VaultFlowRuntime,
    private val clockNowMs: () -> Long,
    private val serviceFactory: (VaultFlowDatabase, EventStore) -> MoneyService = { db, store -> MoneyService(db, store) },
) {
    private val ready = CompletableDeferred<MoneyService>()
    private val mutex = Mutex()
    private val _state = MutableStateFlow(MoneyUiState())
    val state: StateFlow<MoneyUiState> = _state.asStateFlow()

    private suspend fun service(): MoneyService {
        if (!ready.isCompleted) {
            val r = runtime.awaitReady()
            ready.complete(serviceFactory(r.database, r.eventStore))
        }
        return ready.await()
    }

    suspend fun refresh() = mutex.withLock {
        val s = service().summary(clockNowMs())
        _state.update { it.copy(summary = s) }
    }

    suspend fun categorize(entryId: String, category: String, applyToPayee: Boolean) {
        val ids = service().categorize(entryId, category, applyToPayee)
        after(ids, if (applyToPayee) "Category set to $category for this payee" else "Category set to $category")
    }

    suspend fun setBudget(category: String, text: String) {
        val trimmed = text.trim()
        val paise = if (trimmed.isEmpty()) null else IndianRupee.parseToPaise(trimmed)
        if (trimmed.isNotEmpty() && paise == null) {
            _state.update { it.copy(message = "Enter an amount like 5000 or ₹5,000") }
            return
        }
        val ids = service().setBudget(category, paise)
        after(ids, if (paise == null) "$category budget removed" else "$category budget set to ${IndianRupee.formatWhole(paise)} a month")
    }

    suspend fun setPlannerConsent(granted: Boolean) {
        val ids = service().setPlannerConsent(granted)
        after(ids, if (granted) "Assistant can see money totals" else "Assistant can no longer see money")
    }

    suspend fun undoLast() {
        val ids = _state.value.undo
        if (ids.isEmpty()) return
        val ok = service().undo(ids)
        _state.update { it.copy(undo = emptyList(), undoLabel = null, message = if (ok) "Undone" else "Could not undo: it changed since") }
        refresh()
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    private suspend fun after(ids: List<Id>, label: String) {
        _state.update { if (ids.isEmpty()) it.copy(message = "Nothing changed") else it.copy(undo = ids, undoLabel = label, message = null) }
        refresh()
    }
}
