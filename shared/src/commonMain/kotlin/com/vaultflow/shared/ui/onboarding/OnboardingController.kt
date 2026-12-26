package com.vaultflow.shared.ui.onboarding

import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.onboarding.OnboardingAnswers
import com.vaultflow.shared.onboarding.OnboardingResult
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.ui.i18n.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** One row of the phone permissions checklist (content-free: names and a live granted flag only). */
data class PermissionRowUi(val id: String, val title: String, val why: String, val granted: Boolean)

/** One Desk fact (local model, hotkey, sync); still offered by the Desk platform for Settings / Sync. */
data class DeviceFactUi(val label: String, val value: String, val ok: Boolean)

/**
 * What a composition root plugs into setup. Phone: [canPair] + [pairWithLaptop] open the 6-digit pairing screen
 * (PairActivity). Desk: [pairRoute] is the in-app Sync destination ("Pair a phone"). Permissions / facts stay for
 * Settings (setup itself no longer shows a permissions checklist: P0-6, the first run ends in a planned day).
 */
interface OnboardingPlatform {
    val isPhone: Boolean
    suspend fun permissions(): List<PermissionRowUi> = emptyList()
    fun requestPermission(id: String) {}
    val canPair: Boolean get() = false
    fun pairWithLaptop() {}
    /** In-app destination id that pairs the other device, when pairing is a screen inside the app (Desk Sync). */
    val pairRoute: String? get() = null
    suspend fun deviceFacts(): List<DeviceFactUi> = emptyList()
    val openHealthProfile: (() -> Unit)? get() = null
}

/** P0-6: four calm steps. Welcome (name + language) · Your day (4 times) · 3 things for today · Done (Plan my day). */
enum class OnboardingStep { WELCOME, DAY, THINGS, DONE }

data class OnboardingUiState(
    val loaded: Boolean = false,
    val visible: Boolean = false,
    /** Opened again from Settings (Skip just closes; nothing is written). */
    val rerun: Boolean = false,
    val steps: List<OnboardingStep> = OnboardingStep.entries.toList(),
    val step: OnboardingStep = OnboardingStep.WELCOME,
    val draft: OnboardingAnswers = OnboardingAnswers(),
    /** Step 3: the three capture fields (text as typed). */
    val things: List<String> = List(THINGS) { "" },
    /** Step 3: what was already saved through the capture path (shown as done rows, never saved twice). */
    val saved: List<String> = emptyList(),
    val permissions: List<PermissionRowUi> = emptyList(),
    val facts: List<DeviceFactUi> = emptyList(),
    val isPhone: Boolean = false,
    val canPair: Boolean = false,
    val saving: Boolean = false,
    val planning: Boolean = false,
    val error: S? = null,
) {
    val stepIndex: Int get() = steps.indexOf(step).coerceAtLeast(0)
    val isLast: Boolean get() = stepIndex == steps.lastIndex
    /** Free capture slots left on step 3 (3 minus the saved ones). */
    val openSlots: Int get() = (THINGS - saved.size).coerceAtLeast(0)

    companion object {
        const val THINGS = 3
    }
}

/**
 * First-run setup (shared by Desk and phone). Shown when the profile has no `onboarded_at`; an owner who finished
 * or skipped it is never sent back (Settings → "Run setup again" reopens it). Writes only through existing paths:
 * step 3 → [VaultFlowRuntime.submitCapture] (CaptureReceived + ItemCreated, USER), leaving step 3 →
 * [OnboardingService.complete] (one `profile.set` saga, marks onboarding done), "Plan my day" →
 * [VaultFlowRuntime.replanToday] and the app lands on Plan. Skip on a first run → [OnboardingService.skip]
 * (+ the picked language), on a re-run → just close.
 */
