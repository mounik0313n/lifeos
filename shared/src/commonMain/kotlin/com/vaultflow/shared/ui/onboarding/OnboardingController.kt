package com.vaultflow.shared.ui.onboarding

import com.vaultflow.shared.onboarding.OnboardingAnswers
import com.vaultflow.shared.onboarding.OnboardingResult
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.StarterGoal
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One row of the phone permissions checklist (content-free: names and a live granted flag only). */
data class PermissionRowUi(val id: String, val title: String, val why: String, val granted: Boolean)

/** One Desk fact on the last step (local AI model, hotkey, sync). */
data class DeviceFactUi(val label: String, val value: String, val ok: Boolean)

/**
 * What a composition root plugs into setup. Desk: device facts. Phone: the permissions checklist (existing
 * permission helpers), "Pair with laptop". [openHealthProfile] opens the platform's My health screen; when it
 * is non-null the optional health step appears (phone: the My health destination).
 */
interface OnboardingPlatform {
    val isPhone: Boolean
    suspend fun permissions(): List<PermissionRowUi> = emptyList()
    fun requestPermission(id: String) {}
    val canPair: Boolean get() = false
    fun pairWithLaptop() {}
    suspend fun deviceFacts(): List<DeviceFactUi> = emptyList()
    val openHealthProfile: (() -> Unit)? get() = null
}

enum class OnboardingStep { ABOUT, DAY, GOALS, HEALTH, DEVICE }

data class OnboardingUiState(
    val loaded: Boolean = false,
    val visible: Boolean = false,
    /** Opened again from Settings (Skip just closes; nothing is written). */
    val rerun: Boolean = false,
    val steps: List<OnboardingStep> = listOf(OnboardingStep.ABOUT, OnboardingStep.DAY, OnboardingStep.GOALS, OnboardingStep.DEVICE),
    val step: OnboardingStep = OnboardingStep.ABOUT,
    val draft: OnboardingAnswers = OnboardingAnswers(),
    val goalInput: String = "",
    val permissions: List<PermissionRowUi> = emptyList(),
    val facts: List<DeviceFactUi> = emptyList(),
    val isPhone: Boolean = false,
    val canPair: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
) {
    val stepIndex: Int get() = steps.indexOf(step).coerceAtLeast(0)
    val isLast: Boolean get() = stepIndex == steps.lastIndex
}

/**
 * 3-minute setup (shared by Desk and phone). Shown on first run (profile has no `onboarded_at`), skippable,
 * re-openable from Settings. Finish → [OnboardingService.complete] (one saga: `profile.set` + starter goals) →
 * re-plan today so the new wake / sleep window and energy peak apply at once. Skip → only `onboarded_at`.
 */
