package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.IstFormatter

/**
 * Desk Settings → Rules (Slice 10, ARCHITECTURE §10): every rule with its "suggest" switch
 * ("stop suggesting this" = off), today's nudge budget, and today's nudge cards.
 */
@Composable
internal fun RulesPanel(controller: DeskController) {
    val s by controller.state.collectAsState()
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text("Settings · Rules", style = MaterialTheme.typography.titleLarge)
            Text(
                "Suggestions share one budget: ${s.ruleNudgesToday}/${s.maxNudgesPerDay} used today · quiet ${s.settings?.settings?.let { "${it.quietHoursStart}–${it.quietHoursEnd}" } ?: "22:30–06:30"} IST · " +
                    "rules act only through the same approval gates as the assistant.",
                style = MaterialTheme.typography.bodySmall,
            )
            LinearProgressIndicator(
                progress = { (s.ruleNudgesToday.toFloat() / s.maxNudgesPerDay.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
        if (s.ruleCards.isNotEmpty()) {
            item { Text("Today's suggestions", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
            items(s.ruleCards, key = { "n:" + it.nudgeId }) { n ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(n.title, style = MaterialTheme.typography.titleSmall)
                            Text(n.text, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { controller.setRuleSuggesting(n.ruleId, false) }) { Text("Stop suggesting this") }
                        TextButton(onClick = { controller.dismissRuleCard(n.nudgeId) }) { Text("Dismiss") }
                    }
                }
            }
        }
        item { Text("Rules", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
        if (!s.ready) item { Text("Starting...") }
        items(s.rules, key = { "r:" + it.id }) { r ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(r.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        r.lastFiredAt?.let { "last ${IstFormatter.formatTime(it)} · ${r.fires}×" } ?: "never fired",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Switch(checked = !r.muted, onCheckedChange = { controller.setRuleSuggesting(r.id, it) })
            }
        }
    }
}
