package com.vaultflow.shared.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import com.vaultflow.shared.ui.kit.BigNumber
import com.vaultflow.shared.ui.kit.EmptyLine
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.VfProgressBar
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Goals & habits (Slice 5a; visual revamp 2026-12-26). A summary strip with three bold numbers, dense goal rows
 * (progress ring with the REAL progress from [com.vaultflow.shared.goals.GoalProgressEngine]: sleep, focus, practice,
 * tasks or habits; this-week delta; projects collapsed under the goal) and a habits week grid with tap-to-check
 * today and streaks. Small one-line empty states with one action. Emits intents only.
 */
@Composable
fun GoalsTab(goals: GoalsUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var showArchived by remember { mutableStateOf(false) }
    val compact = Vf.compact
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
        goals.message?.let { msg ->
            Banner(msg, tone = Tone.DANGER, modifier = Modifier.padding(bottom = VfSpace.s)) { VfButton("OK", { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true) }
        }
        GoalsSummary(goals)
        Gap(VfSpace.s)
        if (compact) {
            HabitsSection(goals, showArchived, onIntent)
            GoalsSection(goals, showArchived, { showArchived = it }, onIntent)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xl)) {
                Column(Modifier.weight(1f)) { GoalsSection(goals, showArchived, { showArchived = it }, onIntent) }
                Column(Modifier.width(VfSize.inspector + VfSpace.huge)) { HabitsSection(goals, showArchived, onIntent) }
            }
        }
    }
}

/** Three bold numbers: goals on track (≥ 70% this week), habits done today, best streak. */
@Composable
private fun GoalsSummary(goals: GoalsUiState) {
    val active = goals.goals.filter { !it.archived }
    val habits = goals.habits.filter { !it.archived }
    val due = habits.filter { it.scheduledToday }
    if (active.isEmpty() && habits.isEmpty()) return
    val c = Vf.colors
    val big = if (Vf.compact) 24 else 30
    VfSurface(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(22.dp)) {
        // Top-aligned: a caption that wraps to 2 lines (e.g. "habits done today" on a phone) keeps the numbers level.
        Row(Modifier.fillMaxWidth().padding(horizontal = VfSpace.l, vertical = VfSpace.m), verticalAlignment = Alignment.Top) {
            BigNumber("${active.count { GoalProgressText.onTrack(it.progress) }}/${active.size}", tr(S.GH_ON_TRACK), Modifier.weight(1f), size = big)
            Box(Modifier.width(VfSize.hairline).height(36.dp).background(c.border))
            Spacer(Modifier.width(VfSpace.l))
            BigNumber("${due.count { it.doneToday }}/${due.size}", tr(S.GH_HABITS_TODAY), Modifier.weight(1f), size = big)
            Box(Modifier.width(VfSize.hairline).height(36.dp).background(c.border))
            Spacer(Modifier.width(VfSpace.l))
            BigNumber(tr(S.LB_STREAK, habits.maxOfOrNull { it.streak } ?: 0), tr(S.GH_BEST_STREAK), Modifier.weight(1f), size = big)
        }
    }
}

