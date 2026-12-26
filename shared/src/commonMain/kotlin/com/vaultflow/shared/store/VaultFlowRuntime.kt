package com.vaultflow.shared.store

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.guide.GuideAskRouter
import com.vaultflow.shared.guide.GuidePorts
import com.vaultflow.shared.guide.GuideRoutine
import com.vaultflow.shared.guide.GuideService
import com.vaultflow.shared.guide.RoutineRun
import com.vaultflow.shared.guide.StuckPlan
import com.vaultflow.shared.guide.WorkLifeScoreSource
import com.vaultflow.shared.guide.uiState
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.brain.embed.EmbedderState
import com.vaultflow.shared.brain.embed.Embedder
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.brain.reflex.ReflexClassifier
import com.vaultflow.shared.brain.reflex.ReflexFeatures
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexTrainReport
import com.vaultflow.shared.brain.reflex.ReflexTrainer
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.retrieval.EmbeddingIndexer
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.IndexReport
import com.vaultflow.shared.retrieval.MatchReason
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.retrieval.RetrievalHit
import com.vaultflow.shared.retrieval.RetrievalResult
import com.vaultflow.shared.retrieval.SemanticState
import com.vaultflow.shared.retrieval.VectorIndex
import com.vaultflow.shared.ui.ClarifyUiModel
import com.vaultflow.shared.ui.VaultMessages
import com.vaultflow.shared.ui.VaultResultUiModel
import com.vaultflow.shared.guardian.GuardianCorePorts
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.ui.DeadLetterUi
import com.vaultflow.shared.ui.GuardianUiState
import com.vaultflow.shared.ui.QuarantineUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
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
import com.vaultflow.shared.sync.SyncNowReport
import com.vaultflow.shared.sync.SyncSession
import com.vaultflow.shared.sync.SyncTrigger
import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.STATUS_ARCHIVED
import com.vaultflow.shared.ui.DateInput
import com.vaultflow.shared.ui.GoalUiModel
import com.vaultflow.shared.ui.GoalsMessages
import com.vaultflow.shared.ui.GoalsUiState
import com.vaultflow.shared.ui.HabitUiModel
import com.vaultflow.shared.ui.ProjectUiModel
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
import com.vaultflow.shared.ui.ItemUiModel
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.WarningUiModel
import com.vaultflow.shared.brain.selfupdate.BrainComponent
import com.vaultflow.shared.brain.selfupdate.BrainVersion
import com.vaultflow.shared.brain.selfupdate.FewShotArtifact
import com.vaultflow.shared.brain.selfupdate.PromptArtifact
import com.vaultflow.shared.brain.selfupdate.VersionStage
import com.vaultflow.shared.brain.selfupdate.EvalReport
import com.vaultflow.shared.brain.selfupdate.EvalRunner
import com.vaultflow.shared.brain.selfupdate.ProposeResult
import com.vaultflow.shared.brain.selfupdate.SelfUpdateConfig
import com.vaultflow.shared.brain.selfupdate.SelfUpdateService
import com.vaultflow.shared.brain.selfupdate.SelfUpdateWiring
import com.vaultflow.shared.ui.BrainUpdatesReadModel
import com.vaultflow.shared.ui.BrainUpdatesUiState
import com.vaultflow.shared.ui.StageHistoryUi
import com.vaultflow.shared.brain.ExternalActions
import com.vaultflow.shared.brain.NoExternalActions
import com.vaultflow.shared.ui.AskQuestionUi
import com.vaultflow.shared.ui.PlanDraftBlockUi
import com.vaultflow.shared.ui.PlanDraftUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
// Slice 9b
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MEMORY_TARGET_FACT
import com.vaultflow.shared.memory.MemoryService
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.BackupInfo
import com.vaultflow.shared.night.DrillReport
import com.vaultflow.shared.night.GoodnightResult
import com.vaultflow.shared.night.MorningPackBuilder
import com.vaultflow.shared.night.NightMindRunner
import com.vaultflow.shared.night.NightWindow
import com.vaultflow.shared.night.NightEmbedResult
import com.vaultflow.shared.night.NightEmbedder
import com.vaultflow.shared.night.NightReflexTrainer
import com.vaultflow.shared.night.NightWiring
import com.vaultflow.shared.night.NightGatesResult
import com.vaultflow.shared.night.NightJudgeResult
import com.vaultflow.shared.night.NightPendingGates
import com.vaultflow.shared.night.NightSelfUpdate
import com.vaultflow.shared.night.NotInstalledEmbedder
import com.vaultflow.shared.night.NotInstalledReflexTrainer
import com.vaultflow.shared.ui.BackupUiModel
import com.vaultflow.shared.ui.MorningPackUiModel
import com.vaultflow.shared.ui.NightUiState
import com.vaultflow.shared.ui.i18n.S as RS // Day review night messages

sealed interface DbState {
    data object Opening : DbState
    data class Ready(val database: VaultFlowDatabase, val eventStore: EventStore) : DbState
    data class Failed(val message: String) : DbState
}

/** Warning kind shown as "Couldn't open your vault: <reason class>. [Repair]" (phone audit 2026-12-26). */
const val VAULT_OPEN_FAILED = "vault_open_failed"

/** The DB-open failure card: the reason is the exception class (the cause's when wrapped), never its message. */
fun vaultOpenFailedWarning(t: Throwable, nowMs: Long): com.vaultflow.shared.ui.WarningUiModel {
    var root = t
    while (root is DbOpenFailedException) root = root.cause ?: break
    val reason = root::class.simpleName ?: "Error"
    return com.vaultflow.shared.ui.WarningUiModel(
        id = "vault-open-failed", kind = VAULT_OPEN_FAILED, scope = reason, severity = "error",
        messageCode = "Couldn't open your vault: $reason.", createdAt = nowMs,
    )
}

/** laptop-bugfixes: tries per open (first + one automatic re-try) and the wait between them. */
const val VAULT_OPEN_ATTEMPTS = 2
const val VAULT_RETRY_DELAY_MS = 1_500L

