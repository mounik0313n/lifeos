package com.vaultflow.shared.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Item row for Now / Inbox / Vault (Slice 5a): Done / Reopen and an inline editor for priority 1–3,
 * energy 1–5, estimate minutes, due date and project. Slice 9a adds kind / area pickers: a change is an
 * explicit correction ([VaultIntent.CorrectLabels]) that Reflex trains on. Emits intents only.
 * Hover (Desk) reveals Edit; the round check toggles done.
 */
@Composable
internal fun TaskItemCard(
    item: ItemUiModel,
    projects: List<ProjectUiModel>,
    onIntent: (VaultFlowIntent) -> Unit,
    subtitle: String? = null,
    extraMeta: @Composable (() -> Unit)? = null,
) {
    var editing by remember(item.id) { mutableStateOf(false) }
    val done = item.status == "done"
    val nowMs = LocalVfNowMs.current
    val gate = LocalSensitiveOpenGate.current // H1: sensitive items re-auth before the editor opens
    ListRow(
        title = item.title,
        done = done,
        subtitle = subtitle,
        modifier = Modifier.animateContentSize(VfMotion.expand),
        selected = editing,
        leading = {
            VfCheck(
                checked = done,
                enabled = !item.isPending,
                onToggle = { onIntent(GoalsIntent.SetTaskDone(item.id, !done)) },
                description = if (done) "Reopen ${item.title}" else "Mark ${item.title} done",
                tone = Tone.SUCCESS,
            )
        },
        meta = {
            ItemChips(item, projects)
            extraMeta?.invoke()
        },
        trailing = {
            item.dueAt?.let { due ->
                val overdue = HumanFormat.isOverdue(due, nowMs) && !done
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        HumanFormat.friendly(due, nowMs, com.vaultflow.shared.ui.i18n.LocalUiLang.current),
                        style = Vf.type.time,
                        color = if (overdue) Vf.colors.danger else Vf.colors.textMuted,
                    )
                    if (overdue) Text(com.vaultflow.shared.ui.i18n.LocalUiLang.current.let { if (it == com.vaultflow.shared.ui.i18n.UiLang.EN) "overdue" else HumanFormat.overdue(it) }, style = Vf.type.caption, color = Vf.colors.danger)
                }
            }
        },
        actions = if (item.isPending) null else {
            {
                VfIconButton(VfIcons.Edit, if (editing) "Close editor" else "Edit ${item.title}", { if (editing) editing = false else gate.requestOpen(item.sensitivity) { editing = true } }, tint = if (editing) Vf.colors.accent else null)
            }
        },
        alwaysShowActions = editing,
        expanded = if (editing) {
            {
                VfDivider(Modifier.padding(top = VfSpace.s))
                TaskEditorForm(item, projects, onCancel = { editing = false }) { intent ->
                    onIntent(intent)
                    editing = false
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun ItemChips(item: ItemUiModel, projects: List<ProjectUiModel>) {
    // At most MAX_ROW_CHIPS chips, safety flags first. "Task" is implied and the due time is the trailing label.
    data class Spec(val text: String, val tone: Tone, val icon: androidx.compose.ui.graphics.vector.ImageVector?)
    val specs = buildList {
        if (item.caps.any { it != CapSource.USER }) add(Spec("From outside", Tone.WARNING, VfIcons.Shield))
        if (item.isPending) add(Spec("Queued", Tone.WARNING, null))
        if (item.sensitivity != "normal") add(Spec(item.sensitivity.replaceFirstChar { it.uppercase() }, Tone.AI, VfIcons.Lock))
        if (item.kind != "task") add(Spec(item.kind.replaceFirstChar { it.uppercase() }, Tone.NEUTRAL, null))
        item.area?.let { add(Spec(it, Tone.NEUTRAL, null)) }
        // Quiet chips: only high priority (P1) is coloured, and only with the warning tone.
        HumanFormat.priority(item.priority)?.let { add(Spec(it, if (item.priority >= 3) Tone.WARNING else Tone.NEUTRAL, VfIcons.Flag)) }
        item.estimateMin?.let { add(Spec("${it}m", Tone.NEUTRAL, VfIcons.Clock)) }
            ?: item.projectId?.let { pid -> projects.firstOrNull { it.id == pid }?.let { add(Spec(it.title, Tone.ACCENT, VfIcons.Target)) } }
    }
    for (s in specs.take(MAX_ROW_CHIPS)) VfChip(s.text, tone = s.tone, icon = s.icon)
}

private const val MAX_ROW_CHIPS = 2
@Composable
private fun TaskEditorForm(item: ItemUiModel, projects: List<ProjectUiModel>, onCancel: () -> Unit, onSave: (VaultFlowIntent) -> Unit) {
    var priority by remember { mutableStateOf(item.priority.coerceIn(1, 3)) }
    var energy by remember { mutableStateOf(item.energy) }
    var estimate by remember { mutableStateOf(item.estimateMin?.toString() ?: "") }
    var due by remember { mutableStateOf(item.dueAt?.let(DateInput::formatDateTime) ?: "") }
    var projectId by remember { mutableStateOf(item.projectId) }
    var kind by remember { mutableStateOf(item.kind) }
    var area by remember { mutableStateOf(item.area) }
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m), modifier = Modifier.fillMaxWidth().padding(top = VfSpace.m, bottom = VfSpace.xs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl), verticalAlignment = Alignment.CenterVertically) {
            LabeledControl("Priority") { Segmented((1..3).map { it to HumanFormat.priorityShort(it) }, priority, { priority = it }, description = "Priority") }
            LabeledControl("Energy" + (energy?.let { " · " + HumanFormat.energy(it) } ?: "")) {
                Segmented((1..5).map { it to if (Vf.compact) "$it" else HumanFormat.energy(it) }, energy, { energy = if (energy == it) null else it }, description = "Energy: 1 very low to 5 high")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
            Field("Estimate (min)", estimate, Modifier.weight(1f)) { estimate = it }
            Field("Due (YYYY-MM-DD HH:mm)", due, Modifier.weight(2f)) { due = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
            Picker(
                label = "Project",
                selected = projects.firstOrNull { it.id == projectId }?.title ?: "None",
                options = listOf<Pair<String?, String>>(null to "None") + projects.filter { !it.archived }.map { it.id to it.title },
                onPick = { projectId = it },
            )
            Picker("Kind", kind, KIND_OPTIONS.map { it to it }) { kind = it }
            Picker("Area", area ?: "None", AREA_OPTIONS.map { it to it }) { area = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton("Save", kind = ButtonKind.PRIMARY, icon = VfIcons.Check, onClick = {
                val taskChanged = priority != item.priority.coerceIn(1, 3) || energy != item.energy || estimate != (item.estimateMin?.toString() ?: "") ||
                    due != (item.dueAt?.let(DateInput::formatDateTime) ?: "") || projectId != item.projectId
                val kindChange = kind.takeIf { it != item.kind }
                val areaChange = area?.takeIf { it != item.area }
                if (kindChange != null || areaChange != null) onSave(VaultIntent.CorrectLabels(item.id, kindChange, areaChange))
                if (taskChanged || (kindChange == null && areaChange == null)) {
                    onSave(GoalsIntent.EditTask(item.id, priority, energy, estimate, due, projectId))
                }
            })
            VfButton("Cancel", onCancel, kind = ButtonKind.GHOST)
        }
    }
}

@Composable
internal fun LabeledControl(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(label, style = Vf.type.label, color = Vf.colors.textMuted)
        content()
    }
}

private val KIND_OPTIONS = listOf("task", "note", "reminder")
private val AREA_OPTIONS = listOf("work", "health", "money", "home", "learning", "social", "personal")
