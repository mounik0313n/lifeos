package com.vaultflow.shared.ui

import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.i18n.UiLang
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Settings (UI-only): theme override (System / Light / Dark) and read-only device facts.
 * The theme choice is session-local until a settings store exists; it never touches the event log.
 */
@Composable
internal fun SettingsScreen(
    state: VaultFlowUiState,
    theme: ThemeMode,
    onTheme: (ThemeMode) -> Unit,
    onIntent: (VaultFlowIntent) -> Unit = {},
    /** Onboarding: re-opens the 3-minute setup (null = hidden). */
    onRunSetup: (() -> Unit)? = null,
    /** Platform-only rows (phone: notification access, sync); empty = none. */
    platform: PlatformSettingsUi = PlatformSettingsUi(),
    /** Labs (device-local UI pref, OFF by default): shows the half-done extras in navigation. */
    labs: Boolean = false,
    onLabs: (Boolean) -> Unit = {},
) {
    Column(Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
        if (onRunSetup != null) VfCard {
            SettingRow(VfIcons.Target, tr(S.SET_YOUR_SETUP), tr(S.SET_YOUR_SETUP_BODY)) {
                VfButton(tr(S.SET_RUN_SETUP), onRunSetup, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
            }
        }
        // UI language (docs/plans/ui-language.md): one Undoable profile.set; task text is never translated.
        VfCard {
            SettingRow(VfIcons.Sparkle, tr(S.SET_LANGUAGE), tr(S.SET_LANGUAGE_BODY)) {
                Segmented(
                    UiLang.entries.map { it to it.nativeName },
                    UiLang.fromCode(state.language),
                    { onIntent(VaultFlowIntent.SetLanguage(it.code)) },
                    description = tr(S.SET_LANGUAGE),
                )
            }
        }
        VfCard {
            SettingRow(VfIcons.Sun, tr(S.SET_APPEARANCE), tr(S.SET_APPEARANCE_BODY)) {
                Segmented(
                    listOf(ThemeMode.SYSTEM to tr(S.SET_THEME_SYSTEM), ThemeMode.LIGHT to tr(S.SET_THEME_LIGHT), ThemeMode.DARK to tr(S.SET_THEME_DARK)),
                    theme,
                    onTheme,
                    description = "Theme",
                )
            }
        }
        VfCard {
            SettingRow(VfIcons.Sparkle, "Labs", if (Vf.compact) "Show early features: Skill map." else "Show early features: Local MCP, Skill map, Takeout import, Scripts.") {
                Segmented(listOf(false to "Off", true to "On"), labs, onLabs, description = "Labs")
            }
        }
        // Assistant self-updates: an audit view only (never in the Ask thread). Count + last result; details fold out.
        if (labs) AssistantUpdatesCard(state.brainUpdates, onIntent)
        VfCard {
            SettingRow(VfIcons.Database, "Vault", if (state.dbReady) "SQLCipher database open on this device." else state.dbError ?: "Opening…") {
                VfChip(if (state.dbReady) "Ready" else "Opening", tone = if (state.dbReady) Tone.SUCCESS else Tone.WARNING)
            }
            VfDivider(Modifier.padding(vertical = VfSpace.m))
            SettingRow(VfIcons.Shield, "Network", "This app keeps your data on your devices. No accounts, no telemetry.") {
                VfChip("Offline-first", tone = Tone.ACCENT)
            }
            if (!Vf.compact) VfDivider(Modifier.padding(vertical = VfSpace.m))
            if (!Vf.compact) SettingRow(VfIcons.Command, "Keyboard", "Ctrl 1–9 switch screens · Ctrl K search · Enter adds a capture.") {
                VfChip(state.appLabel)
            }
        }
        ConnectorsSection(state.connectors, onIntent, platform.connectorRows) // Connectors (hidden when the platform has none)
        DataToolsSection(state.dataTools, onIntent) // Data: starter pack + remove test data (DataToolsSection.kt)
        if (platform.syncRows.isNotEmpty()) {
            SectionHeader("Sync", caption = "Phone and laptop, end-to-end encrypted, on your own network.")
            PlatformRowsCard(platform.syncRows)
        }
        // Developer details (moved out of Vault / Ask so day-to-day screens stay jargon-free); only where wired.
        if (SettingsGates.showsDeveloper(state)) SectionHeader("Developer", caption = "Technical status for debugging")
        if (SettingsGates.showsDeveloper(state)) VfCard {
            SettingRow(VfIcons.Sparkle, "Reflex classifier", state.vault.reflexStatus) {
                VfButton("Retrain", { onIntent(VaultIntent.RetrainReflex) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
            }
            VfDivider(Modifier.padding(vertical = VfSpace.m))
            SettingRow(VfIcons.Search, "Semantic search", state.vault.semanticStatus) {
                VfChip(if (state.vault.semanticOn) "On" else "Off", tone = if (state.vault.semanticOn) Tone.AI else Tone.NEUTRAL)
            }
        }    }
}

/** A card of [PlatformSettingRow]s: title, body, status chip and the row's buttons. */
@Composable
internal fun PlatformRowsCard(rows: List<PlatformSettingRow>) {
    VfCard {
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            rows.forEachIndexed { i, r ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                PlatformRow(r)
            }
        }
    }
}

@Composable
internal fun PlatformRow(r: PlatformSettingRow) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.title, style = Vf.type.bodyStrong, color = Vf.colors.text)
                Text(r.body, style = Vf.type.bodySmall, color = Vf.colors.textMuted)
            }
            Spacer(Modifier.width(VfSpace.s))
            VfChip(r.status, tone = if (r.ok) Tone.SUCCESS else Tone.WARNING)
        }
        if (r.actions.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (a in r.actions) VfButton(a.label, a.onClick, kind = if (a.primary) ButtonKind.PRIMARY else ButtonKind.GHOST, compact = true)
        }
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, body: String, trailing: @Composable () -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconM))
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.bodyStrong, color = c.text)
            Text(body, style = Vf.type.bodySmall, color = c.textMuted)
        }
        Spacer(Modifier.width(VfSpace.m))
        trailing()
    }
}
