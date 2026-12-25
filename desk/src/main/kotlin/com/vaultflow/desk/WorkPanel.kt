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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.engines.PlannedVsActual
import com.vaultflow.shared.engines.WorkSpan
import com.vaultflow.shared.ui.IstFormatter

private fun mins(seconds: Int): String = if (seconds < 60) "${seconds}s" else "${seconds / 60}m"

/** Desk-only Work tab: today's work timeline, planned vs actual, nudge state, sensor status. */
@Composable
internal fun WorkPanel(controller: DeskController) {
    val s by controller.state.collectAsState()
    val view = s.timeline
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            Text("Work · ${view?.day ?: "today"} (IST)", style = MaterialTheme.typography.titleLarge)
            Text(
                buildString {
                    append(if (!s.ready) "Starting..." else if (s.sensorOk) "Sensor running" else "Sensor error (will retry)")
                    s.lastSampleAtMs?.let { append(" · last sample ${IstFormatter.formatTime(it)}") }
                    append(" · hotkey ${s.settings?.settings?.hotkey ?: "?"} ${if (s.hotkeyRegistered) "on" else "NOT registered"}")
                    if (view != null) append(" · active ${mins(view.activeSeconds)}, distraction ${mins(view.distractionSeconds)}")
                    append(" · nudges today ${s.nudgesToday}/${s.settings?.settings?.maxNudgesPerDay ?: 3}")
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Now: ${blockSummary(s.currentBlock, System.currentTimeMillis())} · drift: ${s.lastDecisionReason.ifEmpty { "-" }}", style = MaterialTheme.typography.bodySmall)
        }
        s.lastNudge?.let { n ->
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Drift: ${n.distractionSeconds / 60} min on ${n.nudgeKey} during \"${n.block?.title ?: ""}\"", modifier = Modifier.weight(1f))
                        TextButton(onClick = { n.nudgeKey?.let(controller::muteKey) }) { Text("Stop suggesting ${n.nudgeKey}") }
                    }
                }
            }
        }
        if (s.mutedKeys.isNotEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Muted:", style = MaterialTheme.typography.bodySmall)
                    for (k in s.mutedKeys.sorted()) {
                        TextButton(onClick = { controller.unmuteKey(k) }) { Text("$k (allow again)") }
                    }
                }
            }
        }
        item { Text("Planned vs actual", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
        val pva = view?.plannedVsActual.orEmpty()
        if (pva.isEmpty()) item { Text("No plan blocks today. Open the Plan tab or type /plan in the command bar.") }
        items(pva, key = { "p:" + it.blockId }) { PlannedRow(it) }
        item { Text("Timeline", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
        val spans = view?.spans.orEmpty()
        if (spans.isEmpty()) item { Text("No activity recorded yet today (buckets are written every 5 minutes).") }
        items(spans, key = { "s:${it.startMs}:${it.app}:${it.repo}" }) { SpanRow(it) }
        item {
            Column(Modifier.padding(top = 12.dp)) {
                Text("Settings file: ${s.settingsPath}", style = MaterialTheme.typography.bodySmall)
                s.settings?.errors?.forEach { Text("Warning: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { controller.reloadSettings() }) { Text("Reload settings") }
            }
        }
    }
}

@Composable
private fun PlannedRow(p: PlannedVsActual) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp)) {
            Text(
                "${IstFormatter.formatTime(p.startMs)}–${IstFormatter.formatTime(p.endMs)}  ${p.plannedTitle}" +
                    (p.plannedProjectId?.let { "  [project $it]" } ?: ""),
                fontWeight = FontWeight.Bold,
            )
            Text("Actual: ${p.verdict} · active ${mins(p.activeSeconds)} · distraction ${mins(p.distractionSeconds)}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SpanRow(w: WorkSpan) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${IstFormatter.formatTime(w.startMs)}–${IstFormatter.formatTime(w.endMs)}", fontWeight = FontWeight.Bold)
        Text(
            buildString {
                append(w.app)
                w.repo?.let { append(" · $it") }
                w.branch?.let { append("@$it") }
                append(" · ${mins(w.seconds)}")
                if (w.distractionSeconds > 0) append(" · distraction ${mins(w.distractionSeconds)}")
                if (w.titleLabels.isNotEmpty()) append(" · " + w.titleLabels.joinToString(" | "))
                if (w.hasPrivateTitles) append(" (private: titles hashed)")
            },
            maxLines = 2,
        )
    }
}