@Composable
private fun GoalsSection(goals: GoalsUiState, showArchived: Boolean, onShowArchived: (Boolean) -> Unit, onIntent: (VaultFlowIntent) -> Unit) {
    val visibleGoals = goals.goals.filter { showArchived || !it.archived }
    var adding by remember { mutableStateOf(false) }
    SectionHeader(tr(S.LB_GOALS), count = goals.goals.count { !it.archived }) {
        if (goals.goals.any { it.archived } || showArchived) {
            VfButton(tr(if (showArchived) S.GH_HIDE_ARCHIVED else S.GH_SHOW_ARCHIVED), { onShowArchived(!showArchived) }, kind = ButtonKind.GHOST, compact = true)
        }
        VfButton(tr(S.LB_ADD_GOAL), { adding = true }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Plus)
    }
    if (visibleGoals.isEmpty() && !adding) {
        EmptyLine(tr(S.LB_NO_GOALS), icon = VfIcons.Target, actionLabel = tr(S.LB_ADD_GOAL), onAction = { adding = true })
    }
    if (visibleGoals.isNotEmpty() || adding) {
        VfCard(Modifier.animateContentSize(VfMotion.expand), padding = VfSpace.m) {
            visibleGoals.forEachIndexed { i, g ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xxs))
                GoalItem(g, goals.projects.filter { it.goalId == g.id && (showArchived || !it.archived) }, goals.goals, onIntent)
            }
            if (adding) {
                if (visibleGoals.isNotEmpty()) VfDivider(Modifier.padding(vertical = VfSpace.s))
                GoalForm(null) { t, a, m, tg, p -> onIntent(GoalsIntent.AddGoal(t, a, m, tg, p)); adding = false }
                VfButton("Cancel", { adding = false }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
    val loose = goals.projects.filter { it.goalId == null && (showArchived || !it.archived) }
    if (loose.isNotEmpty()) {
        var open by remember { mutableStateOf(false) }
        SectionHeader(tr(S.GH_LOOSE_PROJECTS), count = loose.size) {
            VfIconButton(if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, tr(S.GH_LOOSE_PROJECTS), { open = !open })
        }
        if (open) VfCard(padding = VfSpace.m) { for (p in loose) ProjectLine(p, goals.goals, onIntent) }
    }
}

/** One goal: the dense row, its menu, and its projects folded underneath. */
@Composable
private fun GoalItem(goal: GoalUiModel, projects: List<ProjectUiModel>, allGoals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(goal.id) { mutableStateOf(false) }
    var open by remember(goal.id) { mutableStateOf(false) }
    var addingProject by remember(goal.id) { mutableStateOf(false) }
    if (editing) {
        GoalForm(goal) { t, a, m, tg, p ->
            onIntent(GoalsIntent.EditGoal(goal.id, t, a, m, tg, p))
            editing = false
        }
        VfButton("Cancel", { editing = false }, kind = ButtonKind.GHOST, compact = true)
        return
    }
    GoalRowView(
        title = goal.title + if (goal.archived) " (archived)" else "",
        area = goal.area,
        progress = goal.progress,
        archived = goal.archived,
        onClick = if (projects.isNotEmpty()) ({ open = !open }) else null,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (projects.isNotEmpty()) {
                    // Phone: just the folder count (the title keeps the width); Desk: "2 projects".
                    val label = if (Vf.compact) projects.size.toString() else if (projects.size == 1) tr(S.GH_PROJECT_ONE) else tr(S.GH_PROJECTS, projects.size)
                    VfChip(label, icon = if (open) VfIcons.ChevronDown else VfIcons.Folder, onClick = { open = !open })
                }
                RowMenu(
                    "Goal ${goal.title}",
                    listOf(
                        tr(S.GH_EDIT) to { editing = true },
                        tr(S.GH_ADD_PROJECT) to { open = true; addingProject = true },
                        tr(if (goal.archived) S.GH_RESTORE else S.GH_ARCHIVE) to { onIntent(GoalsIntent.SetGoalArchived(goal.id, !goal.archived)) },
                    ),
                )
            }
        },
    )
    if (open || addingProject) {
        Column(Modifier.fillMaxWidth().padding(start = 58.dp, bottom = VfSpace.s)) {
            for (p in projects) ProjectLine(p, allGoals, onIntent)
            if (addingProject) {
                ProjectForm(null, goal.id, allGoals) { t, gid, a, d -> onIntent(GoalsIntent.AddProject(t, gid, a, d)); addingProject = false }
                VfButton("Cancel", { addingProject = false }, kind = ButtonKind.GHOST, compact = true)
            } else {
                VfButton(tr(S.GH_ADD_PROJECT), { addingProject = true }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Plus)
            }
        }
    }
}

/** A project under its goal: title, due, a thin progress bar with done / all tasks, and a menu. */
@Composable
private fun ProjectLine(p: ProjectUiModel, goals: List<GoalUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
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
    val total = p.openTasks + p.doneTasks
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Icon(VfIcons.Folder, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s))
        Column(Modifier.weight(1f)) {
            Text(p.title + if (p.archived) " (archived)" else "", style = Vf.type.bodySmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = c.text, maxLines = 1)
            val due = p.deadline?.let { "due ${HumanFormat.dayLabel(it)}" }
            VfProgressBar(
                if (total == 0) 0f else p.doneTasks.toFloat() / total,
                Modifier.padding(top = VfSpace.xxs),
                height = 4.dp,
                description = "${p.title}: ${p.doneTasks}/$total",
            )
            if (due != null) Text(due, style = Vf.type.caption, color = c.textFaint)
        }
        Spacer(Modifier.width(VfSpace.s))
        Text(if (total == 0) "0" else "${p.doneTasks}/$total", style = Vf.type.label, color = c.textMuted)
        RowMenu(
            "Project ${p.title}",
            listOf(
                tr(S.GH_EDIT) to { editing = true },
                tr(if (p.archived) S.GH_RESTORE else S.GH_ARCHIVE) to { onIntent(GoalsIntent.SetProjectArchived(p.id, !p.archived)) },
            ),
        )
    }
}

