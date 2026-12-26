package com.vaultflow.shared.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.ProgressRing
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Goals tab (Slice 5a): goals with progress rings and their projects, projects without a goal, and
 * habits (right rail) with a "done today" check, streak ring and schedule. Add / edit / archive
 * everything. Emits intents only. Goal progress = share of its projects with no open tasks.
 */
@Composable
fun GoalsTab(goals: GoalsUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var showArchived by remember { mutableStateOf(false) }
    val compact = Vf.compact
    var habitsTab by remember { mutableStateOf(true) } // phone: habits first (daily use)
    Column(Modifier.fillMaxSize()) {
    if (compact) com.vaultflow.shared.ui.kit.Segmented(listOf(true to "Habits", false to "Goals"), habitsTab, { habitsTab = it }, Modifier.padding(bottom = VfSpace.s), "Habits or goals")
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
        if (!compact || !habitsTab) Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
            goals.message?.let { msg ->
                Banner(msg, tone = Tone.DANGER) { VfButton("OK", { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true) }
            }
            SectionHeader("Goals", count = goals.goals.count { !it.archived }) {
                VfButton(if (showArchived) "Hide archived" else "Show archived", { showArchived = !showArchived }, kind = ButtonKind.GHOST, compact = true)
            }
            AddToggle("New goal") { close -> GoalForm(null) { t, a, m, tg, p -> onIntent(GoalsIntent.AddGoal(t, a, m, tg, p)); close() } }
            val visibleGoals = goals.goals.filter { showArchived || !it.archived }
            if (visibleGoals.isEmpty()) EmptyState(EmptyArt.TARGET, "No goals yet", "Add a goal, then hang projects and tasks under it.")
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                for (g in visibleGoals) {
                    GoalCard(g, goals.projects.filter { it.goalId == g.id && (showArchived || !it.archived) }, goals.goals, onIntent)
                }
            }
            val goalIds = goals.goals.map { it.id }.toSet()
            val loose = goals.projects.filter { (it.goalId == null || it.goalId !in goalIds) && (showArchived || !it.archived) }
            SectionHeader("Projects without a goal", count = loose.size)
            VfCard {
                if (loose.isEmpty()) Text("None.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                loose.forEachIndexed { i, p ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                    ProjectRow(p, goals.goals, onIntent)
                }
                AddToggle("New project") { close ->
                    ProjectForm(null, null, goals.goals) { t, gid, a, d -> onIntent(GoalsIntent.AddProject(t, gid, a, d)); close() }
                }
            }
        }
        if (!compact || habitsTab) Column(Modifier.then(if (compact) Modifier.weight(1f) else Modifier.width(VfSize.inspector)).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
            val visibleHabits = goals.habits.filter { showArchived || !it.archived }
            val dueToday = visibleHabits.filter { it.scheduledToday && !it.archived }
            SectionHeader("Habits", count = visibleHabits.size, caption = "${dueToday.count { it.doneToday }}/${dueToday.size} today")
            VfCard {
                if (visibleHabits.isEmpty()) Text("No habits yet.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                visibleHabits.forEachIndexed { i, h ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
                    HabitRow(h, onIntent)
                }
                Spacer(Modifier.padding(top = VfSpace.xs))
                AddToggle("New habit") { close -> HabitForm(null) { t, s, tg, d -> onIntent(GoalsIntent.AddHabit(t, s, tg, d)); close() } }
            }
            Text(
                "Schedule: daily, weekdays, or days like mon,wed,fri. Scheduled habits get a block in today's plan.",
                style = Vf.type.caption,
                color = Vf.colors.textFaint,
                modifier = Modifier.padding(top = VfSpace.s),
            )
        }
    }
    }
}

