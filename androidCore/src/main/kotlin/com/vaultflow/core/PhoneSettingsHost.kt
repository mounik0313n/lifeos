package com.vaultflow.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.LifecycleCoroutineScope
import com.vaultflow.shared.ui.PhoneSettingsRows
import com.vaultflow.shared.ui.PlatformSettingsUi
import com.vaultflow.shared.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Phone Settings rows (shared [PhoneSettingsRows] model): Connectors → "Notification access (UPI)" and the
 * "Sync" card. Every handler reuses an existing path: the setup helper's system notification-access screen and
 * its PairActivity start ([OnboardingPermissions]), and [com.vaultflow.shared.sync.PhoneSyncService.syncNow].
 */
class PhoneSettingsHost(
    private val scope: LifecycleCoroutineScope,
    private val permissions: OnboardingPermissions,
    private val composition: () -> PhoneComposition?,
) {
    private val _state = MutableStateFlow(PlatformSettingsUi())
    val state: StateFlow<PlatformSettingsUi> = _state.asStateFlow()

    @Volatile private var syncing = false
    @Volatile private var note: String? = null

    /** Follows the sync service once the composition exists (paired peers, last session). */
    fun attach(c: PhoneComposition) {
        scope.launch { c.sync.state.collect { refresh() } }
    }

    fun refresh() {
        val c = composition()
        val notif = PhoneSettingsRows.notificationAccess(permissions.listenerOn()) {
            permissions.requestPermission(OnboardingPermissions.LISTENER)
        }
        val sync = PhoneSettingsRows.sync(
            state = c?.sync?.state?.value?.takeIf { it.ready },
            linkInstalled = c?.pipes?.linkInstalled() ?: true,
            syncing = syncing,
            note = note,
            onPair = permissions::pairWithLaptop,
            onSyncNow = ::syncNow,
        )
        _state.value = PlatformSettingsUi(connectorRows = listOf(notif), syncRows = listOf(sync))
    }

    private fun syncNow() {
        val c = composition() ?: return
        syncing = true
        note = null
        refresh()
        scope.launch {
            val rep = runCatching { c.sync.syncNow("settings") }.getOrNull()
            note = if (rep == null) {
                "sync failed"
            } else {
                PhoneSettingsRows.syncNote(
                    ok = rep.ok,
                    sessions = rep.sessions.size,
                    sent = rep.sessions.sumOf { it.sent },
                    received = rep.sessions.sumOf { it.received },
                    error = rep.note ?: rep.sessions.firstNotNullOfOrNull { it.error },
                )
            }
            syncing = false
            refresh()
        }
    }
}

/** Device-local UI preferences (not events, never synced): the phone theme, like Desk's desk-settings.json. */
object PhoneUiPrefs {
    private const val PREFS = "vaultflow_ui"
    private const val KEY_THEME = "theme"
    private const val KEY_LABS = "labs"

    fun theme(context: Context): ThemeMode {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_THEME, null)
        return ThemeMode.entries.firstOrNull { it.name == stored } ?: ThemeMode.DARK
    }

    /** Saves [mode] and matches the status / navigation bar icons to it (device pass: white icons on the light theme). */
    fun setTheme(activity: android.app.Activity, mode: ThemeMode) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY_THEME, mode.name) }
        applySystemBars(activity, mode)
    }

    fun applySystemBars(activity: android.app.Activity, mode: ThemeMode = theme(activity)) {
        val systemDark = (activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val light = mode == ThemeMode.LIGHT || (mode == ThemeMode.SYSTEM && !systemDark)
        androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    /** Settings → Labs (OFF by default): early extras (Local MCP, Takeout, Scripts) in navigation. */
    fun labs(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LABS, false)

    fun setLabs(context: Context, on: Boolean) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_LABS, on) }
}

/** Android 13+ notification runtime permission, asked once from the launcher (moved out of MainActivity). */
class NotificationPermissionAsk(private val activity: ComponentActivity) {
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* handled gracefully */ }

    fun requestIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
