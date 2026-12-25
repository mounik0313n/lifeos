package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * H2 Health / Repair screen: component lights, open incidents with what was tried ([Fix] = Repair),
 * sandbox probes, Run checks now / Deep check, dead letters and clock-skew quarantines. In safe mode this
 * is the Repair screen the app opens on.
 */
@Composable
fun GuardianTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val g = state.guardian
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (g.safeMode) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp)) {
                        Text("Safe mode: core only (capture, reminders, view)", fontWeight = FontWeight.Bold)
                        Text("The last 2 starts did not finish. Brain, embedder and work sensor are off.", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { onIntent(GuardianIntent.LeaveSafeModeNextStart) }) { Text("Start normally next launch") }
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { onIntent(GuardianIntent.RunChecks) }, enabled = !g.running) { Text(if (g.running) "Checking…" else "Run checks now") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { onIntent(GuardianIntent.RunDeepChecks) }, enabled = !g.running) { Text("Deep check (sandbox rebuild)") }
            }
            val last = g.lastRunAtMs?.let { "Last run ${IstFormatter.formatShort(it)} (${g.lastTrigger}, ${g.lastDurationMs ?: 0} ms)" } ?: "Not run yet"
            Text(last, style = MaterialTheme.typography.labelSmall)
            g.lastDeepAtMs?.let { Text("Last deep check ${IstFormatter.formatShort(it)}", style = MaterialTheme.typography.labelSmall) }
            g.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        item { Text("Components", style = MaterialTheme.typography.titleSmall) }
        items(g.components, key = { "c-${it.id}" }) { c ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(lightColor(c.light), CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(c.label, modifier = Modifier.width(190.dp), style = MaterialTheme.typography.bodyMedium)
                Text(
                    buildString {
                        append(c.detail)
                        if (c.suspect) append(" · heartbeat stale")
                        c.rootCause?.let { append(" · caused by $it") }
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item { Text("Open incidents (${g.incidents.size})", style = MaterialTheme.typography.titleSmall) }
        if (g.incidents.isEmpty()) item { Text("None.", style = MaterialTheme.typography.bodySmall) }
        items(g.incidents, key = { "i-${it.id}" }) { inc ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(inc.summary, style = MaterialTheme.typography.bodyMedium)
                        Text("${inc.status} · since ${IstFormatter.formatShort(inc.openedAtMs)} · fp ${inc.fingerprint}", style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = { onIntent(GuardianIntent.Repair(inc.id)) }) { Text("Fix") }
                }
            }
        }
        item { Text("Sandbox probes", style = MaterialTheme.typography.titleSmall) }
        items(g.probes, key = { "p-${it.name}" }) { p ->
            Text("${p.status} ${p.name} (${p.code}, ${p.ms} ms)", style = MaterialTheme.typography.bodySmall)
        }
        item { Text("Mutual watchdog: ${g.peerWatchdog}", style = MaterialTheme.typography.labelSmall) }
        if (state.deadLetters.isNotEmpty() || state.quarantine.isNotEmpty()) {
            item { Spacer(Modifier.width(4.dp)) }
            item { H2Banners(state, onIntent) }
        }
    }
}

/** "1 capture failed — Retry" and clock-skew quarantine Accept / Discard (also shown above every tab). */
@Composable
fun H2Banners(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.deadLetters.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val n = state.deadLetters.size
                    Text(
                        "$n capture${if (n == 1) "" else "s"} failed — " + state.deadLetters.joinToString(" · ") { "\"${it.preview}\"" },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { onIntent(GuardianIntent.RetryDeadLetters) }) { Text("Retry") }
                }
            }
        }
        for (qn in state.quarantine) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Text(
                        "Device ${qn.node}: clock is ${qn.aheadMin / 60} h ahead. ${qn.held} change(s) held, not applied.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Accept applies them now (they win edits until real time catches up). Discard drops them; the device must resend.",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Row {
                        TextButton(onClick = { onIntent(GuardianIntent.AcceptQuarantine(qn.node)) }) { Text("Accept") }
                        TextButton(onClick = { onIntent(GuardianIntent.DiscardQuarantine(qn.node)) }) { Text("Discard") }
                    }
                }
            }
        }
    }
}

private fun lightColor(light: String): Color = when (light) {
    "GREEN" -> Color(0xFF2E7D32)
    "YELLOW" -> Color(0xFFF9A825)
    "RED" -> Color(0xFFC62828)
    else -> Color(0xFF9E9E9E)
}
