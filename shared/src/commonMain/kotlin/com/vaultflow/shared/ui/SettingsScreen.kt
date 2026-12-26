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
    Column(Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        // Screens audit 2026-12-26: grouped (General · Your data · Connectors · Sync · Labs), plain words, tech behind Details.
        SectionHeader(tr(S.SET_GROUP_GENERAL))
        VfCard {
            if (onRunSetup != null) {
                SettingRow(VfIcons.Target, tr(S.SET_YOUR_SETUP), tr(S.SET_YOUR_SETUP_BODY), stackTrailing = Vf.compact) { // phone: button under the text (it squeezed the text to 5 lines)
                    VfButton(tr(S.SET_RUN_SETUP), onRunSetup, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
                }
                VfDivider(Modifier.padding(vertical = VfSpace.m))
            }
            // UI language (docs/plans/ui-language.md): one Undoable profile.set; task text is never translated.
            SettingRow(VfIcons.Sparkle, tr(S.SET_LANGUAGE), tr(S.SET_LANGUAGE_BODY), stackTrailing = Vf.compact) {
                Segmented(
                    UiLang.entries.map { it to it.nativeName },
                    UiLang.fromCode(state.language),
                    { onIntent(VaultFlowIntent.SetLanguage(it.code)) },
                    description = tr(S.SET_LANGUAGE),
                )
            }
            VfDivider(Modifier.padding(vertical = VfSpace.m))
            SettingRow(VfIcons.Sun, tr(S.SET_APPEARANCE), tr(S.SET_APPEARANCE_BODY), stackTrailing = Vf.compact) {
                Segmented(
                    listOf(ThemeMode.SYSTEM to tr(S.SET_THEME_SYSTEM), ThemeMode.LIGHT to tr(S.SET_THEME_LIGHT), ThemeMode.DARK to tr(S.SET_THEME_DARK)),
                    theme,
                    onTheme,
                    description = tr(S.SET_APPEARANCE),
                )
            }
            if (!Vf.compact) {
                VfDivider(Modifier.padding(vertical = VfSpace.m))
                SettingRow(VfIcons.Command, "Keyboard", "Ctrl 1–7 switch screens · Ctrl K search · Enter adds a capture.") {}
            }
        }
        SectionHeader(tr(S.SET_GROUP_DATA))
        VfCard {
            SettingRow(VfIcons.Database, tr(S.SET_VAULT), if (state.dbReady) tr(S.SET_VAULT_BODY) else state.dbError ?: "Opening…") {
                VfChip(if (state.dbReady) "Ready" else "Opening", tone = if (state.dbReady) Tone.SUCCESS else Tone.WARNING)
            }
            VfDivider(Modifier.padding(vertical = VfSpace.m))
            SettingRow(VfIcons.Shield, tr(S.SET_PRIVACY), tr(S.SET_PRIVACY_BODY)) {}
        }
        ConnectorsSection(state.connectors, onIntent, platform.connectorRows) // Connectors (hidden when the platform has none)
        DataToolsSection(state.dataTools, onIntent) // Data: starter pack + remove test data (DataToolsSection.kt)
        if (state.night.backupAvailable) BackupsSection(state.night, onIntent) // Backups + recovery key (moved from Night)
        if (platform.syncRows.isNotEmpty()) {
            SectionHeader("Sync", caption = "Phone and laptop, privately, on your own network.")
            PlatformRowsCard(platform.syncRows)
        }
        SectionHeader(tr(S.SET_GROUP_LABS))
        VfCard {
            SettingRow(VfIcons.Sparkle, tr(S.SET_GROUP_LABS), tr(S.SET_LABS_BODY) + if (Vf.compact) "" else " Local MCP, Takeout import, Scripts.") {
                Segmented(listOf(false to "Off", true to "On"), labs, onLabs, description = tr(S.SET_GROUP_LABS))
            }
            // Technical status (Desk only, where the night tooling is wired): collapsed so day-to-day Settings stay plain.
            if (SettingsGates.showsDeveloper(state)) {
                VfDivider(Modifier.padding(vertical = VfSpace.m))
                com.vaultflow.shared.ui.kit.DetailsDisclosure(label = "Technical details", hideLabel = "Hide technical details") {
                    SettingRow(VfIcons.Sparkle, "Sorting of new captures", state.vault.reflexStatus) {
                        VfButton("Retrain", { onIntent(VaultIntent.RetrainReflex) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
                    }
                    VfDivider(Modifier.padding(vertical = VfSpace.s))
                    SettingRow(VfIcons.Search, "Search by similar words", state.vault.semanticStatus) {
                        VfChip(if (state.vault.semanticOn) "On" else "Off", tone = if (state.vault.semanticOn) Tone.ACCENT else Tone.NEUTRAL)
                    }
                }
            }
        }
        // Assistant self-updates: an audit view only (never in the Ask thread). Count + last result; details fold out.
        if (labs) AssistantUpdatesCard(state.brainUpdates, onIntent)
    }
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

/** One settings row: icon, title, one plain line; [trailing] control at the end, or under the text on narrow phones. */
@Composable
private fun SettingRow(icon: ImageVector, title: String, body: String, stackTrailing: Boolean = false, trailing: @Composable () -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconM))
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.bodyStrong, color = c.text)
            Text(body, style = Vf.type.bodySmall, color = c.textMuted)
            if (stackTrailing) Row(Modifier.padding(top = VfSpace.s)) { trailing() }
        }
        if (!stackTrailing) {
            Spacer(Modifier.width(VfSpace.m))
            trailing()
        }
    }
}
