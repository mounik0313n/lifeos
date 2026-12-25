package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Slice 8d: list_day / get_stats results under the reply. Untrusted lines are marked "(from a note)". */
@Composable
internal fun AskFacts(facts: List<AskFactUi>) {
    for (f in facts) {
        Text(f.summary, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
        for (l in f.lines.take(MAX_LINES)) {
            Text(
                "• ${l.text}" + if (l.trusted) "" else "  (from a note/notification)",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (f.lines.size > MAX_LINES) Text("… ${f.lines.size - MAX_LINES} more", style = MaterialTheme.typography.labelSmall)
    }
}

/** Slice 8d: `ask_user` question card. The answer starts a new request. */
@Composable
internal fun AskQuestionCard(q: AskQuestionUi, answer: String, running: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(q.question, fontWeight = FontWeight.Bold)
            if (q.options.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (o in q.options) {
                        OutlinedButton(enabled = !running, onClick = { onIntent(BrainToolsIntent.AnswerQuestion(o)) }) { Text(o) }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = answer,
                    onValueChange = { onIntent(BrainToolsIntent.QuestionAnswerChanged(it)) },
                    placeholder = { Text("Your answer") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(enabled = !running && answer.isNotBlank(), onClick = { onIntent(BrainToolsIntent.AnswerQuestion()) }) { Text("Answer") }
                TextButton(onClick = { onIntent(BrainToolsIntent.DismissQuestion) }) { Text("Skip") }
            }
        }
    }
}

/** Slice 8d: a `propose_plan` draft in the Plan tab. Nothing changes until Accept. */
@Composable
internal fun PlanDraftCard(d: PlanDraftUi, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Draft plan · ${d.day} · ${d.scope}", fontWeight = FontWeight.Bold)
            for (b in d.blocks) {
                Text("${IstFormatter.formatTime(b.startAt)}–${IstFormatter.formatTime(b.endAt)}  ${b.title.ifBlank { b.kind }}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "${d.blocks.size} blocks · ${d.supersededCount} moved off · ${d.notTodayCount} not today",
                style = MaterialTheme.typography.labelSmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onIntent(BrainToolsIntent.AcceptDraft(d.id)) }) { Text("Accept") }
                OutlinedButton(onClick = { onIntent(BrainToolsIntent.RejectDraft(d.id)) }) { Text("Reject") }
            }
        }
    }
}

private const val MAX_LINES = 12
