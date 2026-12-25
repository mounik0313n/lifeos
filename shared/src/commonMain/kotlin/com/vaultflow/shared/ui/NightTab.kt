package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.night.PackEntryKind

/**
 * Night tab (Slice 9b): last Night Mind run per step (done / unavailable / not implemented / failed),
 * Goodnight, backups + restore drill, recovery key, and a memory browser with provenance badges.
 */
@Composable
fun NightTab(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var showArchived by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        night.message?.let { msg ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(NightIntent.DismissMessage) }) { Text("OK") }
            }
        }
        night.undo?.let { u ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(u.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(NightIntent.Undo(u)) }) { Text("Undo") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Night Mind", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (!night.available) {
                Text("not available on this device", style = MaterialTheme.typography.labelSmall)
            } else {
                Button(enabled = !night.running, onClick = { onIntent(NightIntent.Goodnight(force = false)) }) {
                    Text(if (night.running) "Running…" else "Goodnight")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(enabled = !night.running && night.lastRun != null, onClick = { onIntent(NightIntent.Goodnight(force = true)) }) {
                    Text("Run again")
                }
            }
        }
        Text("Runs automatically 23:30–05:00 IST while Desk is open, or on Goodnight ($GOODNIGHT_COMMAND).", style = MaterialTheme.typography.labelSmall)
        val run = night.lastRun
        if (run == null) {
            Text("No night run yet.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        } else {
            Text("Last run ${run.id} · ${run.trigger} · ${run.status}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            for (s in run.steps) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                    Text(statusLabel(s.status), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.width(120.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(s.label + (s.ms?.let { " · ${it} ms" } ?: ""), style = MaterialTheme.typography.bodySmall)
                        val detail = s.error ?: s.summary
                        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Text("Backups", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        if (!night.backupAvailable) {
            Text("Encrypted backup is not available on this device.", style = MaterialTheme.typography.bodySmall)
        } else {
            Row {
                OutlinedButton(onClick = { onIntent(NightIntent.BackupNow) }) { Text("Back up now") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(enabled = night.backups.isNotEmpty(), onClick = { onIntent(NightIntent.RunRestoreDrill(null)) }) { Text("Run restore drill") }
            }
            Text("Recovery key (age): ${night.recoveryRecipient ?: "—"}", style = MaterialTheme.typography.labelSmall)
            Text(
                "Export your recovery key: without the identity file below a backup cannot be restored. It is stored unwrapped in your profile until hardening H1.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            night.identityPath?.let { Text("Identity file: $it", style = MaterialTheme.typography.labelSmall) }
            if (night.revealedIdentity == null) {
                TextButton(onClick = { onIntent(NightIntent.RevealRecoveryKey) }) { Text("Reveal recovery key") }
            } else {
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(night.revealedIdentity, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
                }
                TextButton(onClick = { onIntent(NightIntent.HideRecoveryKey) }) { Text("Hide recovery key") }
            }
            if (night.backups.isEmpty()) Text("No backups yet.", style = MaterialTheme.typography.bodySmall)
            for (b in night.backups.take(12)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${b.day} · ${IstFormatter.formatTime(b.createdAt)} · ${b.size / 1024} KiB", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "drill: " + (b.drillStatus ?: "not run") + (b.drillDetail?.let { " ($it)" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    TextButton(onClick = { onIntent(NightIntent.RunRestoreDrill(b.id)) }) { Text("Drill") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Text("Memory", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { showArchived = !showArchived }) { Text(if (showArchived) "Hide archived" else "Show archived") }
        }
        Text("Badge = provenance. Only “you” rows can reach the planner.", style = MaterialTheme.typography.labelSmall)
        Text("Facts", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        val facts = night.facts.filter { showArchived || !it.archived }
        if (facts.isEmpty()) Text("No facts yet.", style = MaterialTheme.typography.bodySmall)
        for (f in facts) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("${f.subject} · ${f.predicate} · ${f.obj}", style = MaterialTheme.typography.bodySmall)
                    val flags = listOfNotNull(
                        "conf ${(f.confidence * 100).toInt()}%",
                        f.status.takeIf { it != "active" },
                        "superseded".takeIf { f.superseded },
                        "archived".takeIf { f.archived },
                        "[" + provenanceBadge(f.caps) + "]",
                    )
                    Text(flags.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { onIntent(NightIntent.SetFactArchived(f.id, !f.archived)) }) { Text(if (f.archived) "Restore" else "Archive") }
            }
        }
        Text("Episodes", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        val episodes = night.episodes.filter { showArchived || !it.archived }
        if (episodes.isEmpty()) Text("No episodes yet.", style = MaterialTheme.typography.bodySmall)
        for (e in episodes.take(60)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("${e.day} · ${e.summary}", style = MaterialTheme.typography.bodySmall)
                    val flags = listOfNotNull(
                        if (e.summarizer == "reader") "LLM summary" else "deterministic",
                        "imp ${(e.importance * 100).toInt()}%",
                        e.sensitivity.takeIf { it != "normal" },
                        e.archiveReason?.let { "archived: $it" }.takeIf { e.archived },
                        "[" + provenanceBadge(e.caps) + "]",
                    )
                    Text(flags.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { onIntent(NightIntent.SetEpisodeArchived(e.id, !e.archived)) }) { Text(if (e.archived) "Restore" else "Archive") }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun statusLabel(status: String): String = when (status) {
    JobStatus.DONE -> "DONE"
    JobStatus.UNAVAILABLE -> "UNAVAILABLE"
    JobStatus.NOT_IMPLEMENTED -> "NOT IMPLEMENTED"
    JobStatus.FAILED -> "FAILED"
    JobStatus.SKIPPED -> "SKIPPED"
    JobStatus.RUNNING -> "RUNNING"
    JobStatus.READY, JobStatus.PENDING -> "WAITING"
    else -> status.uppercase()
}

/** Morning Pack at the top of the Now tab until dismissed for the day. */
@Composable
fun MorningPackCard(pack: MorningPackUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Morning Pack · ${pack.day}" + if (pack.kind == "lite") " (lite: no night run)" else "",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onIntent(NightIntent.DismissMorningPack) }) { Text("Dismiss") }
            }
            for ((kind, entries) in pack.entries.groupBy { it.kind }) {
                Text(sectionTitle(kind), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                for (e in entries.take(8)) {
                    val badge = provenanceBadge(e.caps).let { if (it == "you" || it == "system") "" else " [$it]" }
                    Text(
                        "• ${e.title}" + (if (e.detail.isNotBlank()) " — ${e.detail}" else "") + badge,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

private fun sectionTitle(kind: String): String = when (kind) {
    PackEntryKind.TOP_TASKS -> "Top tasks"
    PackEntryKind.PLAN_PREVIEW -> "Draft plan (preview — open Plan to commit)"
    PackEntryKind.PLAN_TODAY -> "Today's plan"
    PackEntryKind.HABITS_DUE -> "Habits due"
    PackEntryKind.REMINDERS_TODAY -> "Reminders today"
    PackEntryKind.YESTERDAY_STATS -> "Yesterday"
    PackEntryKind.YESTERDAY_EPISODES -> "Yesterday's episodes"
    PackEntryKind.WARNINGS -> "Warnings"
    else -> kind
}
