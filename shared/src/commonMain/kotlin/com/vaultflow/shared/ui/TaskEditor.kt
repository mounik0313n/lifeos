package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

/**
 * Item row for Now / Inbox (Slice 5a): Done / Reopen and a plain inline editor for priority 1–3,
 * energy 1–5, estimate minutes, due date and project. Slice 9a adds kind / area pickers: a change is an
 * explicit correction ([VaultIntent.CorrectLabels]) that Reflex trains on. Emits intents only.
 */
@Composable
internal fun TaskItemCard(item: ItemUiModel, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(item.id) { mutableStateOf(false) }
    val done = item.status == "done"
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                    modifier = Modifier.weight(1f),
                )
                if (!item.isPending) {
                    TextButton(onClick = { onIntent(GoalsIntent.SetTaskDone(item.id, !done)) }) { Text(if (done) "Reopen" else "Done") }
                    val gate = LocalSensitiveOpenGate.current
                    TextButton(onClick = {
                        if (editing) editing = false else gate.requestOpen(item.sensitivity) { editing = true }
                    }) { Text(if (editing) "Close" else "Edit") }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = item.kind.uppercase() + if (done) " · DONE" else "", style = MaterialTheme.typography.labelSmall)
                Text(text = "caps:${item.caps.joinToString(",") { it.tag }}", style = MaterialTheme.typography.labelSmall)
                item.area?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                if (item.sensitivity != "normal") Text("sensitive:${item.sensitivity}", style = MaterialTheme.typography.labelSmall)
                if (item.priority > 0) Text("P${item.priority}", style = MaterialTheme.typography.labelSmall)
                item.energy?.let { Text("energy $it", style = MaterialTheme.typography.labelSmall) }
                item.estimateMin?.let { Text("${it}m", style = MaterialTheme.typography.labelSmall) }
                item.projectId?.let { pid ->
                    Text("▸ ${projects.firstOrNull { it.id == pid }?.title ?: "project"}", style = MaterialTheme.typography.labelSmall)
                }
                item.dueAt?.let { due ->
                    Text(
                        text = if (item.hasReminder) "\uD83D\uDD14 ${IstFormatter.formatShort(due)}" else IstFormatter.formatShort(due),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (item.isPending) Text(text = "QUEUED", style = MaterialTheme.typography.labelSmall)
            }
            if (editing) {
                TaskEditorForm(item, projects) { intent ->
                    onIntent(intent)
                    editing = false
                }
            }
        }
    }
}

@Composable
private fun TaskEditorForm(item: ItemUiModel, projects: List<ProjectUiModel>, onSave: (VaultFlowIntent) -> Unit) {
    var priority by remember { mutableStateOf(item.priority.coerceIn(1, 3)) }
    var energy by remember { mutableStateOf(item.energy) }
    var estimate by remember { mutableStateOf(item.estimateMin?.toString() ?: "") }
    var due by remember { mutableStateOf(item.dueAt?.let(DateInput::formatDateTime) ?: "") }
    var projectId by remember { mutableStateOf(item.projectId) }
    var kind by remember { mutableStateOf(item.kind) }
    var area by remember { mutableStateOf(item.area) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 8.dp)) {
        ChipRow("Priority", (1..3).toList(), priority) { priority = it }
        ChipRow("Energy", (1..5).toList(), energy) { energy = if (energy == it) null else it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Estimate (min)", estimate, Modifier.weight(1f)) { estimate = it }
            Field("Due (YYYY-MM-DD HH:mm)", due, Modifier.weight(2f)) { due = it }
        }
        Picker(
            label = "Project",
            selected = projects.firstOrNull { it.id == projectId }?.title ?: "None",
            options = listOf<Pair<String?, String>>(null to "None") + projects.filter { !it.archived }.map { it.id to it.title },
            onPick = { projectId = it },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Picker("Kind", kind, KIND_OPTIONS.map { it to it }) { kind = it }
            Picker("Area", area ?: "None", AREA_OPTIONS.map { it to it }) { area = it }
        }
        Button(onClick = {
            val taskChanged = priority != item.priority.coerceIn(1, 3) || energy != item.energy || estimate != (item.estimateMin?.toString() ?: "") ||
                due != (item.dueAt?.let(DateInput::formatDateTime) ?: "") || projectId != item.projectId
            val kindChange = kind.takeIf { it != item.kind }
            val areaChange = area?.takeIf { it != item.area }
            if (kindChange != null || areaChange != null) onSave(VaultIntent.CorrectLabels(item.id, kindChange, areaChange))
            if (taskChanged || (kindChange == null && areaChange == null)) {
                onSave(GoalsIntent.EditTask(item.id, priority, energy, estimate, due, projectId))
            }
        }) { Text("Save") }
    }
}

private val KIND_OPTIONS = listOf("task", "note", "reminder")
private val AREA_OPTIONS = listOf("work", "health", "money", "home", "learning", "social", "personal")

@Composable
private fun ChipRow(label: String, values: List<Int>, selected: Int?, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$label:", style = MaterialTheme.typography.labelMedium)
        for (v in values) {
            if (v == selected) {
                Button(onClick = { onPick(v) }) { Text("$v") }
            } else {
                OutlinedButton(onClick = { onPick(v) }) { Text("$v") }
            }
        }
    }
}