@Composable
private fun GoalCard(goal: GoalUiModel, projects: List<ProjectUiModel>, allGoals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(goal.id) { mutableStateOf(false) }
    val c = Vf.colors
    val doneProjects = projects.count { it.openTasks == 0 }
    val progress = if (projects.isEmpty()) 0f else doneProjects.toFloat() / projects.size
    VfCard(Modifier.animateContentSize(VfMotion.expand)) {
        if (editing) {
            GoalForm(goal) { t, a, m, tg, p ->
                onIntent(GoalsIntent.EditGoal(goal.id, t, a, m, tg, p))
                editing = false
            }
            VfButton("Cancel", { editing = false }, kind = ButtonKind.GHOST, compact = true)
            return@VfCard
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProgressRing(progress, size = VfSize.ringL, stroke = VfSpace.xs + VfSpace.xxs, label = "${(progress * 100).toInt()}%", description = "${goal.title} progress")
            Spacer(Modifier.width(VfSpace.l))
            Column(Modifier.weight(1f)) {
                Text(goal.title + if (goal.archived) " (archived)" else "", style = Vf.type.title, color = c.text)
                Row(Modifier.padding(top = VfSpace.xs), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                    if (goal.area.isNotEmpty()) VfChip(goal.area, tone = Tone.NEUTRAL)
                    val metric = listOf(goal.target, goal.metric).filter { it.isNotEmpty() }.joinToString(" ")
                    if (metric.isNotEmpty()) VfChip(metric, icon = VfIcons.Target)
                    if (goal.period.isNotEmpty()) VfChip(goal.period, icon = VfIcons.Plan)
                }
                Text("$doneProjects of ${projects.size} projects clear", style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
            }
            VfIconButton(VfIcons.Edit, "Edit goal ${goal.title}", { editing = true })
            VfIconButton(VfIcons.Archive, if (goal.archived) "Restore goal" else "Archive goal", { onIntent(GoalsIntent.SetGoalArchived(goal.id, !goal.archived)) })
        }
        if (projects.isNotEmpty()) VfDivider(Modifier.padding(vertical = VfSpace.m))
        for (p in projects) ProjectRow(p, allGoals, onIntent)
        AddToggle("Project in this goal") { close ->
            ProjectForm(null, goal.id, allGoals) { t, gid, a, d -> onIntent(GoalsIntent.AddProject(t, gid, a, d)); close() }
        }
    }
}

@Composable
private fun ProjectRow(p: ProjectUiModel, goals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(p.id) { mutableStateOf(false) }
    val c = Vf.colors
    if (editing) {
        ProjectForm(p, p.goalId, goals) { t, gid, a, d ->
            onIntent(GoalsIntent.EditProject(p.id, t, gid, a, d))
            editing = false
        }
        VfButton("Cancel", { editing = false }, kind = ButtonKind.GHOST, compact = true)
        return
    }
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(VfSpace.xl)) {
            androidx.compose.material3.Icon(VfIcons.ChevronRight, null, tint = c.textFaint, modifier = Modifier.width(VfSize.iconS))
        }
        Column(Modifier.weight(1f)) {
            Text(p.title + if (p.archived) " (archived)" else "", style = Vf.type.bodyStrong, color = c.text)
            val meta = listOfNotNull(p.area.ifEmpty { null }, p.deadline?.let { "due ${DateInput.formatDate(it)}" }).joinToString(" · ")
            if (meta.isNotEmpty()) Text(meta, style = Vf.type.caption, color = c.textFaint)
        }
        VfChip(if (p.openTasks == 0) "clear" else "${p.openTasks} open", tone = if (p.openTasks == 0) Tone.SUCCESS else Tone.NEUTRAL)
        VfIconButton(VfIcons.Edit, "Edit project ${p.title}", { editing = true }, size = VfSize.controlS)
        VfIconButton(VfIcons.Archive, if (p.archived) "Restore project" else "Archive project", { onIntent(GoalsIntent.SetProjectArchived(p.id, !p.archived)) }, size = VfSize.controlS)
    }
}

