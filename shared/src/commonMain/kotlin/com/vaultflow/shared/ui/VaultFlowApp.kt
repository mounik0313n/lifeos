package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun VaultFlowApp(
    state: VaultFlowUiState,
    onIntent: (VaultFlowIntent) -> Unit,
    onInputFocused: (() -> Unit)? = null,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(state.focusCaptureNonce) {
        if (state.focusCaptureNonce > 0) {
            focusRequester.requestFocus()
            onInputFocused?.invoke()
        }
    }

    LaunchedEffect(state.plan.undo) {
        val prompt = state.plan.undo ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = prompt.label,
            actionLabel = "Undo",
            duration = SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed) {
            onIntent(VaultFlowIntent.UndoPlanChange(prompt))
        } else {
            onIntent(VaultFlowIntent.DismissPlanUndo)
        }
    }

    LaunchedEffect(state.undoPrompt) {
        val prompt = state.undoPrompt ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = "Captured: ${prompt.label}",
            actionLabel = "Undo",
            duration = SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed) {
            onIntent(VaultFlowIntent.UndoLast(prompt))
        } else {
            onIntent(VaultFlowIntent.DismissUndo)
        }
    }

    MaterialTheme {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp),
            ) {
                HeaderRow(state, onIntent)
                Spacer(Modifier.height(12.dp))
                CaptureBar(state, focusRequester, onIntent)
                Spacer(Modifier.height(12.dp))
                if (state.warnings.isNotEmpty()) {
                    WarningsStrip(state.warnings, state.guardian.incidents, onIntent)
                    Spacer(Modifier.height(8.dp))
                }
                if (state.selectedTab != VaultFlowTab.HEALTH && (state.deadLetters.isNotEmpty() || state.quarantine.isNotEmpty())) {
                    H2Banners(state, onIntent) // H2: capture failed — Retry · clock-skew Accept / Discard
                    Spacer(Modifier.height(8.dp))
                }
                if (state.cards.isNotEmpty()) {
                    CardsStrip(state.cards) { onIntent(VaultFlowIntent.DismissCard(it)) }
                    Spacer(Modifier.height(8.dp))
                }
                if (state.selectedTab == VaultFlowTab.NOW) {
                    state.morningPack?.let { MorningPackCard(it, onIntent) } // Slice 9b
                }
                val displayed = if (state.selectedTab == VaultFlowTab.NOW) state.nowItems else state.inboxItems
                if (state.selectedTab == VaultFlowTab.NIGHT) {
                    NightTab(state.night, onIntent) // Slice 9b
                } else if (state.selectedTab == VaultFlowTab.PLAN) {
                    PlanTab(state.plan, onIntent)
                } else if (state.selectedTab == VaultFlowTab.ASK) {
                    AskTab(state.ask, onIntent, state.brainUpdates) // Slice 9c: + Brain / Updates
                } else if (state.selectedTab == VaultFlowTab.GOALS) {
                    GoalsTab(state.goals, onIntent) // Slice 5a
                } else if (state.selectedTab == VaultFlowTab.VAULT) {
                    VaultTab(state.vault, state.goals.projects, onIntent) // Slice 9a
                } else if (state.selectedTab == VaultFlowTab.HEALTH) {
                    GuardianTab(state, onIntent) // H2
                } else if (displayed.isEmpty()) {
                    Text(
                        text = if (state.selectedTab == VaultFlowTab.NOW) {
                            "Nothing for Now. Capture something above."
                        } else {
                            "Inbox is empty."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                } else {
                    state.goals.message?.let { msg ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onIntent(GoalsIntent.DismissGoalsMessage) }) { Text("OK") }
                        }
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(displayed, key = { it.id }) { item ->
                            TaskItemCard(item, state.goals.projects, onIntent) // Slice 5a: done / edit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderRow(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                text = "VaultFlow ${state.appLabel}",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = if (state.dbReady) "Local encrypted DB ready" else "Opening DB… (capture queued)",
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Row {
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.NOW)) }) {
                Text(
                    text = "Now (${state.nowItems.size})",
                    fontWeight = if (state.selectedTab == VaultFlowTab.NOW) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }) {
                Text(
                    text = "Plan (${state.plan.blocks.size})",
                    fontWeight = if (state.selectedTab == VaultFlowTab.PLAN) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.INBOX)) }) {
                Text(
                    text = "Inbox (${state.inboxItems.size})",
                    fontWeight = if (state.selectedTab == VaultFlowTab.INBOX) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.ASK)) }) {
                Text(
                    text = "Ask (${state.ask.approvals.size})",
                    fontWeight = if (state.selectedTab == VaultFlowTab.ASK) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.GOALS)) }) {
                Text(
                    text = "Goals",
                    fontWeight = if (state.selectedTab == VaultFlowTab.GOALS) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.VAULT)) }) {
                Text(
                    text = "Vault",
                    fontWeight = if (state.selectedTab == VaultFlowTab.VAULT) FontWeight.Bold else FontWeight.Normal,
                )
            }
            TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.NIGHT)) }) { // Slice 9b
                Text("Night", fontWeight = if (state.selectedTab == VaultFlowTab.NIGHT) FontWeight.Bold else FontWeight.Normal)
            }
            if (state.guardian.available) { // H2: only where Guardian runs (Desk in this build)
                val bad = state.guardian.incidents.size
                TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.HEALTH)) }) {
                    Text(
                        text = if (bad == 0) "Health" else "Health ($bad)",
                        fontWeight = if (state.selectedTab == VaultFlowTab.HEALTH) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptureBar(
    state: VaultFlowUiState,
    focusRequester: FocusRequester,
    onIntent: (VaultFlowIntent) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = state.captureInput,
            onValueChange = { onIntent(VaultFlowIntent.CaptureInputChanged(it)) },
            placeholder = { Text("Capture task (e.g. Kal 5 baje call)") },
            singleLine = true,
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = {
                if (state.captureInput.isNotBlank()) {
                    onIntent(VaultFlowIntent.SubmitCapture(source = "app"))
                }
            },
        ) {
            Text("Add")
        }
    }
}

@Composable
private fun WarningsStrip(warnings: List<WarningUiModel>, incidents: List<IncidentUi>, onIntent: (VaultFlowIntent) -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            for (w in warnings) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val guardianText = if (w.kind == "guardian") incidents.firstOrNull { it.componentId == w.scope }?.summary else null
                    Text(
                        text = guardianText ?: "Warning [${w.kind}]: ${w.messageCode}",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                    // H2: every warning card that has a resolve path gets its button.
                    when (w.kind) {
                        "local_clock_jump" -> TextButton(onClick = { onIntent(GuardianIntent.TrustClock) }) { Text("Trust clock") }
                        "guardian" -> TextButton(onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.HEALTH)) }) { Text("Fix") }
                        "skew_quarantine" -> {
                            TextButton(onClick = { onIntent(GuardianIntent.AcceptQuarantine(w.scope)) }) { Text("Accept") }
                            TextButton(onClick = { onIntent(GuardianIntent.DiscardQuarantine(w.scope)) }) { Text("Discard") }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun CardsStrip(cards: List<CardUiModel>, onDismiss: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (c in cards) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${c.kind}${c.ref?.let { ": $it" } ?: ""}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { onDismiss(c.id) }) {
                        Text("Dismiss")
                    }
                }
            }
        }
    }
}
