package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Slice 9a Vault tab: hybrid search (keyword + semantic + linked), recent items when the box is empty,
 * Reflex ClarifyCards (one question, 2–3 options). Opening a result uses the shared [TaskItemCard] editor.
 */
@Composable
fun VaultTab(vault: VaultUiState, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = vault.query,
            onValueChange = { onIntent(VaultIntent.QueryChanged(it)) },
            label = { Text("Search your vault") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(vault.semanticStatus, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { onIntent(VaultIntent.RetrainReflex) }) { Text("Retrain Reflex") }
        }
        Text(vault.reflexStatus, style = MaterialTheme.typography.labelSmall)
        vault.message?.let { msg ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(VaultIntent.DismissVaultMessage) }) { Text("OK") }
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            if (vault.query.isBlank()) {
                items(vault.clarify, key = { "clarify-" + it.id }) { c -> ClarifyCardView(c, onIntent) }
            }
            val rows = if (vault.query.isBlank()) vault.recent else vault.results
            if (vault.query.isBlank() && rows.isNotEmpty()) {
                item(key = "recent-header") { Text("Recent", style = MaterialTheme.typography.titleSmall) }
            }
            if (vault.searching && vault.results.isEmpty()) {
                item(key = "searching") { Text("Searching…", style = MaterialTheme.typography.bodySmall) }
            }
            items(rows, key = { "r-" + it.item.id }) { r ->
                Column {
                    TaskItemCard(r.item, projects, onIntent)
                    WhyLine(r)
                }
            }
        }
    }
}

@Composable
private fun WhyLine(r: VaultResultUiModel) {
    val parts = buildList {
        r.projectTitle?.let { add("project: $it") }
        if (r.reasons.isNotEmpty()) add("why: " + r.reasons.joinToString(" + "))
        r.linkedVia?.let { add("via $it") }
        if (!r.trusted) add("external source")
    }
    if (parts.isNotEmpty()) {
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 12.dp, top = 2.dp))
    }
}

@Composable
private fun ClarifyCardView(c: ClarifyUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(c.question, style = MaterialTheme.typography.bodyMedium)
            Text(c.itemTitle, style = MaterialTheme.typography.labelSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (o in c.options) OutlinedButton(onClick = { onIntent(VaultIntent.AnswerClarify(c.id, o)) }) { Text(o) }
                TextButton(onClick = { onIntent(VaultIntent.DismissClarify(c.id)) }) { Text("Skip") }
            }
        }
    }
}
