package com.vaultflow.shared.store

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.ui.CardUiModel
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.ItemUiModel
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.WarningUiModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface DbState {
    data object Opening : DbState
    data class Ready(val database: VaultFlowDatabase, val eventStore: EventStore) : DbState
    data class Failed(val message: String) : DbState
}

data class PendingCapture(
    val captureId: Id,
    val itemId: Id,
    val raw: String,
    val title: String,
    val kind: String,
    val dueAt: Long?,
    val source: String,
    val caps: List<CapSource>,
    val capturedAtMs: Long,
    var cancelled: Boolean = false,
)

data class CaptureHandle(
    val captureId: Id,
    val itemId: Id,
    val createdEventId: Id? = null,
    val isQueued: Boolean = false,
)

/**
 * Owns the single encrypted DB connection (opened ONCE off the main thread on [ioDispatcher]),
 * the `EventStore`, and the non-blocking in-memory capture queue so capture never waits on DB open
 * or on any AI.
 */
class VaultFlowRuntime(
    private val nodeId: String,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockNowMs: () -> Long,
    private val openDatabase: suspend () -> VaultFlowDatabase,
    private val appLabel: String = "CORE",
    private val dateParser: DateParser = DateParser(),
    private val onItemEmitted: ((itemId: String, source: String) -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val readyDeferred = CompletableDeferred<DbState.Ready>()
    private val queueMutex = Mutex()
    private val pendingQueue = mutableListOf<PendingCapture>()
    private val persistedEventIdsByItem = mutableMapOf<String, Id>()
    private var started = false

    private val _dbState = MutableStateFlow<DbState>(DbState.Opening)
    val dbState: StateFlow<DbState> = _dbState.asStateFlow()

    private val _uiState = MutableStateFlow(VaultFlowUiState(appLabel = appLabel))
    val uiState: StateFlow<VaultFlowUiState> = _uiState.asStateFlow()

    private var captureHandler: CaptureHandler? = null

    fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                val db = openDatabase()
                val store = EventStore(
                    database = db,
                    node = nodeId,
                    clockNowMs = clockNowMs,
                    ioDispatcher = ioDispatcher,
                )
                captureHandler = CaptureHandler(store, dateParser, clockNowMs)
                val ready = DbState.Ready(db, store)
                _dbState.value = ready
                readyDeferred.complete(ready)
                flushPending()
                refreshState()
            } catch (t: Throwable) {
                _dbState.value = DbState.Failed(t.message ?: t::class.simpleName ?: "DB open failed")
                _uiState.update { it.copy(dbError = t.message ?: "DB open failed") }
            }
        }
    }

    suspend fun awaitReady(): DbState.Ready = readyDeferred.await()

    fun pendingCount(): Int = pendingQueue.count { !it.cancelled }

    fun snapshotItems(): List<ItemUiModel> = _uiState.value.inboxItems

    /**
     * Submits a capture immediately without waiting for DB open or any AI.
     * Assigns `itemId` at capture time so queued and persisted rows never duplicate.
     */
    suspend fun submitCapture(
        raw: String,
        source: String = "app",
        caps: List<CapSource> = listOf(CapSource.USER),
    ): CaptureHandle {
        val trimmed = raw.trim()
        val nowMs = clockNowMs()
        val captureId = Id.uuidv7(nowMs)
        val itemId = Id.uuidv7(nowMs)
        val (cleanTitle, parsed) = dateParser.parseAndStrip(trimmed, nowMs)
        val pending = PendingCapture(
            captureId = captureId,
            itemId = itemId,
            raw = trimmed,
            title = cleanTitle,
            kind = if (trimmed.lowercase().startsWith("note:")) "note" else "task",
            dueAt = parsed?.epochMs,
            source = source,
            caps = caps,
            capturedAtMs = nowMs,
        )

        val currentReady = _dbState.value as? DbState.Ready
        if (currentReady == null || captureHandler == null) {
            queueMutex.withLock {
                pendingQueue.add(pending)
            }
            refreshState()
            onItemEmitted?.invoke(itemId.value, source)
            return CaptureHandle(captureId = captureId, itemId = itemId, isQueued = true)
        }

        val result = checkNotNull(captureHandler).capture(
            raw = trimmed,
            source = source,
            captureId = captureId,
            itemId = itemId,
            caps = caps,
        )
        persistedEventIdsByItem[itemId.value] = result.createdEventId
        refreshState()
        onItemEmitted?.invoke(itemId.value, source)
        return CaptureHandle(
            captureId = captureId,
            itemId = itemId,
            createdEventId = result.createdEventId,
            isQueued = false,
        )
    }

    suspend fun flushPending() {
        val handler = captureHandler ?: return
        val toFlush = queueMutex.withLock {
            val active = pendingQueue.filter { !it.cancelled }
            pendingQueue.clear()
            active
        }
        for (p in toFlush) {
            val res = handler.capture(
                raw = p.raw,
                source = p.source,
                captureId = p.captureId,
                itemId = p.itemId,
                caps = p.caps,
            )
            persistedEventIdsByItem[p.itemId.value] = res.createdEventId
        }
        refreshState()
    }

    suspend fun undoCapture(handle: CaptureHandle): Boolean {
        val removedFromQueue = queueMutex.withLock {
            val match = pendingQueue.firstOrNull { it.itemId == handle.itemId && !it.cancelled }
            if (match != null) {
                match.cancelled = true
                pendingQueue.remove(match)
                true
            } else {
                false
            }
        }
        if (removedFromQueue) {
            refreshState()
            return true
        }

        val eventId = handle.createdEventId ?: persistedEventIdsByItem[handle.itemId.value] ?: return false
        val ready = _dbState.value as? DbState.Ready ?: return false
        ready.eventStore.append(
            commands = listOf(Command.Undo(eventId)),
            actor = Actor.USER,
        )
        refreshState()
        return true
    }

    fun dismissCard(cardId: String) {
        val ready = _dbState.value as? DbState.Ready ?: return
        ready.database.vaultFlowQueries.dismissCardLocal(cardId, clockNowMs())
        refreshState()
    }

    fun updateUi(transform: (VaultFlowUiState) -> VaultFlowUiState) {
        _uiState.update(transform)
    }

    fun refreshState() {
        val nowMs = clockNowMs()
        val ready = _dbState.value as? DbState.Ready
        val persistedItems = ready?.database?.vaultFlowQueries?.selectActiveItems()?.executeAsList().orEmpty()
            .map { row ->
                ItemUiModel(
                    id = row.id,
                    kind = row.kind,
                    title = row.title,
                    body = row.body,
                    dueAt = row.due_at,
                    updatedAt = row.updated_at,
                    caps = EventCodec.decodeCaps(row.caps),
                    isPending = false,
                )
            }
        val persistedIds = persistedItems.map { it.id }.toSet()
        val queuedItems = pendingQueue.filter { !it.cancelled && it.itemId.value !in persistedIds }
            .reversed()
            .map { p ->
                ItemUiModel(
                    id = p.itemId.value,
                    kind = p.kind,
                    title = p.title,
                    body = if (p.title != p.raw) p.raw else "",
                    dueAt = p.dueAt,
                    updatedAt = p.capturedAtMs,
                    caps = p.caps,
                    isPending = true,
                )
            }

        val allItems = queuedItems + persistedItems
        val nowItems = allItems.filter { item ->
            item.dueAt == null || IstFormatter.isSameLocalDay(item.dueAt, nowMs) || item.dueAt <= nowMs
        }

        val cards = ready?.database?.vaultFlowQueries?.selectActiveCards()?.executeAsList().orEmpty()
            .map { c ->
                CardUiModel(
                    id = c.id,
                    kind = c.kind,
                    ref = c.ref,
                    severity = c.severity,
                    createdAt = c.created_at,
                )
            }
        val warnings = ready?.database?.vaultFlowQueries?.selectActiveWarnings()?.executeAsList().orEmpty()
            .map { w ->
                WarningUiModel(
                    id = w.id,
                    kind = w.kind,
                    scope = w.scope,
                    severity = w.severity,
                    messageCode = w.message_code,
                    createdAt = w.created_at,
                )
            }

        _uiState.update { state ->
            state.copy(
                dbReady = ready != null,
                nowItems = nowItems,
                inboxItems = allItems,
                cards = cards,
                warnings = warnings,
            )
        }
    }
}
