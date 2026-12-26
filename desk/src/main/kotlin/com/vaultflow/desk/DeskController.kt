package com.vaultflow.desk

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.engines.CurrentBlock
import com.vaultflow.shared.engines.DeskCommandHandler
import com.vaultflow.shared.engines.DeskCommandResult
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DeskSettingsLoad
import com.vaultflow.shared.engines.DriftDecision
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.FocusSession
import com.vaultflow.shared.engines.FocusTarget
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.HotkeyParser
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.engines.WorkTimelineService
import com.vaultflow.shared.engines.WorkTimelineView
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.NudgePolicy
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RuleView
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.ui.AskMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** What the Work tab and the tray show. */
internal data class DeskWorkState(
    val ready: Boolean = false,
    val timeline: WorkTimelineView? = null,
    val currentBlock: CurrentBlock? = null,
    val lastNudge: DriftDecision? = null,
    val lastDecisionReason: String = "",
    val nudgesToday: Int = 0,
    val mutedKeys: Set<String> = emptySet(),
    val sensorOk: Boolean = true,
    val lastSampleAtMs: Long? = null,
    val hotkeyRegistered: Boolean = false,
    val settings: DeskSettingsLoad? = null,
    val settingsPath: String = "",
    /** Slice 10 rules engine (Settings → Rules). */
    val rules: List<RuleView> = emptyList(),
    val ruleCards: List<RuleNudge> = emptyList(),
    val ruleNudgesToday: Int = 0,
    val maxNudgesPerDay: Int = NudgePolicy().maxPerDay,
    /** Work-plan-sync: today's learned laptop-vs-plan alignment (bento, lanes, where time went, sessions). */
    val alignment: com.vaultflow.shared.engines.DayAlignment? = null,
    /** Last label result for the Work screen's feedback line (null = none yet). */
    val labelSaved: Boolean? = null,
)

/**
 * Desk-only orchestration (Slice 6). Owns the work-sensor loop, drift nudges, the focus timer,
 * the hotkey and reminder start-up; the UI only observes [state] / [focus] and calls methods.
 * Every state change still goes through the shared runtime / EventStore; the only things written
 * here directly are device-local (`local_nudges`, `local_nudge_mutes`, settings file).
 */
