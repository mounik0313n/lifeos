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
        ConnectorsSection(state.connectors, onIntent) // Connectors (hidden when the platform has none)
        // Developer details (moved out of Vault / Ask so day-to-day screens stay jargon-free).
        SectionHeader("Developer", caption = "Technical status for debugging")
        VfCard {
            SettingRow(VfIcons.Sparkle, "Reflex classifier", state.vault.reflexStatus) {
                VfButton("Retrain", { onIntent(VaultIntent.RetrainReflex) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
            }
            VfDivider(Modifier.padding(vertical = VfSpace.m))
            SettingRow(VfIcons.Search, "Semantic search", state.vault.semanticStatus) {
                VfChip(if (state.vault.semanticOn) "On" else "Off", tone = if (state.vault.semanticOn) Tone.AI else Tone.NEUTRAL)
            }
        }    }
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