/** Thrown by [VaultFlowRuntime.awaitReady] when the database could not be opened (QA-05). */
class DbOpenFailedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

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
    /** H2: persisting threw; the capture is in the device-local dead letter (Retry in the UI). */
    val deadLettered: Boolean = false,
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
    /** Called after undoing a capture cancelled the reminder from the same batch: disarm its alarm. */
    private val onReminderCancelled: ((reminderId: String) -> Unit)? = null,
    /** Slice 9a: embedder (+ control) for semantic retrieval. Null = keyword + graph retrieval only. */
    private val retrieval: RetrievalWiring? = null,
    /** Slice 9b: Night Mind platform pieces (Desk backup, brain session, window watcher). Null = no Night Mind. */
    private val night: NightWiring? = null,
    /** Slice 9c: eval-gate sandbox + latency clock for the self-updating brain. Null = gates fail closed for prompts. */
    private val selfUpdate: SelfUpdateWiring? = null,
    /** Slice 8d: Desk EXTERNAL-local allowlist + runner. Android: none (every id denied). */
    private val externalActions: ExternalActions = NoExternalActions,
    /** H2 / audit #9: sleep-inclusive monotonic ms for the local clock-jump guard. Null = guard off (tests). */
    private val monotonicMs: (() -> Long)? = null,
    /** Audit #13 test seam: runs between a refresh's DB reads and its publish. */
    private val refreshPublishHook: (suspend () -> Unit)? = null,
    /**
     * Audit 2026-12-26 #4: re-syncs OS alarms with the reminder read model (platform: `ReminderEngine.reconcile()`).
     * Signalled (conflated, off the writer lock) after every committed local append (undo, approval, task done,
     * editor, …) and after every applied sync batch. Null = platform without alarms.
     */
    private val onRemindersChanged: (suspend () -> Unit)? = null,
    /** GUIDE (docs/plans/guide-agentic.md): meds / skills / time-slot ports of the other lanes (no-ops by default). */
    private val guidePorts: GuidePorts = GuidePorts(),
    /** Robustness audit 2026-12-26: one `ENGINE id=<service> state=<OK|FAILED|SKIPPED> reason=<Class>` line per service. */
    private val engineLog: (String) -> Unit = {},
    /** Test seam: runs right before each service is built (by id); a throw there = that service failing. */
    private val serviceStartHook: ((String) -> Unit)? = null,
    /** laptop-bugfixes: wait before the one automatic re-try of a failed vault open (profile / DB lock still held). */
    private val vaultRetryDelayMs: Long = VAULT_RETRY_DELAY_MS,
    /** Day review (night-day-review): sleep / plan-usage alignment sources of other lanes (defaults: Health Connect sleep, none). */
    private val dayReviewSources: com.vaultflow.shared.night.DayReviewSources = com.vaultflow.shared.night.DayReviewSources(),
) {
    /** Per-service start states (DB open is separate: only it fails [awaitReady]). Codes only. */
    val services = com.vaultflow.shared.guardian.EngineStarter(engineLog)

    // H2: no unhandled coroutine exception may escape the runtime scope (codes only, never content).
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher + CoroutineExceptionHandler { _, t -> recordUncaught(t) })
    /** Replaced by [retryVaultOpen] after a failed open, so awaitReady() callers after a Retry wait for the new try. */
    private val readyDeferred = MutableStateFlow(CompletableDeferred<DbState.Ready>())
    private var opening = false
    private val stateMutex = Mutex()
    private val pendingQueue = mutableListOf<PendingCapture>()
    private val persistedEventIdsByItem = mutableMapOf<String, Id>()
    private val inFlightCaptures = mutableMapOf<String, CompletableDeferred<Id?>>()
    private var readyState: DbState.Ready? = null
    private var captureHandler: CaptureHandler? = null
    private var planInterpreter: PlanInterpreter? = null
    private var syncSession: SyncSession? = null
    private var dayPlanService: DayPlanService? = null
    private var guideServiceRef: GuideService? = null // GUIDE
    private var started = false
    private var flushing = false

    private val _dbState = MutableStateFlow<DbState>(DbState.Opening)
    val dbState: StateFlow<DbState> = _dbState.asStateFlow()

    private val _uiState = MutableStateFlow(VaultFlowUiState(appLabel = appLabel, vaultOpening = true))
    val uiState: StateFlow<VaultFlowUiState> = _uiState.asStateFlow()

    fun start() {
        startBrainStatusCollector()
        startReminderReconciler()
        scope.launch {
            val shouldStart = stateMutex.withLock {
                if (started) false else {
                    started = true
                    opening = true
                    true
                }
            }
            if (shouldStart) openVault(readyDeferred.value)
        }
    }

    /**
     * "Couldn't open your data · Retry": only after a failed open (never while open or opening). A fresh
     * [readyDeferred] means awaitReady() callers from now on wait for this try. Returns false when nothing to do.
     */
    fun retryVaultOpen(): Boolean {
        if (_dbState.value !is DbState.Failed) return false
        scope.launch {
            val deferred = stateMutex.withLock {
                if (opening || readyState != null) return@launch
                opening = true
                CompletableDeferred<DbState.Ready>().also { readyDeferred.value = it }
            }
            _dbState.value = DbState.Opening
            _uiState.update { s -> s.copy(vaultOpening = true, vaultError = null, dbError = null, warnings = s.warnings.filterNot { it.kind == VAULT_OPEN_FAILED }) }
            openVault(deferred)
        }
        return true
    }

    private suspend fun openVault(deferred: CompletableDeferred<DbState.Ready>) {
            // Robustness audit 2026-12-26: ONLY the DB open + EventStore can fail awaitReady() / show "Couldn't open
            // your vault". Every service after it is built on its own (EngineStarter): a bug in one is a logged code,
            // and the rest of the app still comes up.
            // laptop-bugfixes: a failed open (e.g. the previous Desk still holds the DB lock) is logged (class only)
            // and tried once more after [vaultRetryDelayMs]; only then the full-screen "Couldn't open your data".
            suspend fun tryOpen(): Pair<VaultFlowDatabase, EventStore> {
                val db = openDatabase()
                val store = EventStore(
                    database = db,
                    node = nodeId,
                    clockNowMs = clockNowMs,
                    ioDispatcher = ioDispatcher,
                    onLocalAppend = ::onLocalAppendForSync, // Slice 7b (in-app sync block)
                    clockGuard = monotonicMs?.let { LocalClockGuard(it) }, // audit #9
                )
                return db to store
            }
            var opened: Pair<VaultFlowDatabase, EventStore>? = null
            var failure: Throwable? = null
            for (attempt in 1..VAULT_OPEN_ATTEMPTS) {
                try {
                    opened = tryOpen()
                    break
                } catch (t: Throwable) {
                    failure = t
                    engineLog("vault_open_failed code=${vaultOpenFailedWarning(t, 0L).scope} attempt=$attempt")
                    if (attempt < VAULT_OPEN_ATTEMPTS) delay(vaultRetryDelayMs)
                }
            }
            if (opened == null) {
                val t = failure ?: IllegalStateException("DB open failed")
                val warning = vaultOpenFailedWarning(t, clockNowMs())
                _dbState.value = DbState.Failed(t.message ?: t::class.simpleName ?: "DB open failed")
                // One clear card (class name only, never a path or SQL text) + the full-screen error with Retry.
                _uiState.update {
                    it.copy(
                        dbError = t.message ?: "DB open failed", vaultOpening = false, vaultError = warning.scope,
                        warnings = it.warnings.filterNot { w -> w.kind == VAULT_OPEN_FAILED } + warning,
                    )
                }
                stateMutex.withLock { opening = false }
                // QA-05: never leave awaitReady() callers (plan, goals, Ask, brain) suspended forever.
                deferred.completeExceptionally(DbOpenFailedException(t.message ?: "DB open failed", t))
                return
            }
            val (db, store) = opened
            fun <T> service(id: String, block: () -> T): T? = services.start(id) { serviceStartHook?.invoke(id); block() }
            val parts9a = service("retrieval") { buildRetrievalParts(db) } // Slice 9a
            val handler = service("capture") {
                CaptureHandler(
                    eventStore = store,
                    dateParser = dateParser,
                    clockNowMs = clockNowMs,
                    deviceAffinity = deviceAffinity,
                    reflex = parts9a?.classifier,
                )
            }
            val profile = DayProfile()
            val dayPlan = service("dayplan") {
                DayPlanService(
                    database = db,
                    eventStore = store,
                    clockNowMs = clockNowMs,
                    profile = profile,
                    planner = DayPlanner(profile),
                    profileSource = { com.vaultflow.shared.onboarding.UserProfileReader(db).dayProfile() }, // Onboarding
                )
            }
            // ---- brain tools ---- (Slice 8d: propose_plan drafts + EXTERNAL-local into interpreter/approvals)
            val drafts = dayPlan?.let { dp -> service("drafts") { PlanDraftService(db, store, clockNowMs, dp) } }
            if (dayPlan == null) services.skip("drafts", "needs_dayplan")
            val interp = service("interpreter") {
                PlanInterpreter(
                    database = db,
                    eventStore = store,
                    clockNowMs = clockNowMs,
                    deviceAffinity = deviceAffinity,
                    retriever = parts9a?.retriever,
                    planDrafts = drafts,
                    external = externalActions,
                )
            }
            val sync = service("sync") { SyncSession(localNode = nodeId, database = db, eventStore = store, clockNowMs = clockNowMs) }
            val approvals = service("approvals") { ApprovalService(db, store, clockNowMs, deviceAffinity, drafts, externalActions) }
            val askModel = approvals?.let { a -> service("ask") { AskReadModel(db, a) } }
            if (approvals == null) services.skip("ask", "needs_approvals")
            // Final audit 2026-12-26: the default (no-op) ports were never replaced at merge, so the Guide never saw
            // meds or slot templates. Default = the life read models; a caller-supplied GuidePorts still wins.
            val guide = dayPlan?.let { dp ->
                service("guide") {
                    val ports = if (guidePorts == GuidePorts()) com.vaultflow.shared.life.LifeGuidePorts(db, store).ports() else guidePorts
                    GuideService(db, store, clockNowMs, dp, drafts, ports, profile, deviceAffinity) // GUIDE
                }
            }
            if (dayPlan == null) services.skip("guide", "needs_dayplan")
            val r = DbState.Ready(db, store)
            stateMutex.withLock {
                readyState = r
                captureHandler = handler
                planInterpreter = interp
                syncSession = sync
                dayPlanService = dayPlan
                approvalService = approvals
                askReadModel = askModel
                retrievalParts = parts9a
                planDraftService = drafts // brain tools
                guideServiceRef = guide // GUIDE
            }
            stateMutex.withLock { opening = false }
            _uiState.update { it.copy(vaultOpening = false, vaultError = null, dbError = null, warnings = it.warnings.filterNot { w -> w.kind == VAULT_OPEN_FAILED }) }
            _dbState.value = r
            deferred.complete(r)
            // Flush outside DB-open try/catch so a transient capture error never marks the DB Failed.
            runCatching { flushPending() }
            runCatching { expireStaleApprovals() }
            refreshStateAwait()
            startRetrievalBackground() // Slice 9a
            startNightServices() // Slice 9b
    }

    suspend fun awaitReady(): DbState.Ready = readyDeferred.value.await()

    /**
     * laptop-bugfixes: waits until the vault is open, across a failed open and the owner's Retry; never throws.
     * For long-lived platform wiring (reminders, sync, sensors) that must come up whenever the vault does.
     */
    suspend fun awaitOpened(): DbState.Ready = dbState.first { it is DbState.Ready } as DbState.Ready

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
        val trusted = CapSource.isTrustedOnly(caps) // P0-3: shared text is never date-parsed (matches CaptureHandler)
        val (cleanTitle, parsed) = if (trusted) dateParser.parseAndStrip(trimmed, nowMs) else CaptureHandler.untrustedTitle(trimmed) to null
        val pending = PendingCapture(
            captureId = captureId,
            itemId = itemId,
            raw = trimmed,
            title = cleanTitle,
            kind = if (trusted && trimmed.lowercase().startsWith("note:")) "note" else "task",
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
        val result = try {
            beforePersistHook?.invoke()
            handlerOrNull.capture(
                raw = trimmed,
                source = source,
                captureId = captureId,
                itemId = itemId,
                caps = caps,
            )
        } catch (e: CancellationException) {
            stateMutex.withLock { inFlightCaptures.remove(itemId.value) }
            deferred.complete(null)
            throw e
        } catch (t: Throwable) {
            // H2 dead letter: never lost, never thrown into the UI scope.
            stateMutex.withLock { inFlightCaptures.remove(itemId.value) }
            deferred.complete(null)
            recordDeadLetter(pending, t)
            refreshStateAwait()
            return CaptureHandle(captureId = captureId, itemId = itemId, deadLettered = true)
        }
        return run {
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
            scheduleIndexing() // Slice 9a
            CaptureHandle(
                captureId = captureId,
                itemId = itemId,
                createdEventId = result.createdEventId,
                isQueued = false,
            )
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

        val failedThisPass = mutableSetOf<String>() // H2: each capture is tried at most once per pass
        try {
            while (true) {
                val next: Pair<PendingCapture, CompletableDeferred<Id?>>? = stateMutex.withLock {
                    while (pendingQueue.isNotEmpty() && pendingQueue.first().cancelled) {
                        pendingQueue.removeAt(0)
                    }
                    if (pendingQueue.isEmpty() || pendingQueue.first().itemId.value in failedThisPass) {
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
                    if (hasDeadLetter(p.itemId)) clearDeadLetter(p.itemId) // H2: landed on auto-retry
                    if (res.scheduledReminderId != null && res.scheduledFireAt != null) {
                        onReminderScheduled?.invoke(res.scheduledReminderId.value, res.scheduledFireAt)
                    }
                    scheduleIndexing() // Slice 9a
                } catch (e: CancellationException) {
                    stateMutex.withLock {
                        if (!p.cancelled) pendingQueue.add(0, p)
                        inFlightCaptures.remove(p.itemId.value)
                    }
                    deferred.complete(null)
                    throw e
                } catch (t: Throwable) {
                    // H2 dead letter (was: re-queue at the head + throw, which stalled the queue behind a
                    // poison capture and threw into an unhandled launch). Never dropped: it is recorded as a
                    // dead letter (Retry UI, survives restart) AND re-queued at the tail so the next flush retries
                    // it automatically; this pass moves on to the captures behind it.
                    stateMutex.withLock {
                        inFlightCaptures.remove(p.itemId.value)
                        if (!p.cancelled) pendingQueue.add(p)
                    }
                    deferred.complete(null)
                    failedThisPass += p.itemId.value
                    if (!p.cancelled) recordDeadLetter(p, t)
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
        val outcome = ready.eventStore.append(
            commands = listOf(Command.Undo(eventId)),
            actor = Actor.USER,
        ).single()
        if (outcome is AppendOutcome.Applied) undoCaptureReminders(ready, eventId)
        refreshStateAwait()
        true
    }

    /**
     * The capture batch (capture + item + reminder) shares one saga id. Undoing the item also undoes
     * every reminder scheduled in that batch (→ `reminder.cancelled`, undo_of set) and asks the
     * platform to disarm its alarm, so an undone capture never fires a ghost reminder.
     */
    private suspend fun undoCaptureReminders(ready: DbState.Ready, itemEventId: Id) {
        val q = ready.database.vaultFlowQueries
        val saga = q.selectEventById(itemEventId.value).executeAsOneOrNull()?.saga_id ?: return
        val reminderEvents = q.selectEventsBySaga(saga).executeAsList()
            .filter { it.type == ReminderScheduledPayload.TYPE_NAME && it.undo_of == null }
        if (reminderEvents.isEmpty()) return
        ready.eventStore.append(
            commands = reminderEvents.map { Command.Undo(Id(it.id)) },
            actor = Actor.USER,
        )
        reminderEvents.forEach { onReminderCancelled?.invoke(it.entity_id) }
    }

    suspend fun runAgentRequest(
        request: String,
        planner: Planner,
        reader: Reader,
        skill: String = SkillRegistry.GENERAL,
        skillVer: String = "1",
    ): AgentRunResult {
        awaitReady()
        val interp = stateMutex.withLock { checkNotNull(planInterpreter) }
        val result = interp.run(request, planner, reader, skill = skill, skillVer = skillVer)
        refreshStateAwait()
        return result
    }

    suspend fun getSyncSession(): SyncSession {
        awaitReady()
        return stateMutex.withLock { checkNotNull(syncSession) }
    }

    // ---- in-app sync ----
    // Slice 7b. The platform composition root (Desk: DeskSyncService) owns transport, pairing and the
    // SyncCoordinator and attaches it here as a SyncTrigger. The runtime only forwards local writes
    // (debounced sync) and exposes syncNow() for Night Mind (9b: `runtime.syncNow("night_start")`).
    private val syncTriggerRef = MutableStateFlow<SyncTrigger?>(null)

    fun attachSyncTrigger(trigger: SyncTrigger?) {
        syncTriggerRef.value = trigger
    }

    /** Sync with every reachable paired peer now. Returns `sync_disabled` when no sync is attached. */
    suspend fun syncNow(reason: String): SyncNowReport =
        syncTriggerRef.value?.syncNow(reason) ?: SyncNowReport.disabled(reason)

    /** Called by the transport after remote events were applied: refresh UI + index new items + re-sync alarms. */
    fun onRemoteEventsApplied() {
        refreshState()
        if (askRelayStarted) askRelayKicks.trySend(Unit) // Ask relay: answer phone asks that just arrived
        if (retrieval != null) scheduleIndexing()
        signalRemindersChanged()
    }

    /** EventStore `onLocalAppend` (runs under the writer lock): only non-blocking signals here. */
    private fun onLocalAppendForSync() {
        syncTriggerRef.value?.onLocalWrite(clockNowMs())
        signalRemindersChanged()
    }

    // Audit #4: conflated so a burst of appends costs one reconcile; the collector never runs under the writer lock.
    private val remindersChanged = Channel<Unit>(Channel.CONFLATED)

    private fun signalRemindersChanged() {
        if (onRemindersChanged != null) remindersChanged.trySend(Unit)
    }

    private fun startReminderReconciler() {
        val hook = onRemindersChanged ?: return
        scope.launch {
            for (signal in remindersChanged) {
                try {
                    hook()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    recordUncaught(t)
                }
            }
        }
    }
    // ---- end in-app sync ----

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
        GuideAskRouter.match(request)?.let { q -> return@withLock guideAnswer(q, request.trim()) } // GUIDE: deterministic, no LLM
        if (brain?.relayToPeer == true && brain.planner is UnconfiguredPlanner) return@withLock relayAskToPeer(request.trim()) // Ask relay
        val live = brain?.takeUnless { brainDegraded } // H2: Guardian degraded the chat model → offline mode
        val base = live?.planner ?: UnconfiguredPlanner()
        val reader = live?.reader ?: UnconfiguredReader()
        val (planner, skillVer) = selfUpdatePlanner(base, request.trim()) // Slice 9c: active / canary prompt + attribution
        _uiState.update { it.copy(ask = it.ask.copy(running = true, message = null)) }
        val result = try {
            val result = runAgentRequest(request.trim(), planner, reader, brain?.skill ?: SkillRegistry.ASSISTANT, skillVer)
            for ((id, at) in result.scheduledReminders) onReminderScheduled?.invoke(id, at)
            val model = stateMutex.withLock { askReadModel }
            val ui = withContext(ioDispatcher) { model?.result(result, model.planJsonOf(result.runId.value), question = request.trim()) }
            val msg = if (result.plannerUnavailable) AskMessages.unavailable(brain?.control?.status?.value) else AskMessages.forFailure(result.failure)
            _uiState.update { it.copy(ask = it.ask.copy(last = ui, message = msg)) }
            publishQuestion(result) // brain tools
            result
        } finally {
            _uiState.update { it.copy(ask = it.ask.copy(running = false)) }
        }
        selfUpdateAfterRun(base, request.trim(), result) // Slice 9c: keep request (local) + shadow run (no effect)
        result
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
                    val ran = externalRunMessage(out) // brain tools
                    (ran ?: if (out.eventIds.isEmpty()) "Rejected." else "Applied ${out.eventIds.size} change(s).") to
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

    // ---- Slice 5a goals/habits ----
    // Goals / projects / habits, task essentials, and block Start / Done / Skip (+ overrun / skip-twice
    // re-plan triggers). Services are created lazily from the ready DB; every write is an EventStore event.

    private var goalsServiceRef: GoalsService? = null
    private var blockActionsRef: BlockActionService? = null

    private suspend fun goalsServiceOrNull(): GoalsService? = stateMutex.withLock {
        val r = readyState ?: return@withLock null
        goalsServiceRef ?: GoalsService(r.database, r.eventStore, clockNowMs).also { goalsServiceRef = it }
    }

    private suspend fun goalsService(): GoalsService {
        awaitReady()
        return checkNotNull(goalsServiceOrNull())
    }

    private suspend fun blockActions(): BlockActionService {
        val r = awaitReady()
        val plan = planService()
        return stateMutex.withLock {
            blockActionsRef ?: BlockActionService(r.database, r.eventStore, clockNowMs, plan).also { blockActionsRef = it }
        }
    }

    // Settings → Data (owner decision 2026-12-26): remove test data / starter pack; every write is EventStore events.
    private var dataToolsRef: com.vaultflow.shared.datatools.DataToolsService? = null

    suspend fun dataTools(): com.vaultflow.shared.datatools.DataToolsService {
        val r = awaitReady()
        return stateMutex.withLock { dataToolsRef ?: com.vaultflow.shared.datatools.DataToolsService(r.database, r.eventStore, clockNowMs).also { dataToolsRef = it } }
    }

    suspend fun addGoal(title: String, area: String, metric: String, target: String, period: String): PlanEditResult =
        goalsEdit("Added goal") { it.createGoal(GoalSnapshot(title, area, metric, target, period)) }

    suspend fun editGoal(goalId: String, title: String, area: String, metric: String, target: String, period: String): PlanEditResult =
        goalsEdit("Edited goal") { it.editGoal(goalId, GoalSnapshot(title, area, metric, target, period)) }

    suspend fun setGoalArchived(goalId: String, archived: Boolean): PlanEditResult =
        goalsEdit(if (archived) "Archived goal" else "Restored goal") { it.setGoalArchived(goalId, archived) }

    /** [deadlineText] is `YYYY-MM-DD` (IST) or empty. */
    suspend fun addProject(title: String, goalId: String?, area: String, deadlineText: String): PlanEditResult {
        val deadline = parseDeadline(deadlineText) ?: return goalsReject("bad_deadline")
        return goalsEdit("Added project") { it.createProject(ProjectSnapshot(title, goalId, area, deadline = deadline.value)) }
    }

    suspend fun editProject(projectId: String, title: String, goalId: String?, area: String, deadlineText: String): PlanEditResult {
        val deadline = parseDeadline(deadlineText) ?: return goalsReject("bad_deadline")
        return goalsEdit("Edited project") { it.editProject(projectId, ProjectSnapshot(title, goalId, area, deadline = deadline.value)) }
    }

    suspend fun setProjectArchived(projectId: String, archived: Boolean): PlanEditResult =
        goalsEdit(if (archived) "Archived project" else "Restored project") { it.setProjectArchived(projectId, archived) }

    suspend fun addHabit(title: String, schedule: String, target: String, durationText: String): PlanEditResult {
        val minutes = durationText.trim().ifEmpty { "15" }.toIntOrNull() ?: return goalsReject("bad_duration")
        return goalsEdit("Added habit") { it.createHabit(HabitSnapshot(title, schedule, target, minutes)) }
    }

    suspend fun editHabit(habitId: String, title: String, schedule: String, target: String, durationText: String): PlanEditResult {
        val minutes = durationText.trim().toIntOrNull() ?: return goalsReject("bad_duration")
        return goalsEdit("Edited habit") { it.editHabit(habitId, HabitSnapshot(title, schedule, target, minutes)) }
    }

    suspend fun setHabitArchived(habitId: String, archived: Boolean): PlanEditResult =
        goalsEdit(if (archived) "Archived habit" else "Restored habit") { it.setHabitArchived(habitId, archived) }

    /** Done today → if the habit still has a future block today, re-plan (`task_done`) so that time is freed. */
    suspend fun setHabitDoneToday(habitId: String, done: Boolean): PlanEditResult {
        val plan = planService()
        return goalsEdit(if (done) "Habit done today" else "Habit not done") { svc ->
            plan.underPlanLock { replan ->
                val hadFutureBlock = done && svc.hasFutureBlockToday(habitId, DayPlanService.KIND_HABIT)
                svc.setHabitDoneToday(habitId, done).also { if (it is PlanEditResult.Applied && hadFutureBlock) replan(DayPlanService.TRIGGER_TASK_DONE) }
            }
        }
    }

    /** Done → if the task still has a future block today, re-plan (`task_done`) so that time is freed. */
    suspend fun setTaskDone(itemId: String, done: Boolean): PlanEditResult {
        val plan = planService()
        return goalsEdit(if (done) "Marked done" else "Reopened") { svc ->
            plan.underPlanLock { replan ->
                val hadFutureBlock = done && svc.hasFutureBlockToday(itemId)
                svc.setTaskDone(itemId, done).also { if (it is PlanEditResult.Applied && hadFutureBlock) replan(DayPlanService.TRIGGER_TASK_DONE) }
            }
        }
    }

    /** Editor save: priority 1–3, energy 1–5 (or none), estimate minutes text, due text, project. */
    suspend fun editTask(
        itemId: String,
        priority: Int,
        energy: Int?,
        estimateText: String,
        dueText: String,
        projectId: String?,
    ): PlanEditResult {
        val estimate = estimateText.trim().let { if (it.isEmpty()) null else it.toIntOrNull() ?: return goalsReject("bad_estimate") }
        val due = dueText.trim().let { t ->
            if (t.isEmpty()) null else DateInput.parseDateTime(t) ?: dateParser.parse(t, clockNowMs())?.epochMs ?: return goalsReject("bad_due")
        }
        return goalsEdit("Edited task") { it.editTask(itemId, TaskEdit(priority, energy, estimate, due, projectId)) }
    }

    /**
     * P0-1 full task editor save: title, notes, priority (null = unchanged), energy, estimate text, due from the
     * date picker (UTC ms, null = no date) and project, as ONE undoable `item.updated` (+ the moved one-shot reminder).
     */
    suspend fun saveTask(
        itemId: String,
        title: String,
        body: String,
        priority: Int?,
        energy: Int?,
        estimateText: String,
        dueAt: Long?,
        projectId: String?,
    ): PlanEditResult {
        val estimate = estimateText.trim().let { if (it.isEmpty()) null else it.toIntOrNull() ?: return goalsReject("bad_estimate") }
        val label = taskLabel(com.vaultflow.shared.ui.i18n.S.TASK_SAVED)
        return goalsEdit(label) { it.editTask(itemId, TaskEdit(priority, energy, estimate, dueAt, projectId, title = title, body = body)) }
    }

    /** P0-1: rename / notes only. */
    suspend fun editTaskText(itemId: String, title: String, body: String): PlanEditResult =
        goalsEdit(taskLabel(com.vaultflow.shared.ui.i18n.S.TASK_SAVED)) { it.editTaskText(itemId, title, body) }

    /** P0-1: Archive / Restore (status archived ⇄ open); a future block today is re-planned away, like Done. */
    suspend fun setTaskArchived(itemId: String, archived: Boolean): PlanEditResult {
        val plan = planService()
        val label = taskLabel(if (archived) com.vaultflow.shared.ui.i18n.S.TASK_ARCHIVED else com.vaultflow.shared.ui.i18n.S.TASK_RESTORED)
        return goalsEdit(label) { svc ->
            plan.underPlanLock { replan ->
                val hadFutureBlock = archived && svc.hasFutureBlockToday(itemId)
                svc.setTaskArchived(itemId, archived).also { if (it is PlanEditResult.Applied && hadFutureBlock) replan(DayPlanService.TRIGGER_TASK_DONE) }
            }
        }
    }

    /** P0-1: soft delete (tombstone); a future block today is re-planned away. Undo brings the task back. */
    suspend fun deleteTask(itemId: String): PlanEditResult {
        val plan = planService()
        return goalsEdit(taskLabel(com.vaultflow.shared.ui.i18n.S.TASK_DELETED)) { svc ->
            plan.underPlanLock { replan ->
                val hadFutureBlock = svc.hasFutureBlockToday(itemId)
                svc.deleteTask(itemId).also { if (it is PlanEditResult.Applied && hadFutureBlock) replan(DayPlanService.TRIGGER_TASK_DONE) }
            }
        }
    }

    private fun taskLabel(key: com.vaultflow.shared.ui.i18n.S): String =
        com.vaultflow.shared.ui.i18n.VfStrings.get(key, com.vaultflow.shared.ui.i18n.UiLang.fromCode(_uiState.value.language))

    suspend fun startBlock(blockId: String): PlanEditResult = blockAction("Started block") { it.start(blockId) }

    suspend fun doneBlock(blockId: String): PlanEditResult = blockAction("Block done") { it.done(blockId) }

    suspend fun skipBlock(blockId: String): PlanEditResult = blockAction("Skipped block") { it.skip(blockId) }

    /** Undoes a plan / goals prompt, including the other events of the same action (newest first). */
    suspend fun undoPlanPrompt(prompt: PlanUndoPrompt): PlanEditResult = withContext(ioDispatcher) {
        if (prompt.alsoUndo.isEmpty()) return@withContext undoPlanChange(prompt.eventId)
        val svc = planService()
        var result: PlanEditResult = PlanEditResult.Applied(prompt.eventId)
        for (id in (listOf(prompt.eventId) + prompt.alsoUndo).reversed()) {
            val out = svc.undo(id)
            if (out is PlanEditResult.Rejected) result = out
        }
        _uiState.update { it.copy(plan = it.plan.copy(undo = null)) }
        if (result is PlanEditResult.Rejected) showPlanMessage(result.reason)
        refreshStateAwait()
        result
    }

    fun showGoalsMessage(code: String?) {
        _uiState.update { it.copy(goals = it.goals.copy(message = code?.let(GoalsMessages::describe))) }
    }

    private fun goalsReject(code: String): PlanEditResult {
        showGoalsMessage(code)
        return PlanEditResult.Rejected(code)
    }

    /** Wrapper so "empty" and "valid date" are distinguishable from "invalid" (null). */
    private class Deadline(val value: Long?)

    private fun parseDeadline(text: String): Deadline? {
        val t = text.trim()
        if (t.isEmpty()) return Deadline(null)
        return DateInput.parseDayEnd(t)?.let { Deadline(it) }
    }

    private suspend fun goalsEdit(
        undoLabel: String,
        action: suspend (GoalsService) -> PlanEditResult,
    ): PlanEditResult = withContext(ioDispatcher) {
        val out = action(goalsService())
        when (out) {
            is PlanEditResult.Applied -> _uiState.update {
                it.copy(
                    goals = it.goals.copy(message = null),
                    plan = it.plan.copy(undo = PlanUndoPrompt(out.eventId, undoLabel, out.alsoUndo)),
                )
            }
            is PlanEditResult.Rejected -> showGoalsMessage(out.reason)
        }
        refreshStateAwait()
        out
    }

    private suspend fun blockAction(
        undoLabel: String,
        action: suspend (BlockActionService) -> BlockActionOutcome,
    ): PlanEditResult = withContext(ioDispatcher) {
        val out = action(blockActions())
        when (val r = out.result) {
            is PlanEditResult.Applied -> _uiState.update {
                it.copy(
                    plan = it.plan.copy(
                        message = out.replanTrigger?.let { t -> PlanMessages.describe("replanned_$t") },
                        undo = PlanUndoPrompt(r.eventId, undoLabel, out.extraEventIds),
                    ),
                )
            }
            is PlanEditResult.Rejected -> showPlanMessage(r.reason)
        }
        refreshStateAwait()
        out.result
    }

    private fun GoalsView.toUi(): GoalsUiState = GoalsUiState(
        goals = goals.map { GoalUiModel(it.id, it.title, it.area, it.metric, it.target, it.period, it.status == STATUS_ARCHIVED, it.progress) },
        projects = projects.map { ProjectUiModel(it.id, it.title, it.goalId, it.area, it.status == STATUS_ARCHIVED, it.deadline, it.openTasks, it.doneTasks) },
        habits = habits.map {
            HabitUiModel(it.id, it.title, it.schedule, it.target, it.durationMin, it.status == STATUS_ARCHIVED, it.scheduledToday, it.doneToday, it.streak, it.week)
        },
    )

    // ---- end Slice 5a goals/habits ----

    // ---- Slice 9a retrieval/reflex ----

    /** Everything Slice 9a adds to the runtime, built once in [start]. */
    private class RetrievalParts(
        val vectors: VectorIndex,
        val indexer: EmbeddingIndexer,
        val retriever: HybridRetriever,
        val classifier: ReflexClassifier,
        val trainer: ReflexTrainer,
    )

    private var retrievalParts: RetrievalParts? = null
    private var indexJob: Job? = null
    private var vaultSearchJob: Job? = null
    private val vaultSearchDebounceMs = 250L

    /** The embedder, only while its control (if any) reports READY: otherwise retrieval is keyword-only. */
    private fun activeEmbedder(): Embedder? {
        val w = retrieval ?: return null
        val e = w.embedder ?: return null
        if (semanticDegraded) return null // H2: Guardian degraded the embedder
        val c = w.control ?: return e
        return if (c.status.value.state == EmbedderState.READY) e else null
    }

    private fun buildRetrievalParts(db: VaultFlowDatabase): RetrievalParts {
        val vectors = VectorIndex(db.retrievalQueries)
        return RetrievalParts(
            vectors = vectors,
            indexer = EmbeddingIndexer(db.retrievalQueries, vectors, ::activeEmbedder, clockNowMs),
            retriever = HybridRetriever(db, vectors, ::activeEmbedder),
            classifier = ReflexClassifier(db, clockNowMs),
            trainer = ReflexTrainer(db, clockNowMs),
        )
    }

    private suspend fun parts(): RetrievalParts {
        awaitReady()
        return stateMutex.withLock { checkNotNull(retrievalParts) }
    }

    /** After the DB opens: cold-start Reflex training (seed only) if no heads exist, then index. */
    private fun startRetrievalBackground() {
        scope.launch {
            // Retrieval may have failed to build (EngineStarter code "retrieval=FAILED"): nothing to train or index.
            val p = stateMutex.withLock { retrievalParts } ?: return@launch
            if (!p.classifier.isReady()) {
                runCatching { p.trainer.trainAll() }
                p.classifier.reload()
            }
            refreshStateAwait()
            scheduleIndexing(0)
        }
        val control = retrieval?.control ?: return
        scope.launch {
            control.status.collect { s ->
                if (s.state == EmbedderState.READY) scheduleIndexing(0)
                refreshStateAwait()
            }
        }
    }

    /** Debounced background indexing (Flow A step 7: "enqueue Job(embed item)"); never blocks capture. */
    private fun scheduleIndexing(delayMs: Long = retrieval?.indexDebounceMs ?: 2_000L) {
        if (retrieval?.embedder == null) return
        indexJob?.cancel()
        indexJob = scope.launch {
            delay(delayMs)
            indexPending()
        }
    }

    /** Night Mind step "C embed new items" and the debounced capture path. Returns items embedded. */
    suspend fun indexPending(maxItems: Int = Int.MAX_VALUE): Int {
        val n = parts().indexer.indexPending(maxItems)
        if (n > 0) refreshStateAwait()
        return n
    }

    suspend fun indexReport(maxItems: Int = Int.MAX_VALUE): IndexReport = parts().indexer.run(maxItems).also { refreshStateAwait() }

    /** Night Mind step "G retrain Reflex heads". */
    suspend fun trainReflex(): ReflexTrainReport {
        // Slice 9c: cold start installs; a retrain becomes gated candidates (SelfUpdateService.retrainReflex).
        val report = selfUpdateService().retrainReflex()
        refreshStateAwait()
        return report
    }

    suspend fun searchVault(query: String, caller: RetrievalCaller = RetrievalCaller.VAULT_UI): RetrievalResult =
        parts().retriever.search(query, caller)

    /** Vault search box: debounced, results land in `uiState.vault`. */
    fun setVaultQuery(text: String) {
        _uiState.update { it.copy(vault = it.vault.copy(query = text, searching = text.isNotBlank())) }
        vaultSearchJob?.cancel()
        vaultSearchJob = scope.launch {
            delay(vaultSearchDebounceMs)
            runVaultSearch()
        }
    }

    suspend fun runVaultSearch() {
        val query = _uiState.value.vault.query
        val db = awaitReady().database
        if (query.isBlank()) {
            _uiState.update { it.copy(vault = it.vault.copy(results = emptyList(), searching = false)) }
            return
        }
        val res = searchVault(query)
        val ui = db.transactionWithResult { res.hits.map { it.toVaultUi(db) } }
        _uiState.update {
            if (it.vault.query != query) it else it.copy(
                vault = it.vault.copy(
                    results = ui,
                    searching = false,
                    semanticOn = res.semantic == SemanticState.ON,
                    message = if (ui.isEmpty()) VaultMessages.NO_RESULTS else null,
                ),
            )
        }
    }

    /** Owner answered a ClarifyCard: resolve it and apply the choice (Undoable item.updated) in ONE batch. */
    suspend fun answerClarify(cardId: String, choice: String?): Boolean {
        val r = awaitReady()
        val card = r.database.retrievalQueries.selectClarifyById(cardId).executeAsOneOrNull() ?: return false
        if (card.status != ClarifyProjector.STATUS_OPEN) return false
        val options = EventCodec.json.decodeFromString<List<String>>(card.options)
        if (choice != null && choice !in options) return false
        val cmds = mutableListOf<Command>(ClarifyCommand.Resolve(Id(cardId), card.item_id, card.head, choice))
        if (choice != null) labelChange(r, card.item_id, card.head, choice)?.let { cmds += it }
        r.eventStore.append(cmds, Actor.USER)
        refreshStateAwait()
        return true
    }

    /** Explicit correction from the editor: kind / area (each becomes a Reflex label). */
    suspend fun correctItemLabels(itemId: String, kind: String?, area: String?): Boolean {
        val r = awaitReady()
        val changes = buildMap {
            kind?.let { labelChange(r, itemId, ReflexHeads.KIND, it)?.changes?.let(::putAll) }
            area?.let { labelChange(r, itemId, ReflexHeads.AREA, it)?.changes?.let(::putAll) }
        }
        if (changes.isEmpty()) return false
        r.eventStore.append(listOf(Command.UpdateItem(Id(itemId), changes)), Actor.USER)
        _uiState.update { it.copy(vault = it.vault.copy(message = VaultMessages.LABEL_SAVED)) }
        refreshStateAwait()
        return true
    }

    fun showVaultMessage(message: String?) {
        _uiState.update { it.copy(vault = it.vault.copy(message = message)) }
    }

    private fun labelChange(r: DbState.Ready, itemId: String, head: String, value: String): Command.UpdateItem? {
        val row = r.database.vaultFlowQueries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return null
        val classes = ReflexHeads.CLASSES[head] ?: return null
        if (value !in classes) return null
        val field = when (head) {
            ReflexHeads.KIND -> "kind"
            ReflexHeads.AREA -> "area"
            else -> return null
        }
        val before = if (field == "kind") row.kind else row.area
        if (before == value) return null
        return Command.UpdateItem(Id(itemId), mapOf(field to FieldChange(before?.let(::JsonPrimitive), JsonPrimitive(value))))
    }

    private fun RetrievalHit.toVaultUi(db: VaultFlowDatabase): VaultResultUiModel {
        val r = row
        return VaultResultUiModel(
            item = ItemUiModel(
                id = r.id, kind = r.kind, title = r.title, body = r.body, dueAt = r.due_at, updatedAt = r.updated_at,
                caps = caps, status = r.status, priority = r.priority.toInt(), energy = r.energy?.toInt(),
                estimateMin = r.estimate_min?.toInt(), projectId = r.project_id, area = r.area,
                sensitivity = r.sensitivity,
            ),
            area = r.area,
            projectTitle = r.project_id?.let { pid -> db.goalsQueries.selectProjectById(pid).executeAsOneOrNull()?.title },
            reasons = MatchReason.entries.filter { it in reasons }.map { it.name.lowercase() },
            linkedVia = linkedVia,
            trusted = CapSource.isTrustedOnly(caps),
        )
    }

    /** Recent items, open ClarifyCards and status lines for the Vault tab (called from refreshStateAwait). */
    private suspend fun refreshVaultState() {
        val p = stateMutex.withLock { retrievalParts } ?: return
        val db = stateMutex.withLock { readyState }?.database ?: return
        val emb = activeEmbedder()
        // All Vault reads in ONE transaction: on Desk each statement outside a transaction opens a new
        // SQLCipher connection (key derivation per open), so per-row lookups would cost seconds.
        data class Snap(val recent: List<VaultResultUiModel>, val clarify: List<ClarifyUiModel>, val total: Int, val heads: List<Local_reflex_heads>)
        val snap = db.transactionWithResult {
            Snap(
                recent = p.retriever.recent(RetrievalCaller.VAULT_UI).map { it.toVaultUi(db) },
                clarify = db.retrievalQueries.selectOpenClarifyCardsForUi(CLARIFY_UI_LIMIT).executeAsList().map { c ->
                    ClarifyUiModel(c.id, c.item_id, c.title, c.head, c.question, EventCodec.json.decodeFromString(c.options))
                },
                total = if (emb == null) 0 else db.retrievalQueries.selectIndexableItems().executeAsList().size,
                heads = db.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
                    .sortedBy { ReflexHeads.CLASSES.keys.indexOf(it.name) },
            )
        }
        val recent = snap.recent
        val clarify = snap.clarify
        val heads = snap.heads
        val semantic = if (emb == null) VaultMessages.SEMANTIC_OFF else
            VaultMessages.semanticOn(p.vectors.size(emb.modelId).coerceAtMost(snap.total), snap.total)
        val reflex = if (heads.isEmpty()) VaultMessages.REFLEX_NOT_TRAINED else
            "Reflex: " + heads.joinToString(" · ") { "${it.name} v${it.version} τ=${(it.tau_auto * 100).toInt() / 100.0}" }
        _uiState.update {
            it.copy(vault = it.vault.copy(recent = recent, clarify = clarify, semanticStatus = semantic, semanticOn = emb != null, reflexStatus = reflex))
        }
        if (_uiState.value.vault.query.isNotBlank() && vaultSearchJob?.isActive != true) runVaultSearch()
    }

    // ---- end Slice 9a retrieval/reflex ----

    // ---- Slice 9b memory/night/backup ----
    // Night Mind DAG (local_jobs via JobRunner), memory browser (undoable memory.archive.set events),
    // Morning Pack (device-local) + dead-man lite pack, encrypted backup + restore drill (Desk NightBackup).

    private var nightRunnerRef: NightMindRunner? = null
    private var memoryServiceRef: MemoryService? = null
    private var morningPackRef: MorningPackBuilder? = null
    private var nightWatcherStarted = false
    private var dayReviewRef: com.vaultflow.shared.night.DayReviewService? = null // Day review (night-day-review)

    /** Day review service (built with the Night parts; works on every device, Night Mind or not). */
    /**
     * Day review inputs from the other lanes unless a caller passed its own: tracked sleep (health_records,
     * screen-off or Health Connect nights) and learned laptop-vs-plan alignment (work.activity buckets).
     */
    private fun defaultDayReviewSources(db: VaultFlowDatabase, store: EventStore): com.vaultflow.shared.night.DayReviewSources {
        val given = dayReviewSources
        val sleepRepo = com.vaultflow.shared.sleep.SleepReadModel(db)
        val align = com.vaultflow.shared.engines.WorkAlignmentService(db, store, clockNowMs)
        return com.vaultflow.shared.night.DayReviewSources(
            sleep = given.sleep ?: com.vaultflow.shared.night.DayReviewSleepSource { day, _ -> sleepRepo.night(day)?.asleepMin },
            alignment = if (given.alignment !== com.vaultflow.shared.night.NoAlignmentSource) given.alignment
            else com.vaultflow.shared.night.DayReviewAlignmentSource { day, _ -> runCatching { align.forDay(day.toString()).alignedPct }.getOrNull() },
        )
    }

    internal suspend fun dayReview(): com.vaultflow.shared.night.DayReviewService {
        nightParts()
        return stateMutex.withLock { checkNotNull(dayReviewRef) }
    }

    private suspend fun nightParts(): Triple<NightMindRunner, MemoryService, MorningPackBuilder> {
        val r = awaitReady()
        return stateMutex.withLock {
            val review = dayReviewRef ?: com.vaultflow.shared.night.DayReviewService(
                r.database, r.eventStore, dayPlanService, clockNowMs, defaultDayReviewSources(r.database, r.eventStore),
            ).also { dayReviewRef = it } // Day review (night-day-review)
            val runner = nightRunnerRef ?: NightMindRunner(
                r.database, r.eventStore, brain?.reader ?: UnconfiguredReader(), effectiveNightWiring(), nodeId, clockNowMs,
                dayReview = review,
            ).also { nightRunnerRef = it }
            val mem = memoryServiceRef ?: MemoryService(r.database, r.eventStore).also { memoryServiceRef = it }
            val packs = morningPackRef ?: MorningPackBuilder(r.database).also { morningPackRef = it }
            Triple(runner, mem, packs)
        }
    }

    /** Platform pieces + the runtime's own Slice 9a embedder (step C) and Reflex trainer (step G). */
    private fun effectiveNightWiring(): NightWiring {
        val w = night ?: NightWiring()
        return NightWiring(
            backup = w.backup,
            embedder = if (w.embedder === NotInstalledEmbedder) RuntimeNightEmbedder() else w.embedder,
            reflexTrainer = if (w.reflexTrainer === NotInstalledReflexTrainer) RuntimeNightReflexTrainer() else w.reflexTrainer,
            brainSession = w.brainSession,
            autoWindow = w.autoWindow,
            syncNow = w.syncNow ?: { reason -> syncNow(reason) }, // Slice 7b (in-app sync block)
            selfUpdate = w.selfUpdate ?: RuntimeNightSelfUpdate(), // Slice 9c (steps F + H)
        )
    }

    /**
     * Steps F + H over the real Slice 9c entry points ([judgeRecentRuns], [runBrainGates],
     * [advanceBrainStages]). `null` only when the self-update service cannot be built yet (no planner
     * interpreter): the night reports that step `unavailable`. Errors inside the 9c code propagate (the
     * job fails, never "done").
     */
    private inner class RuntimeNightSelfUpdate : NightSelfUpdate {
        private suspend fun svcOrNull(): SelfUpdateService? =
            try {
                selfUpdateService()
            } catch (e: IllegalStateException) {
                null
            }

        private fun needsLlm(v: BrainVersion) = v.artifact is PromptArtifact || v.artifact is FewShotArtifact

        private fun pending(svc: SelfUpdateService): List<BrainVersion> =
            svc.versions().filter { it.stage == VersionStage.CANDIDATE && it.node == nodeId && it.evalReport == null }
                .sortedBy { it.createdAt }

        override suspend fun judge(sinceMs: Long): NightJudgeResult? {
            svcOrNull() ?: return null
            val out = judgeRecentRuns(sinceMs)
            val few = out.fewShot
            val fewCode = when (few) {
                is ProposeResult.Proposed -> "proposed"
                is ProposeResult.Refused -> "refused:${few.code}"
                null -> "none"
            }
            val ids = listOfNotNull((few as? ProposeResult.Proposed)?.versionId) + out.nudgedReflexVersions
            return NightJudgeResult(
                judged = out.verdict.judged, rejectedRuns = out.verdict.rejectedRuns, undoneRuns = out.verdict.undoneRuns,
                fewShot = fewCode, candidates = ids, reflexNudges = out.nudgedReflexVersions.size,
            )
        }

        override suspend fun pendingGates(): NightPendingGates? {
            val svc = svcOrNull() ?: return null
            val p = pending(svc)
            return NightPendingGates(needLlm = p.count { needsLlm(it) }, noLlm = p.count { !needsLlm(it) })
        }

        override suspend fun evalGates(nowMs: Long, llmUsable: Boolean): NightGatesResult? {
            val svc = svcOrNull() ?: return null
            val plannerOk = llmUsable && brain?.planner != null
            val p = pending(svc)
            val held = if (plannerOk) 0 else p.count { needsLlm(it) }
            val reports = p.filter { plannerOk || !needsLlm(it) }.mapNotNull { v -> runBrainGates(v.id)?.let { v.id to it } }
            val moved = advanceBrainStages(nowMs)
            return NightGatesResult(
                gated = reports.size, passed = reports.count { it.second.pass }, blocked = reports.count { !it.second.pass },
                heldNoLlm = held, reports = reports.map { "${it.first}:${it.second.code}" }, stageChanges = moved,
            )
        }
    }

    /**
     * Step C over Slice 9a's [EmbeddingIndexer]. Unavailable without an embedder. If the embedder has a
     * control that is not READY, the night starts it for the step and stops it again afterwards
     * (only if the night started it), like the brain session for step D.
     */
    private inner class RuntimeNightEmbedder : NightEmbedder {
        override suspend fun embedPending(maxItems: Int): NightEmbedResult? {
            val w = retrieval ?: return null
            if (w.embedder == null) return null
            val control = w.control
            var startedHere = false
            if (control != null && control.status.value.state != EmbedderState.READY) {
                val s = runCatching { control.start() }.getOrNull()
                if (s?.state != EmbedderState.READY) {
                    val pending = indexReport(0).pending
                    return NightEmbedResult(0, pending, "${s?.state ?: "start_error"}:${s?.detail ?: ""}", notReady = true)
                }
                startedHere = true
            }
            try {
                val rep = indexReport(maxItems)
                return NightEmbedResult(rep.embedded, rep.pending, rep.failure, notReady = rep.failure == "no_embedder")
            } finally {
                if (startedHere) runCatching { control?.stop() }
            }
        }
    }

    /** Step G over Slice 9a's [ReflexTrainer] (always present: seed + USER labels from the event log). */
    private inner class RuntimeNightReflexTrainer : NightReflexTrainer {
        override suspend fun trainAll(): String {
            val rep = trainReflex()
            val heads = rep.heads.joinToString(", ") { h ->
                "${h.head} v${h.version} acc ${(h.metrics.validationAccuracy * 100).toInt()}%"
            }
            return "trained ${rep.heads.size} head(s) [$heads]; seed ${rep.seedExamples}, user labels ${rep.userLabels}, negatives ${rep.negatives}"
        }
    }

    /** Day review: a night message in the UI language (VfStrings). */
    private fun nightText(key: RS): String = com.vaultflow.shared.ui.i18n.VfStrings.get(key, com.vaultflow.shared.ui.i18n.UiLang.fromCode(_uiState.value.language))

    private fun showNightMessage(text: String?) {
        _uiState.update { it.copy(night = it.night.copy(message = text)) }
    }

    /** "Goodnight" button, `/goodnight`, or the night-window watcher. Same day twice = no-op unless [force]. */
    suspend fun goodnight(force: Boolean = false, trigger: String = NightMindRunner.TRIGGER_GOODNIGHT): GoodnightResult? =
        withContext(ioDispatcher) {
            if (night == null) {
                // Day review (night-day-review): a device without Night Mind (the phone) still reviews the day and
                // drafts tomorrow on Goodnight; the laptop's overnight run does the rest.
                _uiState.update { it.copy(night = it.night.copy(running = true, message = null)) }
                val out = try {
                    runCatching { dayReview().reviewAndPlan(NightWindow.nightDay(clockNowMs()), NightMindRunner.TRIGGER_GOODNIGHT, force) }.getOrNull()
                } finally {
                    _uiState.update { it.copy(night = it.night.copy(running = false)) }
                }
                showNightMessage(nightText(if (out == null) RS.REV_MSG_FAILED else if (out.draft is com.vaultflow.shared.night.NightDraftOutcome.Proposed) RS.REV_MSG_REVIEWED else RS.REV_MSG_REVIEWED_ONLY))
                refreshStateAwait()
                return@withContext null
            }
            _uiState.update { it.copy(night = it.night.copy(running = true, message = null)) }
            val out = try {
                nightParts().first.goodnight(trigger, force)
            } finally {
                _uiState.update { it.copy(night = it.night.copy(running = false)) }
            }
            showNightMessage(
                when (out) {
                    is GoodnightResult.Ran -> when (out.run.status) {
                        "ok" -> nightText(RS.REV_MSG_NIGHT_OK)
                        "failed" -> nightText(RS.REV_MSG_NIGHT_FAILED)
                        else -> nightText(RS.REV_MSG_NIGHT_PARTIAL)
                    }
                    is GoodnightResult.AlreadyRan -> nightText(RS.REV_MSG_ALREADY)
                },
            )
            refreshStateAwait()
            out
        }

    /** Crash-resume of unfinished night runs + dead-man lite pack, then (Desk) the window watcher. */
    private fun startNightServices() {
        scope.launch {
            runCatching { nightParts().third.ensureDeadMan(clockNowMs()) }
            if (night != null) runCatching { nightParts().first.resumeUnfinished() }
            runCatching { dayReview().catchUp(clockNowMs()) } // Day review: first open after 04:00 with yesterday unreviewed
            refreshStateAwait()
        }
        if (night?.autoWindow != true || nightWatcherStarted) return
        nightWatcherStarted = true
        scope.launch {
            while (true) {
                delay(NIGHT_WATCH_MS)
                val now = clockNowMs()
                runCatching {
                    val (runner, _, packs) = nightParts()
                    if (packs.ensureDeadMan(now)) refreshStateAwait()
                    val ran = runner.latest()?.day == NightWindow.nightDay(now).toString()
                    if (NightWindow.isInWindow(now) && !ran) goodnight(force = false, trigger = NightMindRunner.TRIGGER_WINDOW)
                    else if (!NightWindow.isInWindow(now) && dayReview().catchUp(now)) refreshStateAwait() // Day review catch-up
                }
            }
        }
    }

    suspend fun dismissMorningPack() = withContext(ioDispatcher) {
        nightParts().third.dismiss(IstTime.toLocalDateTime(clockNowMs()).date, clockNowMs())
        refreshStateAwait()
    }

    suspend fun setFactArchived(factId: String, archived: Boolean): PlanEditResult =
        memoryEdit(if (archived) "Archived fact" else "Restored fact") { it.setArchived(MEMORY_TARGET_FACT, factId, archived) }

    suspend fun setEpisodeArchived(episodeId: String, archived: Boolean): PlanEditResult =
        memoryEdit(if (archived) "Archived episode" else "Restored episode") { it.setArchived(MEMORY_TARGET_EPISODE, episodeId, archived) }

    private suspend fun memoryEdit(label: String, action: suspend (MemoryService) -> PlanEditResult): PlanEditResult =
        withContext(ioDispatcher) {
            val out = action(nightParts().second)
            when (out) {
                is PlanEditResult.Applied -> _uiState.update { it.copy(night = it.night.copy(undo = PlanUndoPrompt(out.eventId, label), message = null)) }
                is PlanEditResult.Rejected -> showNightMessage(out.reason)
            }
            refreshStateAwait()
            out
        }

    suspend fun undoNight(prompt: PlanUndoPrompt): PlanEditResult = withContext(ioDispatcher) {
        val out = planService().undo(prompt.eventId)
        _uiState.update { it.copy(night = it.night.copy(undo = null)) }
        if (out is PlanEditResult.Rejected) showNightMessage(out.reason)
        refreshStateAwait()
        out
    }

    suspend fun runBackupNow(): BackupInfo? = withContext(ioDispatcher) {
        val backup = night?.backup ?: return@withContext null.also { showNightMessage("Backup is not available on this device.") }
        awaitReady()
        val now = clockNowMs()
        val info = runCatching { backup.backup(IstTime.toLocalDateTime(now).date.toString(), now) }
            .onFailure { showNightMessage("Backup failed: ${it::class.simpleName}") }.getOrNull()
        if (info != null) showNightMessage("Backup written: ${info.size} bytes")
        refreshStateAwait()
        info
    }

    suspend fun runRestoreDrill(backupId: String?): DrillReport? = withContext(ioDispatcher) {
        val backup = night?.backup ?: return@withContext null.also { showNightMessage("Backup is not available on this device.") }
        awaitReady()
        val rep = runCatching { backup.restoreDrill(backupId, clockNowMs()) }
            .onFailure { showNightMessage("Restore drill error: ${it::class.simpleName}") }.getOrNull()
        if (rep != null) showNightMessage(if (rep.ok) "Restore drill OK: ${rep.detail}" else "Restore drill FAILED: ${rep.detail}")
        refreshStateAwait()
        rep
    }

    suspend fun revealRecoveryKey(show: Boolean) = withContext(ioDispatcher) {
        val text = if (show) runCatching { night?.backup?.revealIdentity() }.getOrNull() else null
        _uiState.update { it.copy(night = it.night.copy(revealedIdentity = text)) }
    }

    private suspend fun nightUiState(prev: NightUiState): Pair<NightUiState, MorningPackUiModel?> {
        if (stateMutex.withLock { readyState } == null) return prev to null
        val (runner, mem, packs) = nightParts()
        val backup = night?.backup
        val key = backup?.let { runCatching { it.recoveryKey() }.getOrNull() }
        val ui = prev.copy(
            available = night != null,
            lastRun = runner.latest(),
            backupAvailable = backup != null,
            backups = backup?.let { b -> runCatching { b.list() }.getOrDefault(emptyList()) }.orEmpty().map {
                BackupUiModel(it.id, it.file, it.day, it.createdAt, it.size, it.drillStatus, it.drillAt, it.drillDetail)
            },
            recoveryRecipient = key?.recipient,
            identityPath = key?.identityPath,
            episodes = mem.episodes(),
            facts = mem.facts(),
        )
        val nowMs = clockNowMs()
        // Day review (night-day-review): hero ring, bento stats, 7-day bars, What slipped, tomorrow's draft.
        val rv = runCatching { com.vaultflow.shared.ui.DayReviewState.build(stateMutex.withLock { readyState }!!.database, dayReview(), nowMs) }.getOrNull()
        val ui2 = if (rv == null) ui else ui.copy(review = rv.review, reviewWeek = rv.week, tomorrow = rv.tomorrow)
        val pack = packs.load(IstTime.toLocalDateTime(nowMs).date, nowMs) // QA §4: live plan section
            ?.takeIf { !it.dismissed }
            ?.let { MorningPackUiModel(it.day, it.kind, it.builtAt, it.entries) }
        return ui2 to pack
    }

    private companion object {
        const val NIGHT_WATCH_MS = 60_000L
        /** Vault tab shows at most this many open ClarifyCards (QA perf: was every card, one lookup each). */
        const val CLARIFY_UI_LIMIT = 20L
    }

    // ---- end Slice 9b memory/night/backup ----
    // ---- H2 guardian ----
    // Capture dead letter (work that throws is never lost), clock-skew quarantine Accept / Discard and
    // "Trust clock" (audit #9), Guardian ports / attach / UI publish, semantic degrade, uncaught-exception code.
    // Writes here are device-local (`local_*`) or go through EventStore; codes only, never content in logs.

    /** Only used when the DB itself refused the dead letter (e.g. DB broken): kept in memory, never logged. */
    private val memoryDeadLetters = mutableListOf<PendingCapture>()
    private var guardianEngine: GuardianEngine? = null
    private var leaveSafeModeHook: (() -> Unit)? = null
    private var semanticDegraded = false

    /** Last exception that reached the runtime scope's handler (class name only). */
    var lastUncaughtCode: String? = null
        private set

    private fun recordUncaught(t: Throwable) {
        lastUncaughtCode = "uncaught:${t::class.simpleName}"
    }

    private suspend fun hasDeadLetter(itemId: Id): Boolean =
        stateMutex.withLock { memoryDeadLetters.any { it.itemId == itemId } } ||
            (stateMutex.withLock { readyState }?.database?.guardianQueries?.selectDeadLetters()?.executeAsList()?.any { it.item_id == itemId.value } ?: false)

    private suspend fun clearDeadLetter(itemId: Id) {
        stateMutex.withLock { readyState }?.database?.guardianQueries?.deleteDeadLetter(itemId.value)
        stateMutex.withLock { memoryDeadLetters.removeAll { it.itemId == itemId } }
    }

    private suspend fun recordDeadLetter(p: PendingCapture, t: Throwable) {
        val code = "persist_failed:${t::class.simpleName}"
        val db = stateMutex.withLock { readyState }?.database
        val stored = db != null && try {
            db.guardianQueries.upsertDeadLetter(
                item_id = p.itemId.value,
                capture_id = p.captureId.value,
                raw = p.raw,
                source = p.source,
                caps = EventCodec.encodeCaps(p.caps),
                captured_at = p.capturedAtMs,
                last_err = code,
                failed_at = clockNowMs(),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!stored) stateMutex.withLock { if (memoryDeadLetters.none { it.itemId == p.itemId }) memoryDeadLetters += p }
    }

    /**
     * "1 capture failed — Retry": re-runs every dead-lettered capture through the normal capture path with
     * its original ids (one transaction each, so a retry never duplicates a capture that already landed).
     * Returns how many are still failing.
     */
    suspend fun retryDeadLetters(): Int = withContext(ioDispatcher) {
        val r = awaitReady()
        val handler = stateMutex.withLock { checkNotNull(captureHandler) }
        val g = r.database.guardianQueries
        val stored = g.selectDeadLetters().executeAsList().map {
            PendingCapture(Id(it.capture_id), Id(it.item_id), it.raw, it.raw, "task", null, false, it.source, EventCodec.decodeCaps(it.caps), it.captured_at)
        }
        val inMemory = stateMutex.withLock { memoryDeadLetters.toList() }
        var failing = 0
        var landed = 0
        for (p in (stored + inMemory).distinctBy { it.itemId }) {
            if (stateMutex.withLock { inFlightCaptures.containsKey(p.itemId.value) }) { failing++; continue } // flush owns it now
            val alreadyLanded = g.selectEventsForEntity(EventStore.ENTITY_ITEM, p.itemId.value).executeAsList().isNotEmpty()
            val ok = alreadyLanded || try {
                beforePersistHook?.invoke()
                val res = handler.capture(raw = p.raw, source = p.source, captureId = p.captureId, itemId = p.itemId, caps = p.caps)
                if (res.scheduledReminderId != null && res.scheduledFireAt != null) {
                    onReminderScheduled?.invoke(res.scheduledReminderId.value, res.scheduledFireAt)
                }
                landed++
                true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                recordDeadLetter(p, t)
                false
            }
            if (ok) {
                g.deleteDeadLetter(p.itemId.value)
                stateMutex.withLock {
                    memoryDeadLetters.removeAll { it.itemId == p.itemId }
                    pendingQueue.removeAll { it.itemId == p.itemId } // landed via Retry: the auto re-queue must not capture it twice
                }
            } else {
                failing++
            }
        }
        if (landed > 0) scheduleIndexing()
        refreshStateAwait()
        failing
    }

    /** Audit #9 resolve path: apply the held events of [node] anyway (owner confirmed). */
    suspend fun acceptQuarantine(node: String): QuarantineResolution = withContext(ioDispatcher) {
        val out = awaitReady().eventStore.acceptQuarantined(node)
        refreshStateAwait()
        out
    }

    /** Audit #9 resolve path: drop the held copies and re-check on the next sync. */
    suspend fun discardQuarantine(node: String): QuarantineResolution = withContext(ioDispatcher) {
        val out = awaitReady().eventStore.discardQuarantined(node)
        refreshStateAwait()
        out
    }

    /** Audit #9: owner says the system clock is right; the clock-jump guard re-anchors to it. */
    suspend fun trustLocalClock() = withContext(ioDispatcher) {
        awaitReady().eventStore.trustLocalClock()
        refreshStateAwait()
    }

    /** Composition root hands its Guardian over so UI intents (Run checks, Repair) reach it. */
    fun attachGuardian(engine: GuardianEngine, onLeaveSafeMode: (() -> Unit)? = null) {
        guardianEngine = engine
        leaveSafeModeHook = onLeaveSafeMode
        _uiState.update { it.copy(guardian = engine.state.value) }
    }

    /** Guardian's StateFlow → the shared UI state (called by the engine's `onState`). */
    fun publishGuardian(state: GuardianUiState) {
        _uiState.update { it.copy(guardian = state) }
    }

    suspend fun guardianRunChecks(deep: Boolean) {
        val engine = guardianEngine ?: return
        engine.runCycle(if (deep) "manual_deep" else "manual", deep = deep, probesNow = true)
        refreshStateAwait()
    }

    suspend fun guardianRepair(incidentId: String) {
        val engine = guardianEngine ?: return
        engine.repair(incidentId)
        refreshStateAwait()
    }

    fun noteGuardian(message: String) {
        guardianEngine?.note(message) ?: _uiState.update { it.copy(guardian = it.guardian.copy(message = message)) }
    }

    fun leaveSafeModeNextStart() {
        leaveSafeModeHook?.invoke()
        guardianEngine?.note("Normal start on next launch. Quit and reopen ${com.vaultflow.shared.AppBrand.NAME}.")
    }

    private var brainDegraded = false

    /** Brain offline mode: Ask answers "Local model not running" at once instead of waiting on timeouts. */
    fun setBrainDegraded(degraded: Boolean) {
        brainDegraded = degraded
    }

    /** Retrieval falls back to keyword + graph while the embedder is degraded. */
    fun setSemanticDegraded(degraded: Boolean) {
        semanticDegraded = degraded
        refreshState()
    }

    /** The only runtime surface Guardian may use: existing safe paths. */
    fun guardianPorts(): GuardianCorePorts = object : GuardianCorePorts {
        override val deviceAffinity: String = this@VaultFlowRuntime.deviceAffinity

        override suspend fun database(): VaultFlowDatabase = awaitReady().database

        override suspend fun retryDeadLetters(): Int = this@VaultFlowRuntime.retryDeadLetters()

        override suspend fun expireStaleApprovals(): Int = this@VaultFlowRuntime.expireStaleApprovals()

        override suspend fun rebuildFts() {
            awaitReady().eventStore.rebuildFts()
            refreshStateAwait()
        }

        override suspend fun rebuildProjections() {
            awaitReady().eventStore.rebuildProjections()
            refreshStateAwait()
        }

        override fun setSemanticDegraded(degraded: Boolean) = this@VaultFlowRuntime.setSemanticDegraded(degraded)

        override fun backupStatus(): String? {
            val b = night?.backup ?: return null
            val ok = runCatching { b.list() }.getOrDefault(emptyList()).firstOrNull { it.drillStatus == "ok" }
            return if (ok == null) "no_verified_backup" else "verified:${ok.id}"
        }
    }

    private suspend fun readH2State(ready: DbState.Ready?): Pair<List<DeadLetterUi>, List<QuarantineUi>> {
        val nowMs = clockNowMs()
        val g = ready?.database?.guardianQueries
        val stored = g?.selectDeadLetters()?.executeAsList().orEmpty().map {
            DeadLetterUi(it.item_id, it.raw.take(60), it.attempts.toInt(), it.last_err)
        }
        val mem = stateMutex.withLock { memoryDeadLetters.toList() }.map { DeadLetterUi(it.itemId.value, it.raw.take(60), 1, "db_unavailable") }
        val quarantine = g?.summarizeQuarantine()?.executeAsList().orEmpty().map {
            QuarantineUi(it.node, it.held.toInt(), (it.max_wall - nowMs).coerceAtLeast(0L) / 60_000L)
        }
        return (stored + mem).distinctBy { it.itemId } to quarantine
    }

    // ---- end H2 guardian ----

    // ---- Slice 9c self-update ----
    private var selfUpdateSvc: SelfUpdateService? = null

    /** The self-updating brain (ARCHITECTURE §15), built lazily on the opened DB. */
    suspend fun selfUpdateService(): SelfUpdateService {
        val ready = awaitReady()
        val p = parts()
        var created = false
        val svc = stateMutex.withLock {
            selfUpdateSvc ?: run {
                val interp = checkNotNull(planInterpreter)
                val latency = selfUpdate?.latencyClock ?: clockNowMs
                val runner = EvalRunner(ready.database, latency, selfUpdate?.sandboxFactory, p.trainer)
                created = true
                SelfUpdateService(
                    database = ready.database, store = ready.eventStore, node = nodeId, clockNowMs = clockNowMs,
                    latencyClock = latency, runner = runner, plannerProvider = { brain?.planner },
                    contextProvider = { interp.plannerContext() }, trainer = p.trainer, classifier = p.classifier,
                    config = selfUpdate?.config ?: SelfUpdateConfig(),
                ).also { selfUpdateSvc = it }
            }
        }
        if (created) {
            svc.applyReflexOverlays()
            selfUpdate?.autoAdvanceEveryMs?.let { period ->
                scope.launch {
                    while (true) {
                        runCatching { advanceBrainStages(clockNowMs()) }
                        delay(period)
                    }
                }
            }
        }
        return svc
    }

    private suspend fun selfUpdatePlanner(base: Planner, request: String): Pair<Planner, String> =
        runCatching { selfUpdateService().plannerFor(base, request) }.getOrElse { base to SelfUpdateService.LEGACY_SKILL_VER }

    private suspend fun selfUpdateAfterRun(base: Planner, request: String, result: AgentRunResult) {
        runCatching { selfUpdateService().afterRun(base, request, result.runId.value, runShadow = !result.plannerUnavailable) }
    }

    /** Night Mind "H" entry point (9b): all gates for one candidate (holds the single LLM slot). */
    suspend fun runBrainGates(candidateId: String): EvalReport? {
        val svc = selfUpdateService()
        val r = brainMutex.withLock { svc.runGates(candidateId) }
        refreshStateAwait()
        return r
    }

    /** Night Mind "H" entry point (9b): shadow → canary → promote → monitor / auto-rollback. */
    suspend fun advanceBrainStages(nowMs: Long): List<String> {
        val out = selfUpdateService().advanceStages(nowMs)
        if (out.isNotEmpty()) refreshStateAwait()
        return out
    }

    /** Desk "Run eval gates now": gates for every pending candidate, then advance stages. */
    suspend fun runEvalGatesNow(): List<Pair<String, EvalReport>> {
        val svc = selfUpdateService()
        updateBrainUpdates { it.copy(running = true, message = null) }
        try {
            val ran = brainMutex.withLock { svc.runPendingGates() }
            val moved = svc.advanceStages(clockNowMs())
            val pass = ran.count { it.second.pass }
            updateBrainUpdates {
                it.copy(message = "Eval gates: ${ran.size} candidate(s), $pass passed, ${ran.size - pass} blocked; ${moved.size} stage change(s).")
            }
            return ran
        } finally {
            updateBrainUpdates { it.copy(running = false) }
            refreshStateAwait()
        }
    }

    /** Night Mind "F" (Judge): structural traces only → few-shot candidate (needs approval) + Reflex nudges. */
    suspend fun judgeRecentRuns(sinceMs: Long = clockNowMs() - SelfUpdateConfig.DAY_MS): SelfUpdateService.JudgeOutcome {
        val out = selfUpdateService().judgeAndPropose(sinceMs)
        val few = when (val f = out.fewShot) {
            is ProposeResult.Proposed -> "few-shot candidate proposed"
            is ProposeResult.Refused -> "few-shot refused (${f.code})"
            null -> "no few-shot candidate"
        }
        updateBrainUpdates { it.copy(message = "Judge: ${out.verdict.judged} run(s); $few; ${out.nudgedReflexVersions.size} Reflex nudge(s).") }
        refreshStateAwait()
        return out
    }

    suspend fun approveBrainVersion(versionId: String): Boolean = selfUpdateService().approve(versionId).also { refreshStateAwait() }

    suspend fun rejectBrainVersion(versionId: String): Boolean = selfUpdateService().reject(versionId).also { refreshStateAwait() }

    suspend fun rollbackBrainToPrevious(componentCode: String, key: String): Boolean {
        val c = BrainComponent.of(componentCode) ?: return false
        val ok = selfUpdateService().rollbackToPrevious(c, key)
        updateBrainUpdates { it.copy(message = if (ok) "Rolled back $componentCode/$key to the previous version." else "Nothing to roll back.") }
        refreshStateAwait()
        return ok
    }

    suspend fun startPromptEdit() {
        val current = selfUpdateService().activePromptSet().instructions
        updateBrainUpdates { it.copy(editingPrompt = true, promptDraft = current) }
    }

    /** Owner-edited prompt → candidate (approval card after gates; it never serves before both). */
    suspend fun proposePromptDraft(): ProposeResult {
        val draft = _uiState.value.brainUpdates.promptDraft
        val out = selfUpdateService().proposePrompt(draft, "owner_edit")
        updateBrainUpdates {
            when (out) {
                is ProposeResult.Proposed -> it.copy(editingPrompt = false, promptDraft = "", message = "Prompt candidate proposed. Run eval gates now.")
                is ProposeResult.Refused -> it.copy(message = "Prompt not proposed (${out.code}).")
            }
        }
        refreshStateAwait()
        return out
    }

    private fun updateBrainUpdates(transform: (BrainUpdatesUiState) -> BrainUpdatesUiState) {
        _uiState.update { it.copy(brainUpdates = transform(it.brainUpdates)) }
    }

    private suspend fun refreshBrainUpdatesState() {
        val ready = stateMutex.withLock { readyState?.takeIf { retrievalParts != null && planInterpreter != null } } ?: return
        val svc = selfUpdateService()
        val history = ready.database.selfUpdateQueries.selectStageHistoryNewestFirst(20).executeAsList()
            .map { StageHistoryUi(it.version_id.takeLast(12), it.from_stage, it.to_stage, it.reason, it.at) }
        val next = BrainUpdatesReadModel.build(svc, nodeId, history, _uiState.value.brainUpdates)
        _uiState.update { it.copy(brainUpdates = next.copy(running = it.brainUpdates.running, message = it.brainUpdates.message, editingPrompt = it.brainUpdates.editingPrompt, promptDraft = it.brainUpdates.promptDraft)) }
    }
    // ---- end Slice 9c self-update ----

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

    /** Settings → Language: one Undoable `profile.set` (USER), then a refresh so every screen re-renders. */
    suspend fun setLanguage(code: String): com.vaultflow.shared.onboarding.OnboardingResult = withContext(ioDispatcher) {
        val r = awaitReady()
        com.vaultflow.shared.onboarding.OnboardingService(r.database, r.eventStore, clockNowMs).setLanguage(code)
            .also { refreshStateAwait() }
    }

    private val refreshMutex = Mutex()
    private var staleReplanRunning = false
    private var refreshTicket = 0L
    private var refreshDoneTicket = 0L

    /**
     * Audit #13: single-flight, coalescing refresh. Overlapping callers never publish out of order: runs are
     * serialized, and a caller whose request is already covered by a run that STARTED after it returns at once.
     * The latest read always publishes last.
     */
    suspend fun refreshStateAwait() = withContext(ioDispatcher) {
        val ticket = stateMutex.withLock { ++refreshTicket }
        refreshMutex.withLock {
            if (refreshDoneTicket >= ticket) return@withLock
            val covers = stateMutex.withLock { refreshTicket }
            refreshStateOnce()
            refreshDoneTicket = covers
        }
    }

    private suspend fun refreshStateOnce() {
        val nowMs = clockNowMs()
        val (ready, pendingCopy) = stateMutex.withLock {
            readyState to pendingQueue.filter { !it.cancelled }.toList()
        }
        // P0-1: archived tasks leave Now / Inbox (Vault search still finds them).
        val persistedItemsRaw = ready?.database?.vaultFlowQueries?.selectActiveItems()?.executeAsList().orEmpty()
            .filter { it.status != com.vaultflow.shared.events.STATUS_ARCHIVED }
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
                status = row.status,
                priority = row.priority.toInt(),
                energy = row.energy?.toInt(),
                estimateMin = row.estimate_min?.toInt(),
                projectId = row.project_id,
                area = row.area,
                sensitivity = row.sensitivity,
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
        val cards = ready?.database?.vaultFlowQueries?.selectActiveCards()?.executeAsList().orEmpty()
            .map { c -> CardUiModel(c.id, c.kind, c.ref, c.severity, c.created_at) }
        val warnings = ready?.database?.vaultFlowQueries?.selectActiveWarnings()?.executeAsList().orEmpty()
            .map { w -> WarningUiModel(w.id, w.kind, w.scope, w.severity, w.message_code, w.created_at) }

        val planSvc = stateMutex.withLock { dayPlanService }
        val planView = planSvc?.view(nowMs)
        // laptop-bugfixes: an item deleted / archived / done since the last proposal (Remove test data, an approved
        // archive, a synced delete) re-plans today once, so the stored "Not today" list is rewritten too.
        if (planSvc != null && !staleReplanRunning && planSvc.notTodayIsStale(nowMs)) {
            staleReplanRunning = true
            scope.launch {
                try { runCatching { replanToday(DayPlanService.TRIGGER_ITEMS_CHANGED) } } finally { staleReplanRunning = false }
            }
        }
        // QA §3: Now = ranked + capped; Inbox keeps every item.
        val now = NowRanking.rank(allItems, planView?.blocks.orEmpty().map { NowBlock(it.itemId, it.startAtMs, it.endAtMs) }, nowMs)
        val askModel = stateMutex.withLock { askReadModel }
        val askApprovals = askModel?.approvalCards(nowMs)
        val askHistory = askModel?.history()
        val askRelayThread = ready?.let { r -> runCatching { askRelayFor(r).thread() }.getOrNull() } // Ask relay
        val goalsView = goalsServiceOrNull()?.view(nowMs) // Slice 5a
        val (nightUi, pack) = nightUiState(_uiState.value.night) // Slice 9b
        val h2 = readH2State(ready) // H2
        val guideUi = stateMutex.withLock { guideServiceRef }?.let { g -> runCatching { g.uiState(nowMs, _uiState.value.guide) }.getOrNull() } // GUIDE
        val profile = ready?.database?.let { db -> runCatching { com.vaultflow.shared.onboarding.UserProfileReader(db).read() }.getOrNull() }
        val language = profile?.language // UI language
        val displayName = profile?.displayName?.trim() // Now greeting (optional)
        refreshPublishHook?.invoke() // audit #13 test seam

        _uiState.update { state ->
            state.copy(
                dbReady = ready != null,
                language = language ?: state.language,
                displayName = displayName ?: state.displayName,
                nowItems = now.items,
                nowMoreCount = now.moreCount,
                inboxItems = allItems,
                cards = cards,
                warnings = if (ready == null) state.warnings else warnings, // keep "Couldn't open your vault" until it opens
                plan = if (planView == null) state.plan else state.plan.copy(
                    day = planView.day,
                    dayStartMs = planView.dayStartMs,
                    dayEndMs = planView.dayEndMs,
                    blocks = planView.blocks.map {
                        PlanBlockUiModel(it.id, it.itemId, it.title, it.startAtMs, it.endAtMs, it.locked, it.kind, it.status, it.skips, it.overdue)
                    },
                    fixedEvents = planView.fixedEvents.map { FixedEventUiModel(it.id, it.title, it.startAtMs, it.endAtMs) },
                    notToday = planView.notToday.map { NotTodayUiModel(it.itemId, it.title, it.reason) },
                    latestEnergy = planView.latestEnergy,
                    hasPlan = planView.hasPlan,
                ),
                ask = state.ask.copy(
                    approvals = askApprovals ?: state.ask.approvals,
                    history = askHistory ?: state.ask.history,
                    relay = askRelayThread ?: state.ask.relay, // Ask relay
                ),
                goals = goalsView?.toUi()?.let { g -> ready?.database?.let { db -> com.vaultflow.shared.sleep.SleepGoals.withMeasures(g, db, nowMs) } ?: g }?.copy(message = state.goals.message) ?: state.goals, // sleep goal = tracked nights
                night = nightUi.copy(running = state.night.running, message = state.night.message, undo = state.night.undo, revealedIdentity = state.night.revealedIdentity), // Slice 9b
                morningPack = pack,
                deadLetters = h2.first, // H2
                quarantine = h2.second, // H2 / audit #9
                guide = guideUi?.let { gu ->
                    gu.copy(
                        message = state.guide.message, undoSagaId = state.guide.undoSagaId, stuckOpen = state.guide.stuckOpen,
                        closeDayOpen = gu.closeDayOpen,
                    )
                } ?: state.guide, // GUIDE
            )
        }
        refreshVaultState() // Slice 9a
        refreshBrainUpdatesState() // Slice 9c
        refreshBrainToolsState(nowMs) // Slice 8d
    }

    // ---- brain tools ----
    // Slice 8d: propose_plan drafts (Plan tab Accept / Reject / Undo), ask_user question card (answer = a new
    // USER request), EXTERNAL-local result messages. Every write goes through the services → EventStore.

    private var planDraftService: PlanDraftService? = null

    private fun publishQuestion(result: AgentRunResult) {
        val q = result.question
        _uiState.update {
            it.copy(
                ask = it.ask.copy(
                    question = q?.let { x -> AskQuestionUi(x.runId, x.request, x.question, x.options) },
                    questionAnswer = "",
                ),
            )
        }
    }

    /**
     * Continues an `ask_user` conversation: the owner's answer (USER provenance) plus the original request and the
     * question (both owner/planner text from USER-only context) form a NEW request through the normal Flow B path.
     */
    suspend fun answerQuestion(answer: String): AgentRunResult? {
        val q = _uiState.value.ask.question ?: return null
        val clean = answer.trim().take(AnswerLimits.MAX_ANSWER_CHARS)
        if (clean.isEmpty()) return null
        _uiState.update { it.copy(ask = it.ask.copy(question = null, questionAnswer = "")) }
        return runAgentRequest(AnswerLimits.followUp(q.request, q.question, clean))
    }

    suspend fun acceptPlanDraft(draftId: String): DraftResult = draftAction { it.accept(draftId) }.also { out ->
        if (out is DraftResult.Done) _uiState.update { it.copy(plan = it.plan.copy(acceptedDraftId = draftId)) }
    }

    suspend fun rejectPlanDraft(draftId: String): DraftResult = draftAction { it.reject(draftId) }

    suspend fun undoAcceptPlanDraft(draftId: String): DraftResult = draftAction { it.undoAccept(draftId) }.also { out ->
        if (out is DraftResult.Done) _uiState.update { it.copy(plan = it.plan.copy(acceptedDraftId = null)) }
    }

    private suspend fun draftAction(action: suspend (PlanDraftService) -> DraftResult): DraftResult = withContext(ioDispatcher) {
        awaitReady()
        val svc = stateMutex.withLock { checkNotNull(planDraftService) }
        val out = action(svc)
        val msg = when (out) {
            is DraftResult.Done -> null
            is DraftResult.Refused -> out.reason
        }
        showPlanMessage(msg)
        refreshStateAwait()
        out
    }

    private fun externalRunMessage(out: ApprovalOutcome.Committed): String? {
        if (out.externalRuns.isEmpty()) return null
        return out.externalRuns.joinToString("; ") { (id, r) ->
            when {
                r.timedOut -> "$id timed out (stopped)"
                r.exitCode != null -> "Ran $id: exit ${r.exitCode}"
                else -> "$id did not start (${r.error ?: "error"})"
            }
        }
    }

    private suspend fun refreshBrainToolsState(nowMs: Long) {
        val svc = stateMutex.withLock { planDraftService } ?: return
        val drafts = svc.openDrafts(nowMs).map { d ->
            PlanDraftUi(
                id = d.id,
                day = d.day,
                scope = d.scope,
                blocks = d.blocks.map { b -> PlanDraftBlockUi(b.title, b.kind, b.startAtMs, b.endAtMs) },
                supersededCount = d.supersededCount,
                notTodayCount = d.notTodayCount,
            )
        }
        _uiState.update { it.copy(plan = it.plan.copy(drafts = drafts)) }
    }

    /** Follow-up request text for an answered `ask_user` question. */
    object AnswerLimits {
        const val MAX_ANSWER_CHARS = 300

        fun followUp(request: String, question: String, answer: String): String =
            "$request\n(You asked: $question My answer: $answer)"
    }

    // ---- end brain tools ----

    // ---- GUIDE (docs/plans/guide-agentic.md) ----

    suspend fun guideService(): GuideService {
        awaitReady()
        return stateMutex.withLock { checkNotNull(guideServiceRef) }
    }

    /** Dashboard lane: daily work-life score. Null until the DB is open. */
    suspend fun workLifeSource(): WorkLifeScoreSource? = stateMutex.withLock { guideServiceRef }

    /**
     * Phone overnight day review (owner decision 2026-12-26, `NightReviewWorker`): the 23:30–05:00 window review of
     * tonight's day + tomorrow's draft, or the 04:00 catch-up. Idempotent per day (see [DayReviewService.autoTick]).
     */
    suspend fun nightReviewTick(): Boolean = withContext(ioDispatcher) {
        val did = dayReview().autoTick(clockNowMs())
        if (did) refreshStateAwait()
        did
    }

    /** Routines tick (Desk sensor loop, phone periodic worker, app start). Cards / drafts / queued approvals only. */
    suspend fun guideTick(sink: NudgeSink? = null): List<RoutineRun> = withContext(ioDispatcher) {
        val runs = guideService().tick(sink)
        if (runs.isNotEmpty()) refreshStateAwait()
        runs
    }

    suspend fun guideRunRoutine(routine: GuideRoutine, sink: NudgeSink? = null): RoutineRun? = withContext(ioDispatcher) {
        guideService().tick(sink, force = routine).firstOrNull().also { refreshStateAwait() }
    }

    /** Ask "what should I do now?" (3 languages): code-built reply from the guide; nothing is written. */
    private suspend fun guideAnswer(q: com.vaultflow.shared.guide.GuideQuestion, question: String? = null): AgentRunResult = withContext(ioDispatcher) {
        val t0 = clockNowMs()
        val g = guideService()
        val snap = g.snapshot(t0)
        val ranking = com.vaultflow.shared.guide.NextBestAction.rank(snap)
        val text = GuideAskRouter.reply(q, ranking, if (q.stuck) StuckPlan.build(snap, ranking) else null)
        val id = Id.uuidv7(t0)
        val result = AgentRunResult(
            runId = id, outcome = OUTCOME_GUIDE, trace = emptyList(), committedItemIds = emptyList(), queuedActionIds = emptyList(),
            deniedCount = 0, reply = text, latencyMs = clockNowMs() - t0,
        )
        _uiState.update {
            it.copy(
                ask = it.ask.copy(last = com.vaultflow.shared.ui.AskResultUi(id.value, OUTCOME_GUIDE, text, null, result.latencyMs, emptyList(), false, question = question), message = null),
                guide = it.guide.copy(stuckOpen = it.guide.stuckOpen || q.stuck),
            )
        }
        result
    }

    // ---- Ask relay ---- (proposed 2026-12-26, ARCHITECTURE §5 note: phone asks are answered by Desk over sync; same gates)

    private var askRelayRef: AskRelayService? = null
    private val askRelayKicks = Channel<Unit>(Channel.CONFLATED)
    private var askRelayStarted = false

    private suspend fun askRelayFor(ready: DbState.Ready): AskRelayService = stateMutex.withLock {
        askRelayRef ?: AskRelayService(ready.database, ready.eventStore, nodeId, clockNowMs).also { askRelayRef = it }
    }

    /** Phone (no local planner): records `ask.requested` and shows it in the Ask thread until the laptop answers. */
    private suspend fun relayAskToPeer(request: String): AgentRunResult {
        val ready = awaitReady()
        val id = withContext(ioDispatcher) { askRelayFor(ready).request(request) }
        _uiState.update { it.copy(ask = it.ask.copy(input = "", last = null, message = null)) }
        refreshStateAwait()
        return AgentRunResult(
            runId = id, outcome = AskRelayService.OUTCOME_RELAYED, trace = emptyList(), committedItemIds = emptyList(),
            queuedActionIds = emptyList(), deniedCount = 0, reply = com.vaultflow.shared.ui.AskRelayUi.SENT_TO_LAPTOP,
        )
    }

    /**
     * Desk: answers pending phone asks through the SAME brain path as Desk Ask (USER-only planner context →
     * Interpreter → Gates; effects commit or queue for approval). No-op without a configured local planner.
     */
    suspend fun answerRelayedAsks(): AskRelayService.Report {
        val wiring = brain ?: return AskRelayService.Report()
        if (wiring.planner is UnconfiguredPlanner) return AskRelayService.Report()
        val ready = awaitReady()
        val report = askRelayFor(ready).answerPending { text ->
            brainMutex.withLock {
                val live = wiring.takeUnless { brainDegraded }
                val base = live?.planner ?: UnconfiguredPlanner()
                val reader = live?.reader ?: UnconfiguredReader()
                val (planner, skillVer) = selfUpdatePlanner(base, text)
                val result = runAgentRequest(text, planner, reader, wiring.skill, skillVer)
                for ((rid, at) in result.scheduledReminders) onReminderScheduled?.invoke(rid, at)
                result
            }
        }
        if (report.total > 0) refreshStateAwait()
        return report
    }

    /** Desk composition root: answer relayed asks after every applied sync batch and every [pollMs] (restart retry). */
    fun startAskRelay(pollMs: Long = ASK_RELAY_POLL_MS) {
        val wiring = brain ?: return
        if (askRelayStarted || wiring.planner is UnconfiguredPlanner) return
        askRelayStarted = true
        scope.launch {
            while (true) {
                askRelayKicks.trySend(Unit)
                delay(pollMs)
            }
        }
        scope.launch {
            for (kick in askRelayKicks) {
                try {
                    answerRelayedAsks()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    recordUncaught(t)
                }
            }
        }
    }
    // ---- end Ask relay ----
}

/** AgentRunResult.outcome of a deterministic guide answer (no planner call, no agent_runs row). */
const val OUTCOME_GUIDE = "guide"

/** Ask relay: Desk re-checks pending phone asks this often (besides every applied sync batch). */
const val ASK_RELAY_POLL_MS = 60_000L
