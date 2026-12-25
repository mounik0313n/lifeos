package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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

/**
 * Goals tab (Slice 5a): goals → projects under them, projects without a goal, and habits with a
 * "done today" check-in and streak. Add / edit / archive everything. Emits intents only.
 */
@Composable
fun GoalsTab(goals: GoalsUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var showArchived by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        goals.message?.let { msg ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(GoalsIntent.DismissGoalsMessage) }) { Text("OK") }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Goals", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            TextButton(onClick = { showArchived = !showArchived }) { Text(if (showArchived) "Hide archived" else "Show archived") }
        }
        AddToggle("+ Goal") { close -> GoalForm(null) { t, a, m, tg, p -> onIntent(GoalsIntent.AddGoal(t, a, m, tg, p)); close() } }

        val visibleGoals = goals.goals.filter { showArchived || !it.archived }
        if (visibleGoals.isEmpty()) Text("No goals yet.", style = MaterialTheme.typography.bodySmall)
        for (g in visibleGoals) {
            GoalCard(g, goals.projects.filter { it.goalId == g.id && (showArchived || !it.archived) }, goals.goals, onIntent)
        }

        Spacer(Modifier.height(12.dp))
        Text("Projects without a goal", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        val goalIds = goals.goals.map { it.id }.toSet()
        val loose = goals.projects.filter { (it.goalId == null || it.goalId !in goalIds) && (showArchived || !it.archived) }
        if (loose.isEmpty()) Text("None.", style = MaterialTheme.typography.bodySmall)
        for (p in loose) ProjectRow(p, goals.goals, onIntent)
        AddToggle("+ Project") { close ->
            ProjectForm(null, null, goals.goals) { t, gid, a, d -> onIntent(GoalsIntent.AddProject(t, gid, a, d)); close() }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Text("Habits", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text("Schedule: daily, weekdays, or days like mon,wed,fri. Scheduled habits get a block in today's plan.", style = MaterialTheme.typography.labelSmall)
        AddToggle("+ Habit") { close -> HabitForm(null) { t, s, tg, d -> onIntent(GoalsIntent.AddHabit(t, s, tg, d)); close() } }
        val visibleHabits = goals.habits.filter { showArchived || !it.archived }
        if (visibleHabits.isEmpty()) Text("No habits yet.", style = MaterialTheme.typography.bodySmall)
        for (h in visibleHabits) HabitRow(h, onIntent)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun GoalCard(goal: GoalUiModel, projects: List<ProjectUiModel>, allGoals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(goal.id) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(10.dp)) {
            if (editing) {
                GoalForm(goal) { t, a, m, tg, p ->
                    onIntent(GoalsIntent.EditGoal(goal.id, t, a, m, tg, p))
                    editing = false
                }
                TextButton(onClick = { editing = false }) { Text("Cancel") }
            } else {
                Text(
                    goal.title + if (goal.archived) " (archived)" else "",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                val details = listOf(goal.area, listOf(goal.metric, goal.target).filter { it.isNotEmpty() }.joinToString(" "), goal.period)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { editing = true }) { Text("Edit") }
                    TextButton(onClick = { onIntent(GoalsIntent.SetGoalArchived(goal.id, !goal.archived)) }) {
                        Text(if (goal.archived) "Restore" else "Archive")
                    }
                }
            }
            for (p in projects) ProjectRow(p, allGoals, onIntent)
            AddToggle("+ Project in this goal") { close ->
                ProjectForm(null, goal.id, allGoals) { t, gid, a, d -> onIntent(GoalsIntent.AddProject(t, gid, a, d)); close() }
            }
        }
    }
}

@Composable
private fun ProjectRow(p: ProjectUiModel, goals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(p.id) { mutableStateOf(false) }
    if (editing) {
        ProjectForm(p, p.goalId, goals) { t, gid, a, d ->
            onIntent(GoalsIntent.EditProject(p.id, t, gid, a, d))
            editing = false
        }
        TextButton(onClick = { editing = false }) { Text("Cancel") }
        return
    }
    Row(modifier = Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("▸ ${p.title}" + if (p.archived) " (archived)" else "", style = MaterialTheme.typography.bodyMedium)
            val meta = listOfNotNull(
                p.area.ifEmpty { null },
                p.deadline?.let { "due ${DateInput.formatDate(it)}" },
                "${p.openTasks} open task" + if (p.openTasks == 1) "" else "s",
            ).joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.labelSmall)
        }
        TextButton(onClick = { editing = true }) { Text("Edit") }
        TextButton(onClick = { onIntent(GoalsIntent.SetProjectArchived(p.id, !p.archived)) }) { Text(if (p.archived) "Restore" else "Archive") }
    }
}

