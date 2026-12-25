package com.vaultflow.shared.engines

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What focus is on: a plan block and when it ends (countdown target). */
data class FocusTarget(
    val blockId: String,
    val title: String,
    val endAtMs: Long,
)

sealed interface FocusState {
    data object Idle : FocusState
    data class Running(val target: FocusTarget, val endsAtMs: Long) : FocusState
    data class Paused(val target: FocusTarget, val remainingMs: Long) : FocusState
}

/**
 * Focus overlay timer (Slice 6). Deliberately in-memory only: there is no focus event in the
 * event model yet, and this slice must not invent state outside events. The only effect of an
 * active session is that [DriftRule] treats the focused block as an intention even when its task
 * has no project.
 */
class FocusSession(private val clockNowMs: () -> Long) {
    private val _state = MutableStateFlow<FocusState>(FocusState.Idle)
    val state: StateFlow<FocusState> = _state.asStateFlow()

    /** Block id while Running or Paused, else null. */
    val activeBlockId: String?
        get() = when (val s = _state.value) {
            is FocusState.Running -> s.target.blockId
            is FocusState.Paused -> s.target.blockId
            FocusState.Idle -> null
        }

    fun start(target: FocusTarget): Boolean {
        val now = clockNowMs()
        if (target.endAtMs <= now) return false
        _state.value = FocusState.Running(target, target.endAtMs)
        return true
    }

    fun pause() {
        val s = _state.value as? FocusState.Running ?: return
        _state.value = FocusState.Paused(s.target, (s.endsAtMs - clockNowMs()).coerceAtLeast(0))
    }

    fun resume() {
        val s = _state.value as? FocusState.Paused ?: return
        _state.value = FocusState.Running(s.target, clockNowMs() + s.remainingMs)
    }

    fun stop() {
        _state.value = FocusState.Idle
    }

    fun remainingMs(): Long = when (val s = _state.value) {
        is FocusState.Running -> (s.endsAtMs - clockNowMs()).coerceAtLeast(0)
        is FocusState.Paused -> s.remainingMs
        FocusState.Idle -> 0
    }

    companion object {
        fun formatRemaining(ms: Long): String {
            val totalSec = (ms + 999) / 1000
            val h = totalSec / 3600
            val m = (totalSec % 3600) / 60
            val s = totalSec % 60
            fun two(v: Long) = v.toString().padStart(2, '0')
            return if (h > 0) "$h:${two(m)}:${two(s)}" else "${two(m)}:${two(s)}"
        }
    }
}
