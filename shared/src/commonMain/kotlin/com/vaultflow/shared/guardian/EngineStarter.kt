package com.vaultflow.shared.guardian

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class EngineState { OK, FAILED, SKIPPED }

/** One engine / service start outcome. [reason] is an exception CLASS name or a fixed code, never a message. */
data class EngineStatus(val id: String, val state: EngineState, val reason: String? = null) {
    /** `ENGINE id=rules state=FAILED reason=PatternSyntaxException` (ids and codes only). */
    fun logLine(): String = "ENGINE id=$id state=${state.name}" + (reason?.let { " reason=$it" } ?: "")
}

/**
 * Robustness audit 2026-12-26: on Android one bad regex threw inside the phone's composition start, and because the
 * whole start sat in ONE try, rules, life, sync, the Guardian schedule and the clean-start mark all died with it.
 * Every optional engine / service now starts through [start]: a throw is recorded as a code (class name only),
 * logged through [log], and the caller gets null and carries on with the next engine.
 */
class EngineStarter(private val log: (String) -> Unit = {}) {
    private val _states = MutableStateFlow<Map<String, EngineStatus>>(emptyMap())
    val states: StateFlow<Map<String, EngineStatus>> = _states.asStateFlow()

    /** Runs [block] isolated; null when it threw (CancellationException is rethrown). */
    fun <T> start(id: String, block: () -> T): T? = try {
        block().also { record(EngineStatus(id, EngineState.OK)) }
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        record(EngineStatus(id, EngineState.FAILED, reasonOf(t)))
        null
    }

    /** Suspending variant of [start]. */
    suspend fun <T> startSuspend(id: String, block: suspend () -> T): T? = try {
        block().also { record(EngineStatus(id, EngineState.OK)) }
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        record(EngineStatus(id, EngineState.FAILED, reasonOf(t)))
        null
    }

    /** Not started on purpose (e.g. safe mode, or a dependency failed). [code] is a fixed code. */
    fun skip(id: String, code: String) = record(EngineStatus(id, EngineState.SKIPPED, code))

    fun failed(): List<String> = _states.value.values.filter { it.state == EngineState.FAILED }.map { it.id }

    fun stateOf(id: String): EngineStatus? = _states.value[id]

    /** `id=state` pairs for one status line (`rules=OK life=FAILED(PatternSyntaxException)`). */
    fun stateCodes(): String = _states.value.values.joinToString(" ") { s ->
        "${s.id}=${s.state.name}" + (if (s.state == EngineState.FAILED) "(${s.reason})" else "")
    }

    private fun record(s: EngineStatus) {
        _states.update { it + (s.id to s) }
        runCatching { log(s.logLine()) }
    }

    companion object {
        /** Exception class name only (the message may carry content). */
        fun reasonOf(t: Throwable): String = t::class.simpleName ?: "Throwable"
    }
}
