package com.vaultflow.shared.store

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.brain.ApprovalOutcome
import com.vaultflow.shared.brain.ApprovalService
import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.UndoSagaResult
import com.vaultflow.shared.brain.UnconfiguredPlanner
import com.vaultflow.shared.brain.UnconfiguredReader
import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.Reader
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.sync.SyncSession
import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.ui.CardUiModel
import com.vaultflow.shared.ui.FixedEventUiModel
import com.vaultflow.shared.ui.NotTodayUiModel
import com.vaultflow.shared.ui.PlanBlockUiModel
import com.vaultflow.shared.ui.PlanMessages
import com.vaultflow.shared.ui.PlanUiState
import com.vaultflow.shared.ui.PlanUndoPrompt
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
import kotlinx.coroutines.withContext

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
    val hasExplicitTime: Boolean,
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
 * the `EventStore`, and the thread-safe capture queue.
 * - Single [stateMutex] guards ready check, enqueue, flush loop, `pendingQueue`,
 *   `persistedEventIdsByItem`, `inFlightCaptures`, and `cancelled` flags.
 * - Every DB read/write (`refreshState`, `dismissCard`, `capture`, `undo`) runs on [ioDispatcher].
 * - Undo during flush awaits the in-flight persist deferred and appends `Command.Undo`.
 */