@Composable
private fun HabitsSection(goals: GoalsUiState, showArchived: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    val visible = goals.habits.filter { showArchived || !it.archived }
    val due = visible.filter { it.scheduledToday && !it.archived }
    var adding by remember { mutableStateOf(false) }
    SectionHeader(tr(S.LB_HABITS), count = visible.count { !it.archived }, caption = if (due.isEmpty()) null else tr(S.LB_HABITS_TODAY, due.count { it.doneToday }, due.size)) {
        VfButton(tr(S.LB_ADD_HABIT), { adding = true }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Plus)
    }
    if (visible.isEmpty() && !adding) {
        EmptyLine(tr(S.LB_NO_HABITS), icon = VfIcons.Check, actionLabel = tr(S.LB_ADD_HABIT), onAction = { adding = true })
        return
    }
    VfCard(Modifier.animateContentSize(VfMotion.expand), padding = VfSpace.m) {
        val todayIdx = visible.firstNotNullOfOrNull { h -> h.week.indexOfFirst { it.today }.takeIf { it >= 0 } } ?: 0
        if (visible.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(bottom = VfSpace.xxs)) {
                Spacer(Modifier.weight(1f))
                WeekLetters(todayIdx)
                Spacer(Modifier.width(VfSize.controlS + VfSpace.xs))
            }
        }
        for (h in visible) HabitItem(h, todayIdx, onIntent)
        if (adding) {
            VfDivider(Modifier.padding(vertical = VfSpace.s))
            HabitForm(null) { t, s, tg, d -> onIntent(GoalsIntent.AddHabit(t, s, tg, d)); adding = false }
            VfButton("Cancel", { adding = false }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}

@Composable
private fun HabitItem(h: HabitUiModel, todayIdx: Int, onIntent: (VaultFlowIntent) -> Unit) {
    var editing by remember(h.id) { mutableStateOf(false) }
    if (editing) {
        HabitForm(h) { t, s, tg, d ->
            onIntent(GoalsIntent.EditHabit(h.id, t, s, tg, d))
            editing = false
        }
        VfButton("Cancel", { editing = false }, kind = ButtonKind.GHOST, compact = true)
        return
    }
    val week = if (h.week.size == 7) h.week.map { if (it.done) 2 else if (it.scheduled) 1 else 0 } else List(7) { 0 }
    val sub = listOfNotNull(habitSchedule(h.schedule), if (!h.scheduledToday && !h.doneToday) tr(S.GH_NOT_TODAY) else null).joinToString(" \u00b7 ")
    HabitWeekRow(
        title = h.title + if (h.archived) " (archived)" else "",
        streak = h.streak,
        doneToday = h.doneToday,
        week = week,
        todayIndex = todayIdx,
        scheduledToday = h.scheduledToday,
        onToggleToday = if (h.archived) null else ({ onIntent(GoalsIntent.SetHabitDoneToday(h.id, !h.doneToday)) }),
        subtitle = sub,
        trailing = {
            RowMenu(
                "Habit ${h.title}",
                listOf(
                    tr(S.GH_EDIT) to { editing = true },
                    tr(if (h.archived) S.GH_RESTORE else S.GH_ARCHIVE) to { onIntent(GoalsIntent.SetHabitArchived(h.id, !h.archived)) },
                ),
            )
        },
    )
}

/** Quiet "⋯" menu with plain actions (edit / add project / archive). */
@Composable
private fun RowMenu(what: String, actions: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        VfIconButton(VfIcons.More, "Actions for $what", { open = true }, size = VfSize.controlS)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((label, run) in actions) {
                DropdownMenuItem(text = { Text(label) }, onClick = {
                    open = false
                    run()
                })
            }
        }
    }
}

/** "daily" / "weekdays" / "Mon, Wed, Fri" (the stored schedule in plain words). */
internal fun habitSchedule(schedule: String): String = when (schedule.trim().lowercase()) {
    "daily" -> "Every day"
    "weekdays" -> "Weekdays"
    else -> schedule.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ") { it.replaceFirstChar { ch -> ch.uppercase() } }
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
            Field("Days (daily, weekdays or mon,wed,fri)", schedule, Modifier.weight(1f)) { schedule = it }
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


