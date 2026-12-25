package com.vaultflow.desk.security

import com.vaultflow.shared.security.AppLock
import com.vaultflow.shared.security.CredentialResult
import com.vaultflow.shared.security.DeviceCredentialPrompt
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DbKeyMigration
import com.vaultflow.shared.store.DbKeyProvider
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * `<profile>/security.json`: `{"appLock":false}` (device-local). Owner decision (2026-12-25): the app lock is
 * opt-in and OFF by default. Only an explicit `"appLock":true`, written by Settings → Security, turns it on.
 * The legacy H1 key `"requireUnlock"` (default ON) is ignored; [migrateLegacy] rewrites such a file to OFF once.
 */
internal class SecuritySettingsStore(profileDir: File) {
    val file = File(profileDir, "security.json")

    private fun text(): String? = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()

    fun requireUnlock(): Boolean =
        text()?.let { Regex("\"appLock\"\\s*:\\s*(true|false)").find(it)?.groupValues?.get(1) == "true" } ?: false

    fun setRequireUnlock(on: Boolean) {
        file.writeText("{\"appLock\":$on}\n", Charsets.UTF_8)
    }

    /** One-time upgrade: a pre-2026-12-25 file (`requireUnlock`, no `appLock`) becomes `{"appLock":false}`. True if it flipped. */
    fun migrateLegacy(): Boolean {
        val t = text() ?: return false
        if (Regex("\"appLock\"\\s*:").containsMatchIn(t) || !Regex("\"requireUnlock\"\\s*:").containsMatchIn(t)) return false
        setRequireUnlock(false)
        return true
    }
}

/** What the Settings → Security section shows. No key material, ever. */
internal data class SecurityStatus(
    val keyProtection: String,
    val keyMode: String,
    val migration: String,
    val migrationMs: Long?,
    val events: Long?,
    val requireUnlock: Boolean,
    val noLockFlag: Boolean,
)

/**
 * Desk H1 composition: database key (DPAPI-wrapped raw key via [DbKeyMigration], run once before the runtime
 * opens the DB; never prompts) + [AppLock]. The lock is opt-in and OFF by default (owner decision 2026-12-25);
 * when turned on in Settings → Security: locked on start, 15 min idle auto-lock fed by AWT input events of every
 * VaultFlow window, Windows password unlock, sensitive re-auth. `--no-lock` (automation/selftests, and the way
 * out of a lock that cannot be unlocked) starts unlocked and never auto-locks; it is not persisted.
 */
internal class DeskSecurity(
    private val profileDir: File,
    private val noLockFlag: Boolean,
    prompt: DeviceCredentialPrompt,
    private val keyProvider: DbKeyProvider = DpapiKeyProvider(profileDir),
    private val clockNowMs: () -> Long = { System.currentTimeMillis() },
    private val dpapiAvailable: Boolean = WindowsDpapi.available,
) {
    val settings = SecuritySettingsStore(profileDir).also { s ->
        if (s.migrateLegacy()) println("VF_SECURITY: app lock turned OFF (owner decision 2026-12-25: opt-in)")
    }
    val lock = AppLock(clockNowMs, prompt, requireUnlock = settings.requireUnlock() && !noLockFlag)
    val migration = DbKeyMigration(
        dbFile = File(profileDir, DB_NAME),
        keyProvider = keyProvider,
        markerFile = File(File(profileDir, DpapiKeyProvider.KEYS_DIR), MARKER_FILE),
        clockNowMs = clockNowMs,
    )

    private val _status = MutableStateFlow(
        SecurityStatus(keyProvider.protection, "not opened yet", "not run yet", null, null, lock.requireUnlock.value, noLockFlag),
    )
    val status: StateFlow<SecurityStatus> = _status.asStateFlow()

    private var key: DbKey? = null

    /** The key that opens `vaultflow.db`; runs the H1 migration on first call (off the UI thread). */
    @Synchronized
    fun databaseKey(): DbKey {
        key?.let { return it }
        if (!dpapiAvailable) {
            _status.value = _status.value.copy(keyProtection = "none (DPAPI is Windows-only)", keyMode = DbKey.DEV.mode, migration = "skipped: not Windows")
            return DbKey.DEV.also { key = it }
        }
        val outcome = migration.run()
        _status.value = _status.value.copy(
            keyMode = outcome.key.mode,
            migration = "${outcome.status.name.lowercase().replace('_', ' ')}: ${outcome.detail}",
            migrationMs = outcome.tookMs,
            events = outcome.fingerprint?.events,
        )
        println("VF_SECURITY: db key ${outcome.key.mode}; migration ${outcome.status} in ${outcome.tookMs} ms")
        return outcome.key.also { key = it }
    }

    fun setRequireUnlock(on: Boolean) {
        settings.setRequireUnlock(on)
        lock.setRequireUnlock(on && !noLockFlag)
        _status.value = _status.value.copy(requireUnlock = on)
    }

    /** Every key / mouse event in any VaultFlow window counts as activity. */
    fun installActivityListener() {
        val listener = AWTEventListener { lock.onUserActivity() }
        Toolkit.getDefaultToolkit().addAWTEventListener(
            listener,
            AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK,
        )
    }

    fun startIdleTicker(scope: CoroutineScope, periodMs: Long = 15_000L) {
        scope.launch {
            while (isActive) {
                delay(periodMs)
                lock.tick()
            }
        }
    }

    companion object {
        const val DB_NAME = "vaultflow.db"
        const val MARKER_FILE = "h1-migration.json"

        /** Prompt used when DPAPI/CredUI do not exist (non-Windows): can never unlock, so lock is forced off. */
        val NoPrompt = DeviceCredentialPrompt { CredentialResult.Unsupported("No device credential prompt on this OS") }
    }
}