class OnboardingController(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    private val platform: OnboardingPlatform,
    private val clockNowMs: () -> Long,
) {
    private val _state = MutableStateFlow(OnboardingUiState(isPhone = platform.isPhone, canPair = platform.canPair || platform.pairRoute != null))
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()
    private val _navigation = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Where the app should go after setup closes (VaultFlowApp collects it): Plan, pairing, My health. */
    val navigation: SharedFlow<String> = _navigation.asSharedFlow()
    private var service: OnboardingService? = null

    /** Loads the stored profile once the vault is open; shows setup only when it was never completed or skipped. */
    fun start(): Job = scope.launch {
        // laptop-bugfixes: only once the vault really opened (a failed open + Retry included). An unopened vault reads
        // as "never onboarded", so setup must never be decided before this.
        runtime.dbState.first { it is com.vaultflow.shared.store.DbState.Ready }
        val svc = service()
        val p = svc.profile()
        _state.update { it.copy(loaded = true, visible = !p.onboarded, draft = if (p.onboarded) OnboardingAnswers.from(p) else firstRunDraft(svc, p)) }
    }

    /** Settings → "Run setup again": opens on step 1 with the stored answers. */
    fun reopen(): Job = scope.launch {
        val p = service().profile()
        _state.update {
            it.copy(visible = true, rerun = true, step = OnboardingStep.WELCOME, draft = OnboardingAnswers.from(p), things = List(OnboardingUiState.THINGS) { "" }, saved = emptyList(), error = null)
        }
    }

    fun edit(transform: (OnboardingAnswers) -> OnboardingAnswers) = _state.update { it.copy(draft = transform(it.draft), error = null) }

    /** Moves one of the four day times by [deltaMin] (wraps around midnight; 30-minute steps in the UI). */
    fun shiftTime(field: String, deltaMin: Int) = edit { d ->
        fun wrap(m: Int) = ((m % DAY_MIN) + DAY_MIN) % DAY_MIN
        when (field) {
            UserProfile.F_WAKE -> d.copy(wakeMin = wrap(d.wakeMin + deltaMin))
            UserProfile.F_WORK_START -> d.copy(workStartMin = wrap(d.workStartMin + deltaMin))
            UserProfile.F_WORK_END -> d.copy(workEndMin = wrap(d.workEndMin + deltaMin))
            UserProfile.F_SLEEP -> d.copy(sleepMin = wrap(d.sleepMin + deltaMin))
            else -> d
        }
    }

    fun setThing(index: Int, text: String) = _state.update { s ->
        if (index !in s.things.indices) s else s.copy(things = s.things.toMutableList().also { it[index] = text.take(MAX_THING) }, error = null)
    }

    /** Enter in a capture field: saves that one now (real capture events) and clears the field. */
    fun saveThing(index: Int): Job = scope.launch { saveThings(listOf(index)) }

    fun next(): Job = scope.launch {
        val s = _state.value
        when (s.step) {
            OnboardingStep.WELCOME -> go(OnboardingStep.DAY)
            OnboardingStep.DAY ->
                if (s.draft.workEndMin <= s.draft.workStartMin) _state.update { it.copy(error = S.OB_ERR_WORK) } else go(OnboardingStep.THINGS)
            OnboardingStep.THINGS -> {
                saveThings(s.things.indices.toList())
                saveProfile()
            }
            OnboardingStep.DONE -> Unit
        }
    }

    fun back() = _state.update { s ->
        if (s.step == OnboardingStep.DONE) s else s.copy(step = s.steps.getOrElse(s.stepIndex - 1) { s.step }, error = null)
    }

    /** Done → "Plan my day": re-plan today with the new hours, close setup, land on Plan. */
    fun planMyDay(): Job = scope.launch {
        _state.update { it.copy(planning = true, error = null) }
        runCatching { runtime.replanToday(DayPlanService.TRIGGER_MANUAL) }
        runCatching { runtime.refreshStateAwait() }
        close()
        _navigation.tryEmit(VaultFlowTab.PLAN.name)
    }

    /** Done → "Connect your laptop / phone": the current 6-digit pairing screen (phone) or Sync (Desk). */
    fun connectDevice() {
        close()
        if (platform.canPair) platform.pairWithLaptop() else platform.pairRoute?.let { _navigation.tryEmit(it) }
    }

    /** Done → "Add health later in Life": health was removed from setup; it lives in Life → My health. */
    fun openHealthLater() {
        close()
        _navigation.tryEmit(HEALTH_DESTINATION_ID)
    }

    /**
     * Skip (every step). First run: marks setup as seen (`onboarded_at` only) and keeps the language picked on
     * step 1, so it never pops up again. A re-run, or Done (already saved): just closes.
     */
    fun later(): Job = scope.launch {
        val s = _state.value
        if (!s.rerun && s.step != OnboardingStep.DONE) {
            val svc = service()
            svc.skip()
            if (s.draft.language != svc.profile().language) svc.setLanguage(s.draft.language)
            runCatching { runtime.refreshStateAwait() }
        }
        close()
    }

    /** Kept for the phone's onResume hook; setup no longer shows the permissions checklist (Settings does). */
    fun refreshDevice(): Job = scope.launch {
        val perms = runCatching { platform.permissions() }.getOrDefault(emptyList())
        _state.update { it.copy(permissions = perms) }
    }

    private fun go(step: OnboardingStep) = _state.update { it.copy(step = step, error = null) }

    private fun close() = _state.update {
        it.copy(visible = false, rerun = false, planning = false, saving = false, step = OnboardingStep.WELCOME, things = List(OnboardingUiState.THINGS) { "" }, saved = emptyList())
    }

    /** Saves the non-blank fields at [indices] through the normal capture path, oldest first; at most 3 in total. */
    private suspend fun saveThings(indices: List<Int>) {
        for (i in indices) {
            val text = _state.value.things.getOrNull(i)?.trim().orEmpty()
            if (text.isEmpty() || _state.value.openSlots == 0) continue
            val handle = runCatching { runtime.submitCapture(text, source = CAPTURE_SOURCE, caps = listOf(CapSource.USER)) }.getOrNull()
            if (handle == null || handle.deadLettered) {
                _state.update { it.copy(error = S.OB_ERR_SAVE) }
                continue
            }
            _state.update { s -> s.copy(saved = s.saved + text, things = s.things.toMutableList().also { it[i] = "" }) }
        }
        // Keep the remaining empty fields at the bottom (saved rows render above them).
        _state.update { s -> s.copy(things = (s.things.filter { it.isNotBlank() } + List(OnboardingUiState.THINGS) { "" }).take(s.openSlots.coerceAtLeast(0))) }
    }

    /** Leaving step 3: one `profile.set` saga (only changed fields; `onboarded_at` the first time) → Done. */
    private suspend fun saveProfile() {
        _state.update { it.copy(saving = true, error = null) }
        when (val r = service().complete(_state.value.draft.copy(goals = emptyList()))) {
            is OnboardingResult.Saved -> {
                runCatching { runtime.refreshStateAwait() }
                _state.update { it.copy(saving = false, step = OnboardingStep.DONE) }
            }
            is OnboardingResult.Rejected -> _state.update { it.copy(saving = false, error = if (r.reason == "work_end_before_start") S.OB_ERR_WORK else S.OB_ERR_SAVE) }
        }
    }

    private suspend fun service(): OnboardingService = service ?: runtime.awaitReady().let { r ->
        OnboardingService(r.database, r.eventStore, clockNowMs).also { service = it }
    }

    /** First run: stored answers, but work hours never set start at 09:30–18:30 (P0-6 defaults). */
    private fun firstRunDraft(svc: OnboardingService, p: UserProfile): OnboardingAnswers {
        val stored = svc.storedFields()
        val base = OnboardingAnswers.from(p)
        return base.copy(
            workStartMin = if (UserProfile.F_WORK_START in stored) base.workStartMin else FIRST_RUN_WORK_START_MIN,
            workEndMin = if (UserProfile.F_WORK_END in stored) base.workEndMin else FIRST_RUN_WORK_END_MIN,
        )
    }

    companion object {
        const val CAPTURE_SOURCE = "app"
        const val MAX_THING = 200
        const val FIRST_RUN_WORK_START_MIN = 9 * 60 + 30
        const val FIRST_RUN_WORK_END_MIN = 18 * 60 + 30
        private const val DAY_MIN = 24 * 60
    }
}