class VaultFlowRuntime(
    private val nodeId: String,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockNowMs: () -> Long,
    private val openDatabase: suspend () -> VaultFlowDatabase,
    private val appLabel: String = "CORE",
    private val dateParser: DateParser = DateParser(),
    private val deviceAffinity: String = "phone",
    private val onReminderScheduled: ((reminderId: String, fireAtMs: Long) -> Unit)? = null,
    private val onItemEmitted: ((itemId: String, source: String) -> Unit)? = null,
    private val beforePersistHook: (suspend () -> Unit)? = null,
    /** Slice 8c: real planner/reader (+ Desk brain control). Null = no local model on this platform. */
    private val brain: BrainWiring? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val readyDeferred = CompletableDeferred<DbState.Ready>()
    private val stateMutex = Mutex()
    private val pendingQueue = mutableListOf<PendingCapture>()
    private val persistedEventIdsByItem = mutableMapOf<String, Id>()
    private val inFlightCaptures = mutableMapOf<String, CompletableDeferred<Id?>>()
    private var readyState: DbState.Ready? = null
    private var captureHandler: CaptureHandler? = null
    private var planInterpreter: PlanInterpreter? = null
    private var syncSession: SyncSession? = null
    private var dayPlanService: DayPlanService? = null
    private var started = false
    private var flushing = false

    private val _dbState = MutableStateFlow<DbState>(DbState.Opening)
    val dbState: StateFlow<DbState> = _dbState.asStateFlow()

    private val _uiState = MutableStateFlow(VaultFlowUiState(appLabel = appLabel))
    val uiState: StateFlow<VaultFlowUiState> = _uiState.asStateFlow()

    fun start() {
        startBrainStatusCollector()
        scope.launch {
            val shouldStart = stateMutex.withLock {
                if (started) false else {
                    started = true
                    true
                }
            }
            if (!shouldStart) return@launch
            try {
                val db = openDatabase()
                val store = EventStore(
                    database = db,
                    node = nodeId,
                    clockNowMs = clockNowMs,
                    ioDispatcher = ioDispatcher,
                )
                val handler = CaptureHandler(
                    eventStore = store,
                    dateParser = dateParser,
                    clockNowMs = clockNowMs,
                    deviceAffinity = deviceAffinity,
                )
                val interp = PlanInterpreter(
                    database = db,
                    eventStore = store,
                    clockNowMs = clockNowMs,
                    deviceAffinity = deviceAffinity,
                )
                val sync = SyncSession(
                    localNode = nodeId,
                    database = db,
                    eventStore = store,
                    clockNowMs = clockNowMs,
                )
                val profile = DayProfile()
                val dayPlan = DayPlanService(
                    database = db,
                    eventStore = store,
                    clockNowMs = clockNowMs,
                    profile = profile,
                    planner = DayPlanner(profile),
                )
                val approvals = ApprovalService(db, store, clockNowMs, deviceAffinity)
                val askModel = AskReadModel(db, approvals)
                val r = DbState.Ready(db, store)
                stateMutex.withLock {
                    readyState = r
                    captureHandler = handler
                    planInterpreter = interp
                    syncSession = sync
                    dayPlanService = dayPlan
                    approvalService = approvals
                    askReadModel = askModel
                }
                _dbState.value = r
                readyDeferred.complete(r)
            } catch (t: Throwable) {
                _dbState.value = DbState.Failed(t.message ?: t::class.simpleName ?: "DB open failed")
                _uiState.update { it.copy(dbError = t.message ?: "DB open failed") }
                return@launch
            }
            // Flush outside DB-open try/catch so a transient capture error never marks the DB Failed.
            runCatching { flushPending() }
            runCatching { expireStaleApprovals() }
            refreshStateAwait()
        }
    }

    suspend fun awaitReady(): DbState.Ready = readyDeferred.await()

    suspend fun pendingCount(): Int = stateMutex.withLock { pendingQueue.count { !it.cancelled } }

    fun snapshotItems(): List<ItemUiModel> = _uiState.value.inboxItems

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
            hasExplicitTime = parsed?.hasExplicitTime ?: false,
            source = source,
            caps = caps,
            capturedAtMs = nowMs,
        )

        val handlerOrNull: CaptureHandler? = stateMutex.withLock {
            val h = captureHandler
            if (h == null || flushing || pendingQueue.isNotEmpty()) {
                pendingQueue.add(pending)
                null
            } else {
                h
            }
        }

        if (handlerOrNull == null) {
            refreshStateAwait()
            onItemEmitted?.invoke(itemId.value, source)
            // If DB became ready right before enqueue, kick off flush loop cleanly.
            val canFlush = stateMutex.withLock { captureHandler != null && !flushing }
            if (canFlush) {
                scope.launch { flushPending() }
            }
            return CaptureHandle(captureId = captureId, itemId = itemId, isQueued = true)
        }

        val deferred = CompletableDeferred<Id?>()
        stateMutex.withLock { inFlightCaptures[itemId.value] = deferred }
        return try {
            beforePersistHook?.invoke()
            val result = handlerOrNull.capture(
                raw = trimmed,
                source = source,
                captureId = captureId,
                itemId = itemId,
                caps = caps,
            )
            stateMutex.withLock {
                persistedEventIdsByItem[itemId.value] = result.createdEventId
                inFlightCaptures.remove(itemId.value)
            }
            deferred.complete(result.createdEventId)
            if (result.scheduledReminderId != null && result.scheduledFireAt != null) {
                onReminderScheduled?.invoke(result.scheduledReminderId.value, result.scheduledFireAt)
            }
            refreshStateAwait()
            onItemEmitted?.invoke(itemId.value, source)
            CaptureHandle(
                captureId = captureId,
                itemId = itemId,
                createdEventId = result.createdEventId,
                isQueued = false,
            )
        } catch (t: Throwable) {
            stateMutex.withLock { inFlightCaptures.remove(itemId.value) }
            deferred.complete(null)
            throw t
        }
    }

    suspend fun flushPending() = withContext(ioDispatcher) {
        val shouldEnter = stateMutex.withLock {
            if (captureHandler == null || flushing) false else {
                flushing = true
                true
            }
        }
        if (!shouldEnter) return@withContext

        try {
            while (true) {
                val next: Pair<PendingCapture, CompletableDeferred<Id?>>? = stateMutex.withLock {
                    while (pendingQueue.isNotEmpty() && pendingQueue.first().cancelled) {
                        pendingQueue.removeAt(0)
                    }
                    if (pendingQueue.isEmpty()) {
                        // Clear flushing atomically with the empty-queue check so no enqueue can race.
                        flushing = false
                        null
                    } else {
                        val p = pendingQueue.removeAt(0)
                        val d = CompletableDeferred<Id?>()
                        inFlightCaptures[p.itemId.value] = d
                        p to d
                    }
                }
                if (next == null) break
                val (p, deferred) = next
                val handler = stateMutex.withLock { captureHandler } ?: run {
                    stateMutex.withLock {
                        if (!p.cancelled) pendingQueue.add(0, p)
                        inFlightCaptures.remove(p.itemId.value)
                    }
                    deferred.complete(null)
                    break
                }
                try {
                    beforePersistHook?.invoke()
                    val res = handler.capture(
                        raw = p.raw,
                        source = p.source,
                        captureId = p.captureId,
                        itemId = p.itemId,
                        caps = p.caps,
                    )
                    stateMutex.withLock {
                        persistedEventIdsByItem[p.itemId.value] = res.createdEventId
                        inFlightCaptures.remove(p.itemId.value)
                    }
                    deferred.complete(res.createdEventId)
                    if (res.scheduledReminderId != null && res.scheduledFireAt != null) {
                        onReminderScheduled?.invoke(res.scheduledReminderId.value, res.scheduledFireAt)
                    }
                } catch (t: Throwable) {
                    // Re-queue on transient failure so captures are never silently dropped.
                    stateMutex.withLock {
                        if (!p.cancelled) pendingQueue.add(0, p)
                        inFlightCaptures.remove(p.itemId.value)
                    }
                    deferred.complete(null)
                    throw t
                }
            }
        } finally {
            stateMutex.withLock {
                if (flushing) flushing = false
            }
        }
        refreshStateAwait()
    }

    suspend fun undoCapture(handle: CaptureHandle): Boolean = withContext(ioDispatcher) {
        val queuedRemoved: Boolean
        val inFlightDeferred: CompletableDeferred<Id?>?
        val knownEventId: Id?

        stateMutex.withLock {
            val match = pendingQueue.firstOrNull { it.itemId == handle.itemId && !it.cancelled }
            if (match != null) {
                match.cancelled = true
                pendingQueue.remove(match)
                queuedRemoved = true
                inFlightDeferred = null
                knownEventId = null
            } else {
                queuedRemoved = false
                inFlightDeferred = inFlightCaptures[handle.itemId.value]
                knownEventId = handle.createdEventId ?: persistedEventIdsByItem[handle.itemId.value]
            }
        }

        if (queuedRemoved) {
            refreshStateAwait()
            return@withContext true
        }

        val eventId = knownEventId ?: inFlightDeferred?.await() ?: return@withContext false
        val ready = stateMutex.withLock { readyState } ?: return@withContext false
        ready.eventStore.append(
            commands = listOf(Command.Undo(eventId)),
            actor = Actor.USER,
        )
        refreshStateAwait()
        true
    }

    suspend fun runAgentRequest(
        request: String,
        planner: Planner,
        reader: Reader,
        skill: String = SkillRegistry.GENERAL,
    ): AgentRunResult {
        awaitReady()
        val interp = stateMutex.withLock { checkNotNull(planInterpreter) }
        val result = interp.run(request, planner, reader, skill = skill)
        refreshStateAwait()
        return result
    }

    suspend fun getSyncSession(): SyncSession {
        awaitReady()
        return stateMutex.withLock { checkNotNull(syncSession) }
    }

    // ---- Plan tab (Slice 5b, Flow E) ----

    private suspend fun planService(): DayPlanService {
        awaitReady()
        return stateMutex.withLock { checkNotNull(dayPlanService) }
    }

    /** Plans today once if there is no plan yet (first open of the day). */
    suspend fun ensureTodayPlanned(): PlanOutcome = withContext(ioDispatcher) {
        val out = planService().ensurePlanned()
        refreshStateAwait()
        out
    }

    suspend fun replanToday(trigger: String = DayPlanService.TRIGGER_MANUAL): PlanOutcome = withContext(ioDispatcher) {
        val out = planService().planToday(trigger)
        refreshStateAwait()
        out
    }

    suspend fun setPlanBlockLocked(blockId: String, locked: Boolean): PlanEditResult =
        planEdit(if (locked) "Locked block" else "Unlocked block") { it.setLocked(blockId, locked) }

    suspend fun movePlanBlock(blockId: String, newStartMs: Long): PlanEditResult =
        planEdit("Moved block") { it.moveBlock(blockId, newStartMs) }

    /** [startMinute]/[endMinute] are IST minutes of today. */
    suspend fun addFixedEvent(title: String, startMinute: Int, endMinute: Int): PlanEditResult =
        planEdit("Added ${title.trim().take(24)}") { svc ->
            val day = svc.today()
            svc.addFixedEvent(title, svc.atMinute(day, startMinute), svc.atMinute(day, endMinute))
        }

    suspend fun deleteFixedEvent(fixedEventId: String): PlanEditResult =
        planEdit("Removed fixed event") { it.deleteFixedEvent(fixedEventId) }

    suspend fun logEnergy(value: Int): PlanEditResult = withContext(ioDispatcher) {
        val out = planService().logEnergy(value)
        if (out is PlanEditResult.Rejected) showPlanMessage(out.reason)
        refreshStateAwait()
        out
    }

    suspend fun undoPlanChange(eventId: Id): PlanEditResult = withContext(ioDispatcher) {
        val out = planService().undo(eventId)
        _uiState.update { it.copy(plan = it.plan.copy(undo = null)) }
        if (out is PlanEditResult.Rejected) showPlanMessage(out.reason)
        refreshStateAwait()
        out
    }

    fun showPlanMessage(code: String?) {
        _uiState.update { it.copy(plan = it.plan.copy(message = code?.let(PlanMessages::describe))) }
    }

    private suspend fun planEdit(
        undoLabel: String,
        action: suspend (DayPlanService) -> PlanEditResult,
    ): PlanEditResult = withContext(ioDispatcher) {
        val out = action(planService())
        when (out) {
            is PlanEditResult.Applied -> _uiState.update {
                it.copy(plan = it.plan.copy(message = null, undo = PlanUndoPrompt(out.eventId, undoLabel)))
            }
            is PlanEditResult.Rejected -> showPlanMessage(out.reason)
        }
        refreshStateAwait()
        out
    }

    // ---- Slice 8c brain ----

    private var approvalService: ApprovalService? = null
    private var askReadModel: AskReadModel? = null
    private val brainMutex = Mutex()
    private var brainCollectorStarted = false

    private fun startBrainStatusCollector() {
        val control = brain?.control ?: return
        if (brainCollectorStarted) return
        brainCollectorStarted = true
        scope.launch {
            control.status.collect { s -> _uiState.update { it.copy(ask = it.ask.copy(brain = s)) } }
        }
    }

    /**
     * STABLE ENTRY POINT for Flow B (Ask tab, Desk hotkey bar `/ask`): runs [request] through the
     * composition root's real planner/reader (`LlmPlanner` on Desk) → Interpreter → Gates →
     * EventStore, updates `uiState.ask.last`, arms any auto-committed reminders, and returns the
     * run. Never throws for brain problems: when no local model is configured or reachable the
     * result has `outcome = planner_unavailable` ([AgentRunResult.plannerUnavailable]) and
     * `uiState.ask.message` says "Local model not running". Requests are serialized (one LLM slot).
     */
    suspend fun runAgentRequest(request: String): AgentRunResult = brainMutex.withLock {
        val planner = brain?.planner ?: UnconfiguredPlanner()
        val reader = brain?.reader ?: UnconfiguredReader()
        _uiState.update { it.copy(ask = it.ask.copy(running = true, message = null)) }
        try {
            val result = runAgentRequest(request.trim(), planner, reader, SkillRegistry.ASSISTANT)
            for ((id, at) in result.scheduledReminders) onReminderScheduled?.invoke(id, at)
            val model = stateMutex.withLock { askReadModel }
            val ui = withContext(ioDispatcher) { model?.result(result, model.planJsonOf(result.runId.value)) }
            _uiState.update { it.copy(ask = it.ask.copy(last = ui, message = AskMessages.forFailure(result.failure))) }
            result
        } finally {
            _uiState.update { it.copy(ask = it.ask.copy(running = false)) }
        }
    }

    private suspend fun approvals(): ApprovalService {
        awaitReady()
        return stateMutex.withLock { checkNotNull(approvalService) }
    }

    suspend fun approveAction(actionId: String): ApprovalOutcome = approval { it.approve(actionId) }

    /** Approves all pending actions of one run as a single saga. */
    suspend fun approveRun(runId: String): ApprovalOutcome = approval { it.approveRun(runId) }

    suspend fun editAndApproveAction(actionId: String, edits: Map<String, String>): ApprovalOutcome =
        approval { it.editAndApprove(actionId, edits) }

    suspend fun rejectAction(actionId: String): ApprovalOutcome = approval { it.reject(actionId) }

    /** Undoes an auto-committed run (`sagaId = runId`) or an approval saga. */
    suspend fun undoSaga(sagaId: String): UndoSagaResult = withContext(ioDispatcher) {
        val out = approvals().undoSaga(sagaId)
        val msg = if (out.conflicts + out.refused == 0) {
            "Undone ${out.undone} change(s)."
        } else {
            "Undone ${out.undone}; ${out.conflicts} conflict(s), ${out.refused} not undoable."
        }
        _uiState.update { s ->
            s.copy(
                ask = s.ask.copy(
                    message = msg,
                    last = s.ask.last?.let { if (it.runId == sagaId) it.copy(canUndo = false) else it },
                    lastApprovalSagaId = s.ask.lastApprovalSagaId?.takeIf { it != sagaId },
                ),
            )
        }
        refreshStateAwait()
        out
    }

    suspend fun brainStart() = brainControl { it.start() }

    suspend fun brainStop() = brainControl { it.stop() }

    suspend fun brainRefresh() = brainControl { it.refresh() }

    private suspend fun brainControl(action: suspend (BrainControl) -> BrainStatus) {
        val control = brain?.control ?: run {
            _uiState.update { it.copy(ask = it.ask.copy(message = AskMessages.MODEL_NOT_RUNNING)) }
            return
        }
        val s = withContext(ioDispatcher) { action(control) }
        _uiState.update { it.copy(ask = it.ask.copy(brain = s)) }
    }

    private suspend fun approval(action: suspend (ApprovalService) -> ApprovalOutcome): ApprovalOutcome =
        withContext(ioDispatcher) {
            expireStaleApprovals()
            val out = action(approvals())
            val (msg, saga) = when (out) {
                is ApprovalOutcome.Committed -> {
                    for ((id, at) in out.reminders) onReminderScheduled?.invoke(id, at)
                    (if (out.eventIds.isEmpty()) "Rejected." else "Applied ${out.eventIds.size} change(s).") to
                        out.sagaId.takeIf { out.eventIds.isNotEmpty() }
                }
                is ApprovalOutcome.Failed -> "Approval failed (${out.code}); rolled back ${out.compensated} change(s)." to null
                is ApprovalOutcome.Refused -> "Not applied: ${out.code}." to null
            }
            _uiState.update {
                it.copy(
                    ask = it.ask.copy(
                        message = msg,
                        lastApprovalSagaId = saga ?: it.ask.lastApprovalSagaId,
                        editingActionId = null,
                        editDraft = emptyMap(),
                    ),
                )
            }
            refreshStateAwait()
            out
        }

    // ---- end Slice 8c brain ----

    suspend fun expireStaleApprovals(): Int {
        awaitReady()
        val interp = stateMutex.withLock { checkNotNull(planInterpreter) }
        return interp.expireStaleActions()
    }

    fun dismissCard(cardId: String) {
        scope.launch {
            val ready = stateMutex.withLock { readyState } ?: return@launch
            ready.database.vaultFlowQueries.dismissCardLocal(cardId, clockNowMs())
            refreshStateAwait()
        }
    }

    fun updateUi(transform: (VaultFlowUiState) -> VaultFlowUiState) {
        _uiState.update(transform)
    }

    fun refreshState() {
        scope.launch { refreshStateAwait() }
    }

    suspend fun refreshStateAwait() = withContext(ioDispatcher) {
        val nowMs = clockNowMs()
        val (ready, pendingCopy) = stateMutex.withLock {
            readyState to pendingQueue.filter { !it.cancelled }.toList()
        }
        val persistedItemsRaw = ready?.database?.vaultFlowQueries?.selectActiveItems()?.executeAsList().orEmpty()
        val itemsWithReminders = ready?.database?.vaultFlowQueries?.selectActiveReminders()?.executeAsList().orEmpty()
            .mapNotNull { it.item_id }
            .toSet()

        val persistedItems = persistedItemsRaw.map { row ->
            ItemUiModel(
                id = row.id,
                kind = row.kind,
                title = row.title,
                body = row.body,
                dueAt = row.due_at,
                updatedAt = row.updated_at,
                caps = EventCodec.decodeCaps(row.caps),
                isPending = false,
                hasReminder = row.id in itemsWithReminders,
            )
        }
        val persistedIds = persistedItems.map { it.id }.toSet()
        val queuedItems = pendingCopy
            .filter { it.itemId.value !in persistedIds }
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
                    hasReminder = p.hasExplicitTime && p.dueAt != null && p.dueAt > p.capturedAtMs,
                )
            }

        val allItems = queuedItems + persistedItems
        val nowItems = allItems.filter { item ->
            item.dueAt == null || IstFormatter.isSameLocalDay(item.dueAt, nowMs) || item.dueAt <= nowMs
        }
        val cards = ready?.database?.vaultFlowQueries?.selectActiveCards()?.executeAsList().orEmpty()
            .map { c -> CardUiModel(c.id, c.kind, c.ref, c.severity, c.created_at) }
        val warnings = ready?.database?.vaultFlowQueries?.selectActiveWarnings()?.executeAsList().orEmpty()
            .map { w -> WarningUiModel(w.id, w.kind, w.scope, w.severity, w.message_code, w.created_at) }

        val planView = stateMutex.withLock { dayPlanService }?.view(nowMs)
        val askModel = stateMutex.withLock { askReadModel }
        val askApprovals = askModel?.approvalCards(nowMs)
        val askHistory = askModel?.history()

        _uiState.update { state ->
            state.copy(
                dbReady = ready != null,
                nowItems = nowItems,
                inboxItems = allItems,
                cards = cards,
                warnings = warnings,
                plan = if (planView == null) state.plan else state.plan.copy(
                    day = planView.day,
                    dayStartMs = planView.dayStartMs,
                    dayEndMs = planView.dayEndMs,
                    blocks = planView.blocks.map {
                        PlanBlockUiModel(it.id, it.itemId, it.title, it.startAtMs, it.endAtMs, it.locked)
                    },
                    fixedEvents = planView.fixedEvents.map { FixedEventUiModel(it.id, it.title, it.startAtMs, it.endAtMs) },
                    notToday = planView.notToday.map { NotTodayUiModel(it.itemId, it.title, it.reason) },
                    latestEnergy = planView.latestEnergy,
                    hasPlan = planView.hasPlan,
                ),
                ask = state.ask.copy(
                    approvals = askApprovals ?: state.ask.approvals,
                    history = askHistory ?: state.ask.history,
                ),
            )
        }
    }
}