internal class DeskController(
    private val runtime: VaultFlowRuntime,
    private val reminders: DeskReminders,
    private val settingsStore: DeskSettingsStore,
    private val probe: ForegroundWindowProbe,
    private val notices: DeskNotices,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    /** Slice 10 Desk voice (null in selftests that do not need it). */
    private val voice: DeskVoice? = null,
    /** H2 safe mode: core only — no work sensor loop, no global hotkey. */
    private val safeMode: Boolean = false,
) {
    val focus = FocusSession(clockNowMs)

    private val _state = MutableStateFlow(DeskWorkState(settingsPath = settingsStore.file.absolutePath))
    val state: StateFlow<DeskWorkState> = _state.asStateFlow()

    private val _commandBarOpen = MutableStateFlow(false)
    val commandBarOpen: StateFlow<Boolean> = _commandBarOpen.asStateFlow()

    @Volatile private var settings: DeskSettingsLoad = settingsStore.load()
    private val repoReader = GitHeadReader { settings.settings.repoRoots }
    @Volatile private var sensor: WorkSensor? = null
    @Volatile private var runner: WorkSensorRunner? = null
    @Volatile private var drift: DriftNudgeEngine? = null
    @Volatile private var timeline: WorkTimelineService? = null
    /** Work-plan-sync: learned alignment (also the drift nudge's off-plan check and the overnight review's source). */
    @Volatile var alignment: com.vaultflow.shared.engines.WorkAlignmentService? = null
        private set
    /** Slice 10: SignalBus → [RulesEngine] (drift + time rules); nudges become tray notices + cards. */
    private val signalBus = SignalBus()
    @Volatile private var rules: RulesEngine? = null
    /** Owner rules + Activity log (2026-12-26): the shared Rules screen drives the same engine. */
    val rulesEngine: RulesEngine? get() = rules
    /** Life areas + Coach (owner decision 2026-12-25). */
    @Volatile var life: LifeHub? = null
        private set
    private var hotkey: GlobalHotkey? = null

    // H2 Guardian: sensor heartbeat (every loop pass, sampled or not) + restartable loop.
    @Volatile var lastTickAtMs: Long? = null
        private set
    @Volatile private var sensorJob: Job? = null

    val commands = DeskCommandHandler(
        runtime = runtime,
        currentFocusTarget = { currentBlock()?.let { FocusTarget(it.blockId, it.title, it.endAtMs) } },
        startFocus = { beginFocus(it) },
        askBridge = { q -> askReply(runtime.runAgentRequest(q)) }, // Slice 8a+8c brain (assistant skill)
        onBlockDone = { blockId -> if (focus.activeBlockId == blockId) focus.stop() },
        voiceBridge = voice?.let { v -> { v.startToggle() } }, // Slice 10: `/voice`
    )

    /** Command-bar text for an `/ask` run: the companion reply, or what the brain did / why it could not. */
    private fun askReply(r: AgentRunResult): String = when {
        r.plannerUnavailable -> AskMessages.MODEL_NOT_RUNNING
        !r.reply.isNullOrBlank() -> r.reply.orEmpty().take(400)
        r.failure != null -> AskMessages.forFailure(r.failure).orEmpty()
        else -> buildString {
            append("Done: ${r.committedItemIds.size} created")
            if (r.queuedActionIds.isNotEmpty()) append(", ${r.queuedActionIds.size} waiting for approval (Ask tab)")
            if (r.deniedCount > 0) append(", ${r.deniedCount} denied")
        }
    }

    /** GUIDE routine notifications → Desk tray notices (same channel as rule nudges). */
    private val guideSink = NudgeSink { n -> notices.post(DeskNotice(n.title, n.text, DeskNotice.Kind.NUDGE)) }

    fun start() {
        _state.value = _state.value.copy(settings = settings)
        if (settings.errors.isNotEmpty()) {
            notices.post(DeskNotice("Settings", settings.errors.first(), DeskNotice.Kind.WARNING))
        }
        if (!safeMode) registerHotkey()
        scope.launch {
            val ready = runtime.awaitOpened() // laptop-bugfixes: also after a failed open + Retry
            reminders.start(ready) { runtime.refreshState() }
            val db = ready.database
            val s = WorkSensor(ready.eventStore, DeskSettingsCodec.sensorConfig(settings.settings))
            val align = com.vaultflow.shared.engines.WorkAlignmentService(db, ready.eventStore, clockNowMs, DeskSettingsCodec.sensorConfig(settings.settings).bucketMs)
            alignment = align
            val d = DriftNudgeEngine(db, clockNowMs, classifier = align) // learned off-plan check, same budget
            val engine = RulesEngine(
                database = db,
                eventStore = ready.eventStore,
                clockNowMs = clockNowMs,
                sink = NudgeSink { n -> notices.post(DeskNotice(n.title, n.text, DeskNotice.Kind.NUDGE)) },
                rules = DefaultRules.all(settings.settings.driftThresholdMin) + CoachRules.ALL, // + life coach nudges (same budget)
                policy = nudgePolicy(), // desk-settings.json budget + quiet hours (audit 2026-12-26: was always the default)
                deviceAffinity = DESK_AFFINITY,
                onStateChanged = { runtime.refreshState() },
            )
            rules = engine
            _state.value = _state.value.copy(maxNudgesPerDay = nudgePolicy().maxPerDay)
            life = LifeHub(db, ready.eventStore, clockNowMs, DESK_AFFINITY, reminders::onScheduled, reminders::onCancelled) // Life areas + Coach
            engine.attach(signalBus, scope) { refreshWork() }
            sensor = s
            drift = d
            timeline = WorkTimelineService(db, clockNowMs)
            runner = WorkSensorRunner(
                probe = probe,
                sensor = s,
                drift = d,
                clockNowMs = clockNowMs,
                repos = { repoReader.heads() },
                driftConfig = { DeskSettingsCodec.driftConfig(settings.settings) },
                focusBlockId = { focus.activeBlockId },
                signalBus = signalBus, // Slice 10: drift → rules engine (budget/quiet/cooldown/mute there)
            )
            runCatching { runtime.ensureTodayPlanned() }
            _state.value = _state.value.copy(ready = true)
            refreshWork()
            if (!safeMode) sensorJob = scope.launch { sensorLoop() }
        }
    }

    /** The rules engine's nudge budget + quiet hours, from the same settings the drift nudge uses. */
    private fun nudgePolicy(): NudgePolicy = DeskSettingsCodec.driftConfig(settings.settings).let {
        NudgePolicy(maxPerDay = it.maxNudgesPerDay, quietStartMin = it.quietStartMin, quietEndMin = it.quietEndMin)
    }

    /** Guardian restart rung: cancel the (stuck) loop and start a fresh one. */
    suspend fun restartSensor(): Boolean {
        if (safeMode || runner == null) return false
        sensorJob?.cancelAndJoin()
        sensorJob = scope.launch { sensorLoop() }
        return true
    }

    private suspend fun sensorLoop() {
        val r = checkNotNull(runner)
        while (currentCoroutineContext().isActive) {
            lastTickAtMs = clockNowMs()
            val result = runCatching { r.tick() }
            rules?.let { e -> runCatching { e.onTimeTick(clockNowMs()) } }
            runCatching { life?.tick(rules) } // Life coach: nudges through the rules engine + due cards (throttled to 5 min)
            runCatching { runtime.guideTick(guideSink) } // GUIDE routines (cards / drafts only; nudge budget inside)
            result.onSuccess { tick ->
                tick.nudge?.let { n ->
                    notices.post(
                        DeskNotice(
                            "Back to: ${n.block?.title?.take(40) ?: "your plan"}",
                            "${n.distractionSeconds / 60} min on ${n.nudgeKey}. Tray menu → \"Stop suggesting ${n.nudgeKey}\" to mute it.",
                            DeskNotice.Kind.NUDGE,
                        ),
                    )
                }
                _state.value = _state.value.copy(
                    sensorOk = true,
                    lastSampleAtMs = if (tick.sampled) clockNowMs() else _state.value.lastSampleAtMs,
                    lastNudge = tick.nudge ?: tick.driftSignal?.let { tick.decision } ?: _state.value.lastNudge,
                    lastDecisionReason = tick.decision.reason,
                )
            }.onFailure {
                _state.value = _state.value.copy(sensorOk = false)
            }
            refreshWork()
            delay(settings.settings.sampleIntervalSec * 1000L)
        }
    }

    fun refreshWork() {
        val t = timeline ?: return
        val d = drift ?: return
        val s = sensor ?: return
        scope.launch {
            runCatching {
                val now = clockNowMs()
                val live = s.openActivities()
                val view = t.today(DeskSettingsCodec.driftConfig(settings.settings), s.config.bucketMs, live, now)
                val aligned = alignment?.let { a -> runCatching { a.today(live, now) }.getOrNull() }
                _state.value = _state.value.copy(
                    timeline = view,
                    alignment = aligned ?: _state.value.alignment,
                    currentBlock = d.currentBlock(now),
                    nudgesToday = d.nudgesToday(now),
                    mutedKeys = d.mutedKeys(),
                    rules = rules?.views().orEmpty(),
                    ruleCards = rules?.cards(now).orEmpty(),
                    ruleNudgesToday = rules?.nudgesToday(now) ?: 0,
                )
            }
        }
    }

    /** Work screen: "This was for [task]" ([itemId]), "Not work" ([notWork]) or clear (neither). One USER event. */
    fun labelWork(session: com.vaultflow.shared.engines.WorkSession, itemId: String?, notWork: Boolean) {
        val a = alignment ?: return
        scope.launch {
            val ok = runCatching { a.label(session, itemId, notWork, clockNowMs()) }.isSuccess
            _state.value = _state.value.copy(labelSaved = ok)
            refreshWork()
        }
    }

    fun currentBlock(): CurrentBlock? = drift?.let { runCatching { it.currentBlock(clockNowMs()) }.getOrNull() }

    fun muteKey(key: String) {
        val d = drift ?: return
        scope.launch {
            runCatching { d.mute(key, clockNowMs()) }
            _state.value = _state.value.copy(lastNudge = null)
            refreshWork()
        }
    }

    fun unmuteKey(key: String) {
        val d = drift ?: return
        scope.launch {
            runCatching { d.unmute(key) }
            refreshWork()
        }
    }

    /** Settings → Rules: "stop suggesting this" toggle. */
    fun setRuleSuggesting(ruleId: String, suggesting: Boolean) {
        val e = rules ?: return
        scope.launch {
            runCatching { if (suggesting) e.unmute(ruleId) else e.mute(ruleId, clockNowMs()) }
            refreshWork()
        }
    }

    fun dismissRuleCard(nudgeId: String) {
        val e = rules ?: return
        scope.launch {
            runCatching { e.dismissCard(nudgeId, clockNowMs()) }
            refreshWork()
        }
    }

    fun startFocusOnCurrent(): Boolean {
        val b = currentBlock()
        if (b == null) {
            notices.post(DeskNotice("Focus", "No plan block right now.", DeskNotice.Kind.INFO))
            return false
        }
        return beginFocus(FocusTarget(b.blockId, b.title, b.endAtMs))
    }

    /**
     * Starts the in-memory focus timer and records the existing Slice 5a "block started" event
     * (`runtime.startBlock`, undoable). A block that was already started is simply left as is.
     */
    private fun beginFocus(target: FocusTarget): Boolean {
        val ok = focus.start(target)
        if (ok) scope.launch { runCatching { runtime.startBlock(target.blockId) } }
        return ok
    }

    /** §7 on Desk: the last reminder that rang; the tray menu offers Done · Snooze 10 min · Reschedule on it. */
    val firedReminder: StateFlow<FiredReminder?> get() = reminders.fired

    fun reminderDone(reminderId: String) {
        scope.launch { runCatching { reminders.done(reminderId) }.onFailure { reminderFailed() } }
    }

    fun reminderSnooze(reminderId: String) {
        scope.launch {
            runCatching { reminders.snooze(reminderId) }
                .onSuccess { notices.post(DeskNotice("Snoozed", "I'll remind you again in 10 min.", DeskNotice.Kind.INFO)) }
                .onFailure { reminderFailed() }
        }
    }

    fun reminderReschedule(reminderId: String, atMs: Long) {
        scope.launch {
            val id = runCatching { reminders.reschedule(reminderId, atMs) }.getOrNull()
            if (id != null) {
                notices.post(DeskNotice("Rescheduled", "Moved to ${com.vaultflow.shared.ui.IstFormatter.formatShort(atMs)}.", DeskNotice.Kind.INFO))
            } else {
                reminderFailed()
            }
        }
    }

    fun reminderRescheduleOptions(): List<com.vaultflow.shared.onboarding.RescheduleOptions.Option> = reminders.rescheduleOptions(clockNowMs())

    private fun reminderFailed() = notices.post(DeskNotice("Reminder", "That reminder is gone or the time has passed.", DeskNotice.Kind.WARNING))

    fun openCommandBar() {
        _commandBarOpen.value = true
    }

    fun closeCommandBar() {
        _commandBarOpen.value = false
    }

    suspend fun runCommand(input: String): DeskCommandResult {
        val out = commands.execute(input)
        refreshWork()
        return out
    }

    fun reloadSettings() {
        val previousHotkey = settings.settings.hotkey
        settings = settingsStore.load()
        _state.value = _state.value.copy(settings = settings)
        settings.errors.firstOrNull()?.let { notices.post(DeskNotice("Settings", it, DeskNotice.Kind.WARNING)) }
        scope.launch { sensor?.updateConfig(DeskSettingsCodec.sensorConfig(settings.settings)) }
        if (settings.settings.hotkey != previousHotkey) registerHotkey()
        refreshWork()
    }

    /** Slice 8d Scripts tab: the owner's EXTERNAL-local allowlist (re-read from the settings file). */
    fun scripts(): List<com.vaultflow.shared.engines.DeskScript> = settingsStore.load().settings.scripts

    /** Slice 8d: validates + writes the allowlist; returns errors (nothing written when any). */
    fun saveScripts(scripts: List<com.vaultflow.shared.engines.DeskScript>): List<String> {
        val errors = settingsStore.save(settingsStore.load().settings.copy(scripts = scripts))
        if (errors.isEmpty()) reloadSettings()
        return errors
    }

    /** Persisted Settings-screen theme (`system` | `light` | `dark`). */
    fun theme(): String = settings.settings.theme

    /** Settings → Labs (OFF by default): shows Local MCP, Skill map, Takeout import and Scripts in the sidebar hubs. */
    fun labs(): Boolean = settings.settings.labs

    fun saveLabs(on: Boolean) {
        if (on == settings.settings.labs) return
        val errors = settingsStore.save(settingsStore.load().settings.copy(labs = on))
        if (errors.isEmpty()) {
            settings = settings.copy(settings = settings.settings.copy(labs = on))
            _state.value = _state.value.copy(settings = settings)
        }
    }

    fun saveTheme(theme: String) {
        if (theme == settings.settings.theme) return
        val errors = settingsStore.save(settingsStore.load().settings.copy(theme = theme))
        if (errors.isEmpty()) {
            settings = settings.copy(settings = settings.settings.copy(theme = theme))
            _state.value = _state.value.copy(settings = settings)
        }
    }

    private fun registerHotkey() {
        hotkey?.stop()
        hotkey = null
        val spec = HotkeyParser.parse(settings.settings.hotkey) ?: return
        // Tap = open the bar; hold = push-to-talk (Slice 10; DeskVoice polls the key state).
        val hk = GlobalHotkey(spec) {
            openCommandBar()
            voice?.onHotkeyPressed(spec.virtualKey)
        }
        val ok = hk.start()
        hotkey = if (ok) hk else null
        _state.value = _state.value.copy(hotkeyRegistered = ok)
        if (!ok) {
            notices.post(DeskNotice("Hotkey unavailable", "$spec is taken or unsupported. Change \"hotkey\" in ${settingsStore.file.name}.", DeskNotice.Kind.WARNING))
        }
    }

    /** Records the open work bucket and releases the hotkey. Bounded so Quit never hangs. */
    fun shutdown() {
        hotkey?.stop()
        runBlocking { withTimeoutOrNull(3_000) { runCatching { runner?.flush() } } }
    }
}
