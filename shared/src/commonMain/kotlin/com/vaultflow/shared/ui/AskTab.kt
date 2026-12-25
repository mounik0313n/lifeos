package com.vaultflow.shared.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ServerStatus

/** Ask / Agent Console (Slice 8c): brain status, request box, last run, approvals, history. */
@Composable
fun AskTab(state: AskUiState, onIntent: (VaultFlowIntent) -> Unit, updates: BrainUpdatesUiState? = null) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
        state.brain?.let { b -> item(key = "brain") { BrainSection(b, onIntent) } }
        updates?.let { u -> item(key = "updates") { BrainUpdatesSection(u, onIntent) } } // Slice 9c
        item(key = "ask") { AskBox(state, onIntent) }
        state.message?.let { m ->
            item(key = "msg") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    state.lastApprovalSagaId?.let { saga ->
                        TextButton(onClick = { onIntent(AskIntent.UndoSaga(saga)) }) { Text("Undo approval") }
                    }
                    TextButton(onClick = { onIntent(AskIntent.DismissMessage) }) { Text("OK") }
                }
            }
        }
        state.last?.let { last -> item(key = "last") { LastResult(last, onIntent) } }
        state.question?.let { q -> item(key = "question") { AskQuestionCard(q, state.questionAnswer, state.running, onIntent) } } // Slice 8d
        if (state.approvals.isNotEmpty()) {
            item(key = "appr-h") { Text("Approvals (${state.approvals.size})", fontWeight = FontWeight.Bold) }
            items(state.approvals, key = { "appr-" + it.actionId }) { card -> ApprovalCard(card, state, onIntent) }
        }
        if (state.history.isNotEmpty()) {
            item(key = "hist-h") { Text("History", fontWeight = FontWeight.Bold) }
            items(state.history, key = { "run-" + it.runId }) { run -> RunRow(run, state.expandedRunId == run.runId, onIntent) }
        }
    }
}

@Composable
private fun BrainSection(b: BrainStatus, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Brain: ${b.modelId.ifBlank { "local model" }}", fontWeight = FontWeight.Medium)
                val lat = b.lastLatencyMs?.let { " · last ${it} ms" }.orEmpty()
                val tps = b.lastTokensPerSecond?.let { " · ${(it * 10).toInt() / 10.0} tok/s" }.orEmpty()
                Text(
                    "model ${b.model.name.lowercase()} · server ${b.server.name.lowercase()}" +
                        (if (b.attached) " (attached)" else "") + lat + tps,
                    style = MaterialTheme.typography.labelSmall,
                )
                b.detail?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            }
            if (b.server == ServerStatus.READY || b.server == ServerStatus.STARTING) {
                OutlinedButton(onClick = { onIntent(AskIntent.BrainStop) }) { Text("Stop") }
            } else {
                Button(onClick = { onIntent(AskIntent.BrainStart) }) { Text("Start") }
            }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = { onIntent(AskIntent.BrainRefresh) }) { Text("Verify") }
        }
    }
}

@Composable
private fun AskBox(state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = state.input,
            onValueChange = { onIntent(AskIntent.InputChanged(it)) },
            placeholder = { Text("Ask (e.g. remind me tomorrow 5pm to call the bank)") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Button(enabled = !state.running && state.input.isNotBlank(), onClick = { onIntent(AskIntent.Submit) }) {
            Text(if (state.running) "Thinking…" else "Ask")
        }
    }
}

@Composable
private fun LastResult(last: AskResultUi, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            last.reply?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            AskFacts(last.facts) // Slice 8d
            if (last.draftIds.isNotEmpty()) Text("Draft plan ready: accept it in the Plan tab.", style = MaterialTheme.typography.bodySmall)
            Text("${last.outcome} · ${last.latencyMs} ms", style = MaterialTheme.typography.labelSmall)
            for (s in last.steps) StepLine(s)
            if (last.canUndo) {
                TextButton(onClick = { onIntent(AskIntent.UndoSaga(last.runId)) }) { Text("Undo this run") }
            }
        }
    }
}

@Composable
private fun StepLine(s: AskStepUi) {
    val reason = if (s.note.isNotBlank()) " — ${s.note}" else ""
    Text(
        "${s.stepId} ${s.tool}: ${s.outcome} [${s.risk}]$reason",
        style = MaterialTheme.typography.labelMedium,
    )
    if (s.argShape.isNotBlank() || s.sources.isNotEmpty()) {
        Text(
            "   args ${s.argShape.ifBlank { "-" }} · sources ${s.sources.joinToString(",").ifBlank { "-" }}",
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

private fun riskColor(risk: String): Color = when (risk) {
    "LOW" -> Color(0xFF2E7D32)
    "MEDIUM" -> Color(0xFFF9A825)
    "HIGH" -> Color(0xFFE65100)
    else -> Color(0xFFB71C1C)
}

@Composable
private fun ApprovalCard(card: ApprovalCardUi, state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = riskColor(card.risk).copy(alpha = 0.12f)),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text("${card.tool} · risk ${card.risk}", color = riskColor(card.risk), fontWeight = FontWeight.Bold)
            Text(
                "Why: step ${card.planStep}${if (card.why.isNotBlank()) " — ${card.why}" else ""} · sources ${card.sources.joinToString(",")}",
                style = MaterialTheme.typography.labelSmall,
            )
            Spacer(Modifier.height(4.dp))
            Text("Before: " + card.before.joinToString("; ").ifBlank { "-" }, style = MaterialTheme.typography.bodySmall)
            Text("After:  " + card.after.joinToString("; ").ifBlank { "-" }, style = MaterialTheme.typography.bodySmall)
            card.previewError?.let { Text("Cannot apply as-is: $it", color = MaterialTheme.colorScheme.error) }
            Text("Expires ${IstFormatter.formatShort(card.expiresAt)}", style = MaterialTheme.typography.labelSmall)
            if (state.editingActionId == card.actionId) {
                for ((k, v) in state.editDraft) {
                    OutlinedTextField(
                        value = v,
                        onValueChange = { onIntent(AskIntent.EditArg(k, it)) },
                        label = { Text(k) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row {
                    Button(onClick = { onIntent(AskIntent.SaveEdit) }) { Text("Save & approve") }
                    TextButton(onClick = { onIntent(AskIntent.CancelEdit) }) { Text("Cancel") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(enabled = card.previewError == null, onClick = { onIntent(AskIntent.Approve(card.actionId)) }) { Text("Approve") }
                    OutlinedButton(onClick = { onIntent(AskIntent.StartEdit(card.actionId)) }) { Text("Edit") }
                    TextButton(onClick = { onIntent(AskIntent.Reject(card.actionId)) }) { Text("Reject") }
                    if (state.approvals.count { it.runId == card.runId } > 1) {
                        TextButton(onClick = { onIntent(AskIntent.ApproveRun(card.runId)) }) { Text("Approve all in run") }
                    }
                }
            }
        }
    }
}

@Composable
private fun RunRow(run: AskRunUi, expanded: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable { onIntent(AskIntent.ToggleRun(run.runId)) }) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text(
                "${IstFormatter.formatShort(run.at)} · ${run.outcome} · ${run.steps.size} step(s) · ${run.latencyMs} ms · ${run.model}",
                style = MaterialTheme.typography.labelMedium,
            )
            if (expanded) {
                for (s in run.steps) StepLine(s)
                if (run.canUndo) {
                    TextButton(onClick = { onIntent(AskIntent.UndoSaga(run.runId)) }) { Text("Undo run") }
                }
            }
        }
    }
}
