package com.vaultflow.shared.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of one OS device-credential check (Desk: Windows Security dialog + `LogonUserW`). */
sealed interface CredentialResult {
    data object Verified : CredentialResult
    data object Cancelled : CredentialResult
    /** Wrong password (or the OS refused the logon). */
    data object Rejected : CredentialResult
    /** The prompt worked but this credential type cannot be verified (e.g. a PIN / Windows Hello tile). */
    data class Unsupported(val reason: String) : CredentialResult
    data class Error(val reason: String) : CredentialResult
}

/**
 * The OS device-credential prompt behind the app lock. Faked in tests; the real one never returns,
 * stores or logs the secret itself, only whether the OS accepted it.
 */
fun interface DeviceCredentialPrompt {
    suspend fun verify(reason: String): CredentialResult
}

sealed interface LockState {
    data object Locked : LockState
    data object Unlocking : LockState
    data class Unlocked(val sinceMs: Long) : LockState
}

/**
 * App lock state machine (ARCHITECTURE §2.4 / H1). Owner decision (2026-12-25): the lock is opt-in and OFF by
 * default ([requireUnlock] = false). When ON: locked on start, auto-lock after [idleTimeoutMs] without user
 * activity, unlock only through [DeviceCredentialPrompt], and items with sensitivity health/money need a fresh
 * credential when the last successful one is older than [sensitiveReauthMs] even while unlocked.
 *
 * Pure (clock injected); the Desk shell feeds [onUserActivity] from window input events and calls [tick]
 * periodically. With [requireUnlock] = false (the default, or the `--no-lock` automation flag) it never locks,
 * [lockNow] is a no-op (nobody can lock themselves out by accident) and [authorizeSensitive] returns true
 * immediately without a prompt.
 */
class AppLock(
    private val clockNowMs: () -> Long,
    private val prompt: DeviceCredentialPrompt,
    requireUnlock: Boolean = false,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    val sensitiveReauthMs: Long = DEFAULT_SENSITIVE_REAUTH_MS,
) {
    private val _state = MutableStateFlow<LockState>(
        if (requireUnlock) LockState.Locked else LockState.Unlocked(clockNowMs()),
    )
    val state: StateFlow<LockState> = _state.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)

    /** Last unlock problem for the lock screen ("Wrong password", …); never contains the secret. */
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _requireUnlock = MutableStateFlow(requireUnlock)
    val requireUnlock: StateFlow<Boolean> = _requireUnlock.asStateFlow()

    private val promptMutex = Mutex()
    private var lastActivityMs: Long = clockNowMs()
    private var lastAuthMs: Long? = null

    val isLocked: Boolean get() = _state.value !is LockState.Unlocked

    fun setRequireUnlock(on: Boolean) {
        _requireUnlock.value = on
        lastActivityMs = clockNowMs()
    }

    /** Any keyboard / pointer input in a VaultFlow window. */
    fun onUserActivity() {
        if (!isLocked) lastActivityMs = clockNowMs()
    }

    /** Locks when idle for [idleTimeoutMs]. Returns true when this call locked. */
    fun tick(): Boolean {
        if (isLocked || !_requireUnlock.value) return false
        if (clockNowMs() - lastActivityMs < idleTimeoutMs) return false
        _state.value = LockState.Locked
        _message.value = "Locked after ${idleTimeoutMs / 60_000} min idle"
        return true
    }

    /** Locks immediately; a no-op while the lock is off (nothing should lock a lock the owner did not turn on). */
    fun lockNow() {
        if (!_requireUnlock.value || _state.value is LockState.Unlocking) return
        _state.value = LockState.Locked
        _message.value = null
    }

    /** Shows the OS credential prompt; unlocks only on [CredentialResult.Verified]. */
    suspend fun unlock(): CredentialResult {
        if (!isLocked) return CredentialResult.Verified
        if (!promptMutex.tryLock()) return CredentialResult.Error("a prompt is already open")
        try {
            _state.value = LockState.Unlocking
            val result = runCatching { prompt.verify("Unlock ${com.vaultflow.shared.AppBrand.NAME}") }
                .getOrElse { CredentialResult.Error(it::class.simpleName ?: "error") }
            if (result == CredentialResult.Verified) {
                val now = clockNowMs()
                lastAuthMs = now
                lastActivityMs = now
                _state.value = LockState.Unlocked(now)
                _message.value = null
            } else {
                _state.value = LockState.Locked
                _message.value = describe(result)
            }
            return result
        } finally {
            promptMutex.unlock()
        }
    }

    /**
     * May the detail of an item with [sensitivity] be opened now? `normal` items: yes while unlocked.
     * `health` / `money`: yes if the last credential is at most [sensitiveReauthMs] old, else prompts again.
     */
    suspend fun authorizeSensitive(sensitivity: String): Boolean {
        if (!_requireUnlock.value) return true // lock off (default): sensitive re-auth is off too
        if (isLocked) return false
        if (sensitivity !in SENSITIVE) return true
        val last = lastAuthMs
        if (last != null && clockNowMs() - last <= sensitiveReauthMs) return true
        return promptMutex.withLock {
            val result = runCatching { prompt.verify("Open a sensitive item") }
                .getOrElse { CredentialResult.Error(it::class.simpleName ?: "error") }
            if (result == CredentialResult.Verified) {
                val now = clockNowMs()
                lastAuthMs = now
                lastActivityMs = now
                true
            } else {
                _message.value = describe(result)
                false
            }
        }
    }

    /** True when [sensitivity] would need a fresh credential right now. */
    fun needsReauth(sensitivity: String): Boolean {
        if (!_requireUnlock.value || sensitivity !in SENSITIVE) return false
        val last = lastAuthMs ?: return true
        return clockNowMs() - last > sensitiveReauthMs
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 15 * 60_000L
        const val DEFAULT_SENSITIVE_REAUTH_MS: Long = 5 * 60_000L
        val SENSITIVE: Set<String> = setOf("health", "money")

        fun describe(r: CredentialResult): String = when (r) {
            CredentialResult.Verified -> "Unlocked"
            CredentialResult.Cancelled -> "Cancelled"
            CredentialResult.Rejected -> "Wrong password"
            is CredentialResult.Unsupported -> r.reason
            is CredentialResult.Error -> "Could not verify (${r.reason})"
        }
    }
}