@Composable
private fun HabitRow(h: HabitUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(h.id) { mutableStateOf(false) }
    val c = Vf.colors
    if (editing) {
        HabitForm(h) { t, s, tg, d ->
            onIntent(GoalsIntent.EditHabit(h.id, t, s, tg, d))
            editing = false
        }
        VfButton("Cancel", { editing = false }, kind = ButtonKind.GHOST, compact = true)
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(contentAlignment = Alignment.Center) {
            ProgressRing(
                progress = (h.streak.coerceAtMost(7)) / 7f,
                color = c.success,
                label = "${h.streak}",
                description = "${h.title} streak ${h.streak}",
            )
        }
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Text(h.title + if (h.archived) " (archived)" else "", style = Vf.type.bodyStrong, color = if (h.doneToday) c.textMuted else c.text)
            val meta = listOfNotNull(h.schedule, "${h.durationMin} min", h.target.ifEmpty { null }, if (h.scheduledToday) null else "not today").joinToString(" · ")
            Text(meta, style = Vf.type.caption, color = c.textFaint)
            Row {
                VfButton("Edit", { editing = true }, kind = ButtonKind.GHOST, compact = true)
                VfButton(if (h.archived) "Restore" else "Archive", { onIntent(GoalsIntent.SetHabitArchived(h.id, !h.archived)) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        VfCheck(
            checked = h.doneToday,
            enabled = !h.archived,
            onToggle = { onIntent(GoalsIntent.SetHabitDoneToday(h.id, !h.doneToday)) },
            description = if (h.doneToday) "Undo ${h.title} today" else "Mark ${h.title} done today",
            tone = Tone.SUCCESS,
        )
    }
}

@Composable
private fun AddToggle(label: String, content: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!open) {
        VfButton(label, { open = true }, kind = ButtonKind.GHOST, icon = VfIcons.Plus, compact = true, modifier = Modifier.padding(vertical = VfSpace.xs))
    } else {
        Column(Modifier.fillMaxWidth().padding(vertical = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            content { open = false }
            VfButton("Cancel", { open = false }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}
@Composable
private fun GoalForm(initial: GoalUiModel?, onSave: (String, String, String, String, String) -> Unit) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var area by remember { mutableStateOf(initial?.area ?: "") }
    var metric by remember { mutableStateOf(initial?.metric ?: "") }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var period by remember { mutableStateOf(initial?.period ?: "") }
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Field("Goal title", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Field("Area (work, health…)", area, Modifier.weight(1f)) { area = it }
            Field("Period (quarter…)", period, Modifier.weight(1f)) { period = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Field("Metric", metric, Modifier.weight(1f)) { metric = it }
            Field("Target", target, Modifier.weight(1f)) { target = it }
        }
        com.vaultflow.shared.ui.kit.VfButton(if (initial == null) "Add goal" else "Save", { onSave(title, area, metric, target, period) }, kind = com.vaultflow.shared.ui.kit.ButtonKind.PRIMARY)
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
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Field("Project title", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Field("Area", area, Modifier.weight(1f)) { area = it }
            Field("Deadline (YYYY-MM-DD)", deadline, Modifier.weight(1f)) { deadline = it }
        }
        Picker(
            label = "Goal",
            selected = goals.firstOrNull { it.id == goalId }?.title ?: "No goal",
            options = listOf<Pair<String?, String>>(null to "No goal") + goals.filter { !it.archived }.map { it.id to it.title },
            onPick = { goalId = it },
        )
        com.vaultflow.shared.ui.kit.VfButton(if (initial == null) "Add project" else "Save", { onSave(title, goalId, area, deadline) }, kind = com.vaultflow.shared.ui.kit.ButtonKind.PRIMARY)
    }
}

@Composable
private fun HabitForm(initial: HabitUiModel?, onSave: (String, String, String, String) -> Unit) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var schedule by remember { mutableStateOf(initial?.schedule ?: "daily") }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var duration by remember { mutableStateOf(initial?.durationMin?.toString() ?: "15") }
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Field("Habit", title) { title = it }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Field("Schedule", schedule, Modifier.weight(1f)) { schedule = it }
            Field("Minutes", duration, Modifier.weight(1f)) { duration = it }
        }
        Field("Target (optional, e.g. 20 pages)", target) { target = it }
        com.vaultflow.shared.ui.kit.VfButton(if (initial == null) "Add habit" else "Save", { onSave(title, schedule, target, duration) }, kind = com.vaultflow.shared.ui.kit.ButtonKind.PRIMARY)
    }
}

@Composable
internal fun Field(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), onChange: (String) -> Unit) {
    Box(modifier) {
        com.vaultflow.shared.ui.kit.VfTextField(value = value, onValueChange = onChange, placeholder = "", label = label, modifier = Modifier.fillMaxWidth())
    }
}

/** Dropdown picker: [options] are (value, label). */
@Composable
internal fun <T> Picker(label: String, selected: String, options: List<Pair<T, String>>, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        com.vaultflow.shared.ui.kit.VfButton(
            "$label: $selected",
            onClick = { open = true },
            icon = com.vaultflow.shared.ui.theme.VfIcons.ChevronDown,
            compact = true,
        )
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


