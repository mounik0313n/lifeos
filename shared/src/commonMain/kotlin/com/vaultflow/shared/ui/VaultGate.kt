package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.theme.SaathiMark
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * laptop-bugfixes: what the app shows before the vault is loaded. Never an empty Inbox / setup flow while the data
 * is not open: "Opening your data…" while the runtime opens it, "Couldn't open your data · Retry" after the open and
 * its automatic re-try both failed. Null = the vault is open (or this state is not runtime-driven, e.g. previews).
 */
enum class VaultGate { OPENING, FAILED }

fun vaultGate(state: VaultFlowUiState): VaultGate? = when {
    state.vaultError != null -> VaultGate.FAILED
    state.vaultOpening && !state.dbReady -> VaultGate.OPENING
    else -> null
}

@Composable
fun VaultGateScreen(gate: VaultGate, onRetry: () -> Unit) {
    val c = Vf.colors
    Box(Modifier.fillMaxSize().background(c.bg).padding(VfSpace.xxl), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        ) {
            SaathiMark(56.dp, color = if (gate == VaultGate.FAILED) c.textFaint else c.accent)
            Spacer(Modifier.height(VfSpace.s))
            when (gate) {
                VaultGate.OPENING -> Text(tr(S.VAULT_OPENING), style = Vf.type.body, color = c.textMuted, textAlign = TextAlign.Center)
                VaultGate.FAILED -> {
                    Text(tr(S.VAULT_FAILED_TITLE), style = Vf.type.title, color = c.text, textAlign = TextAlign.Center)
                    Text(tr(S.VAULT_FAILED_BODY), style = Vf.type.bodySmall, color = c.textMuted, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(VfSpace.s))
                    VfButton(tr(S.VAULT_RETRY), onRetry, Modifier.widthIn(min = 160.dp), kind = ButtonKind.PRIMARY, touch = true)
                }
            }
        }
    }
}