@Composable
private fun HabitRow(h: HabitUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(h.id) { mutableStateOf(false) }
    if (editing) {
        HabitForm(h) { t, s, tg, d ->
            onIntent(GoalsIntent.EditHabit(h.id, t, s, tg, d))
            editing = false
        }
        TextButton(onClick = { editing = false }) { Text("Cancel") }
        return
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = h.doneToday,
            enabled = !h.archived,
            onCheckedChange = { onIntent(GoalsIntent.SetHabitDoneToday(h.id, it)) },
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(h.title + if (h.archived) " (archived)" else "", style = MaterialTheme.typography.bodyMedium)
            val meta = listOfNotNull(
                h.schedule,
                "${h.durationMin} min",
                h.target.ifEmpty { null },
                if (h.scheduledToday) null else "not scheduled today",
                "streak ${h.streak}",
            ).joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.labelSmall)
        }
        TextButton(onClick = { editing = true }) { Text("Edit") }
        TextButton(onClick = { onIntent(GoalsIntent.SetHabitArchived(h.id, !h.archived)) }) { Text(if (h.archived) "Restore" else "Archive") }
    }
}

@Composable
private fun AddToggle(label: String, content: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!open) {
        TextButton(onClick = { open = true }) { Text(label) }
    } else {
        content { open = false }
        TextButton(onClick = { open = false }) { Text("Cancel") }
    }
}

@Composable
private fun GoalForm(initial: GoalUiModel?, onSave: (String, String, String, String, String) -> Unit) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var area by remember { mutableStateOf(initial?.area ?: "") }
    var metric by remember { mutableStateOf(initial?.metric ?: "") }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var period by remember { mutableStateOf(initial?.period ?: "") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field("Goal title", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Area (work, health…)", area, Modifier.weight(1f)) { area = it }
            Field("Period (quarter…)", period, Modifier.weight(1f)) { period = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Metric", metric, Modifier.weight(1f)) { metric = it }
            Field("Target", target, Modifier.weight(1f)) { target = it }
        }
        Button(onClick = { onSave(title, area, metric, target, period) }) { Text(if (initial == null) "Add goal" else "Save") }
    }
}

@Composable
private fun ProjectForm(
    initial: ProjectUiModel?,
    initialGoalId: String?,
    goals: List<GoalUiModel>,
    onSave: (String, String?, String, String) -> Unit,
) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var area by remember { mutableStateOf(initial?.area ?: "") }
    var deadline by remember { mutableStateOf(initial?.deadline?.let(DateInput::formatDate) ?: "") }
    var goalId by remember { mutableStateOf(initialGoalId) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field("Project title", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Area", area, Modifier.weight(1f)) { area = it }
            Field("Deadline (YYYY-MM-DD)", deadline, Modifier.weight(1f)) { deadline = it }
        }
        Picker(
            label = "Goal",
            selected = goals.firstOrNull { it.id == goalId }?.title ?: "No goal",
            options = listOf<Pair<String?, String>>(null to "No goal") + goals.filter { !it.archived }.map { it.id to it.title },
            onPick = { goalId = it },
        )
        Button(onClick = { onSave(title, goalId, area, deadline) }) { Text(if (initial == null) "Add project" else "Save") }
    }
}

@Composable
private fun HabitForm(initial: HabitUiModel?, onSave: (String, String, String, String) -> Unit) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var schedule by remember { mutableStateOf(initial?.schedule ?: "daily") }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var duration by remember { mutableStateOf(initial?.durationMin?.toString() ?: "15") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field("Habit", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Schedule", schedule, Modifier.weight(1f)) { schedule = it }
            Field("Minutes", duration, Modifier.weight(1f)) { duration = it }
        }
        Field("Target (optional, e.g. 20 pages)", target) { target = it }
        Button(onClick = { onSave(title, schedule, target, duration) }) { Text(if (initial == null) "Add habit" else "Save") }
    }
}

@Composable
internal fun Field(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = modifier)
}

/** Plain dropdown picker: [options] are (value, label). */
@Composable
internal fun <T> Picker(label: String, selected: String, options: List<Pair<T, String>>, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$label: $selected") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((value, text) in options) {
                DropdownMenuItem(text = { Text(text) }, onClick = {
                    onPick(value)
                    open = false
                })
            }
        }
    }
}
