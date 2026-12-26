package com.vaultflow.shared.ui

import com.vaultflow.shared.sync.PhoneSyncUiState

/** One button on a [PlatformSettingRow]; [onClick] is the platform's handler (OS screen, own activity, service call). */
data class PlatformSettingAction(val label: String, val primary: Boolean = false, val onClick: () -> Unit)

/**
 * A platform-only Settings row the shared Settings screen draws without knowing the platform (content-free:
 * names, a granted/paired status, times). Phone: notification access (UPI) and Sync. Desk passes none.
 */
data class PlatformSettingRow(
    val id: String,
    val title: String,
    val body: String,
    val status: String,
    val ok: Boolean,
    val actions: List<PlatformSettingAction> = emptyList(),
)

/** The optional platform rows slot of Settings. Empty (the default) = nothing extra is drawn. */
data class PlatformSettingsUi(
    /** Appended to Settings → Connectors. */
    val connectorRows: List<PlatformSettingRow> = emptyList(),
    /** Drawn as their own "Sync" card. */
    val syncRows: List<PlatformSettingRow> = emptyList(),
)

/** Phone rows for [PlatformSettingsUi] (pure; host-tested). The phone composition root supplies the handlers. */
object PhoneSettingsRows {
    const val NOTIFICATION_ACCESS = "notification_access"
    const val SYNC = "sync"

    fun notificationAccess(granted: Boolean, open: () -> Unit): PlatformSettingRow = PlatformSettingRow(
        id = NOTIFICATION_ACCESS,
        title = "Notification access",
        body = "Counts mail alerts per hour for your patterns; never reads the subject or text. Codes and OTPs are dropped.",
        status = if (granted) "Granted" else "Not granted",
        ok = granted,
        actions = listOf(PlatformSettingAction(if (granted) "Change" else "Allow", primary = !granted, onClick = open)),
    )

    /**
     * Sync with the laptop: paired peer or "Not paired", the last successful sync, [Pair] (the QR scanner) and
     * [Sync now] (only when paired, LINK installed and nothing is running). [state] null = sync still starting.
     */
    fun sync(
        state: PhoneSyncUiState?,
        linkInstalled: Boolean,
        syncing: Boolean,
        note: String?,
        onPair: () -> Unit,
        onSyncNow: () -> Unit,
        formatTime: (Long) -> String = IstFormatter::formatShort,
    ): PlatformSettingRow {
        val pair = PlatformSettingAction("Pair", primary = state != null && state.peers.isEmpty(), onClick = onPair)
        if (state == null) return PlatformSettingRow(SYNC, "Sync", "Starting sync…", "Starting", ok = false, actions = listOf(pair))
        val peers = state.peers
        val lastOk = (peers.mapNotNull { it.state?.lastOkAtMs } + listOfNotNull(state.lastSession?.takeIf { it.ok }?.startedAtMs)).maxOrNull()
        val lastFailed = state.lastSession?.let { !it.ok } == true
        val body = buildList {
            // Screens audit 2026-12-26: no node ids on screen ("Linked to your laptop", not "Paired with n_391cb…").
            add(if (peers.isEmpty()) "Not paired" else if (peers.size == 1) "Linked to your laptop" else "Linked to ${peers.size} devices")
            if (peers.isNotEmpty()) add(lastOk?.let { "last sync " + formatTime(it) } ?: "never synced")
            if (!linkInstalled) add("install the ${com.vaultflow.shared.AppBrand.LINK_NAME} app to sync")
            note?.let { add(it) }
        }.joinToString(" · ")
        val status = when {
            !linkInstalled -> "Link missing"
            peers.isEmpty() -> "Not paired"
            syncing -> "Syncing…"
            lastFailed -> "Last sync failed"
            else -> "Linked"
        }
        val actions = buildList {
            add(pair)
            if (peers.isNotEmpty() && linkInstalled && !syncing) add(PlatformSettingAction("Sync now", primary = true, onClick = onSyncNow))
        }
        return PlatformSettingRow(SYNC, "Sync", body, status, ok = linkInstalled && peers.isNotEmpty() && !lastFailed, actions = actions)
    }

    /** "Sync now" result for the row's note (content-free: counts or the error class). */
    fun syncNote(ok: Boolean, sessions: Int, sent: Int, received: Int, error: String?): String = when {
        error == "sync_disabled" -> "sync is not running yet"
        sessions == 0 -> "no laptop reachable"
        ok -> "synced: sent $sent, received $received"
        else -> "sync failed" + (error?.let { ": ${it.substringBefore(':')}" } ?: "")
    }
}

/** Settings capability gates (pure; host-tested). */
object SettingsGates {
    /** "Developer" (Reflex retrain, semantic search) only where the Night Mind brain tooling is wired (Desk). */
    fun showsDeveloper(state: VaultFlowUiState): Boolean = state.night.available
}