class OnboardingController(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    private val platform: OnboardingPlatform,
    private val clockNowMs: () -> Long,
) {
    private val _state = MutableStateFlow(
        OnboardingUiState(
            isPhone = platform.isPhone,
            canPair = platform.canPair,
            steps = buildList {
                add(OnboardingStep.ABOUT); add(OnboardingStep.DAY); add(OnboardingStep.GOALS)
                if (platform.openHealthProfile != null) add(OnboardingStep.HEALTH)
                add(OnboardingStep.DEVICE)
            },
        ),
    )
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()
    private var service: OnboardingService? = null

    /**
     * Setup's health step: hides setup (nothing is written, so an unfinished setup shows again on the next start)
     * and lets the platform open the My health destination. Null when the platform has no health screen.
     */
    val openHealthProfile: (() -> Unit)? get() = platform.openHealthProfile?.let { open ->
        {
            _state.update { it.copy(visible = false) }
            open()
        }
    }

    /** Loads the stored profile once the vault is open; shows setup when it was never completed or skipped. */
    fun start(): Job = scope.launch {
        val svc = service()
        val p = svc.profile()
        _state.update { it.copy(loaded = true, visible = !p.onboarded, draft = OnboardingAnswers.from(p)) }
        if (!p.onboarded) refreshDevice()
    }

    /** Settings → "Run setup again": opens on step 1 with the stored answers (goals start empty). */
    fun reopen(): Job = scope.launch {
        val p = service().profile()
        _state.update { it.copy(visible = true, rerun = true, step = OnboardingStep.ABOUT, draft = OnboardingAnswers.from(p), goalInput = "", error = null) }
        refreshDevice()
    }

    fun edit(transform: (OnboardingAnswers) -> OnboardingAnswers) = _state.update { it.copy(draft = transform(it.draft), error = null) }

    fun setGoalInput(text: String) = _state.update { it.copy(goalInput = text) }

    /** Template chip: toggles it in / out (max 3 goals). */
    fun toggleGoal(goal: StarterGoal) = _state.update { s ->
        val has = s.draft.goals.any { it.title.equals(goal.title, ignoreCase = true) }
        val goals = when {
            has -> s.draft.goals.filterNot { it.title.equals(goal.title, ignoreCase = true) }
            s.draft.goals.size >= OnboardingService.MAX_GOALS -> s.draft.goals
            else -> s.draft.goals + goal
        }
        s.copy(draft = s.draft.copy(goals = goals))
    }

    /** "Add" for the owner's own words. */
    fun addOwnGoal() = _state.update { s ->
        val t = s.goalInput.trim()
        if (t.isEmpty() || s.draft.goals.size >= OnboardingService.MAX_GOALS || s.draft.goals.any { it.title.equals(t, true) }) s
        else s.copy(draft = s.draft.copy(goals = s.draft.goals + StarterGoal(t)), goalInput = "")
    }

    fun next() = _state.update { s -> s.copy(step = s.steps.getOrElse(s.stepIndex + 1) { s.step }, error = null) }

    fun back() = _state.update { s -> s.copy(step = s.steps.getOrElse(s.stepIndex - 1) { s.step }, error = null) }

    fun requestPermission(id: String) = platform.requestPermission(id)

    fun pairWithLaptop() = platform.pairWithLaptop()

    /** Re-reads permission ticks (phone: after the owner comes back from a Settings screen). */
    fun refreshDevice(): Job = scope.launch {
        val perms = runCatching { platform.permissions() }.getOrDefault(emptyList())
        val facts = runCatching { platform.deviceFacts() }.getOrDefault(emptyList())
        _state.update { it.copy(permissions = perms, facts = facts) }
    }

    /** Finish: save everything, re-plan today, close. */
    fun finish(): Job = scope.launch {
        _state.update { it.copy(saving = true, error = null) }
        when (val r = service().complete(_state.value.draft)) {
            is OnboardingResult.Saved -> {
                if (r.profileEventId != null) runCatching { runtime.replanToday(DayPlanService.TRIGGER_MANUAL) }
                runtime.refreshStateAwait()
                _state.update { it.copy(saving = false, visible = false, rerun = false, step = OnboardingStep.ABOUT, draft = it.draft.copy(goals = emptyList())) }
            }
            is OnboardingResult.Rejected -> _state.update { it.copy(saving = false, error = errorText(r.reason)) }
        }
    }

    /** "Skip setup" / "Later": first run → only `onboarded_at`; a re-run → just close. */
    fun later(): Job = scope.launch {
        if (!_state.value.rerun) service().skip()
        _state.update { it.copy(visible = false, rerun = false, step = OnboardingStep.ABOUT) }
    }

    private suspend fun service(): OnboardingService = service ?: runtime.awaitReady().let { r ->
        OnboardingService(r.database, r.eventStore, clockNowMs).also { service = it }
    }

    private fun errorText(code: String): String = when (code) {
        "work_end_before_start" -> "Work must end after it starts."
        "name_too_long" -> "That name is too long (60 letters max)."
        "too_many_goals" -> "Pick up to 3 goals."
        else -> "Could not save setup ($code)."
    }
}
