package com.vaultflow.shared.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.events.STATUS_ARCHIVED
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.datetime.LocalDate

/**
 * Selftest / preview hook: the id of the task whose editor starts open (null = all closed). The live apps never set it.
 */
val LocalTaskEditorOpenId = staticCompositionLocalOf<String?> { null }

/** A request to open one task's editor (`VaultFlowIntent.OpenTask`, e.g. a reminder tap); [nonce] lets the same id reopen. */
data class OpenTaskRequest(val id: String?, val nonce: Long)

/** Provided by [VaultFlowApp] from `state.openTaskId` / `state.openTaskNonce`. */
val LocalOpenTaskRequest = androidx.compose.runtime.compositionLocalOf { OpenTaskRequest(null, 0) }

/**
 * Item row for Now / Inbox / Vault. Tapping the row (or the Edit action) opens the full editor inline (P0-1):
 * title, notes, a date / time picker, priority and a "More details" fold (energy, minutes, project, type, area), plus
 * Archive and Delete. Emits intents only; every change is one undoable event and shows a snackbar with Undo.
 */
@Composable
internal fun TaskItemCard(
    item: ItemUiModel,
    projects: List<ProjectUiModel>,
    onIntent: (VaultFlowIntent) -> Unit,
    subtitle: String? = null,
    extraMeta: @Composable (() -> Unit)? = null,
) {
    val previewOpen = LocalTaskEditorOpenId.current == item.id
    var editing by remember(item.id) { mutableStateOf(previewOpen) }
    val done = item.status == "done"
    val nowMs = LocalVfNowMs.current
    val lang = LocalUiLang.current
    val gate = LocalSensitiveOpenGate.current // H1: sensitive items re-auth before the editor opens
    val open = { if (!item.isPending) gate.requestOpen(item.sensitivity) { editing = true } }
    // OpenTask (reminder tap): open this row's editor once per request; the same id reopens on a new nonce.
    val request = LocalOpenTaskRequest.current
    androidx.compose.runtime.LaunchedEffect(request.nonce) {
        if (request.id == item.id && request.nonce > 0) open()
    }
    if (editing) {
        // Open: the row turns into the editor card (the title becomes the editable field, no duplicate header).
        EditorCard(Modifier.animateContentSize(VfMotion.expand)) {
            TaskEditorForm(item, projects, onClose = { editing = false }, onIntent = onIntent)
        }
        return
    }
    ListRow(
        title = item.title,
        done = done,
        subtitle = subtitle,
        modifier = Modifier.animateContentSize(VfMotion.expand),
        onClick = if (item.isPending) null else open,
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
                    Text(HumanFormat.friendly(due, nowMs, lang), style = Vf.type.time, color = if (overdue) Vf.colors.danger else Vf.colors.textMuted)
                    if (overdue) Text(if (lang == com.vaultflow.shared.ui.i18n.UiLang.EN) "overdue" else HumanFormat.overdue(lang), style = Vf.type.caption, color = Vf.colors.danger)
                }
            }
        },
        actions = if (item.isPending) null else {
            { VfIconButton(VfIcons.Edit, VfStrings.get(S.TASK_EDIT, lang, item.title), open) }
        },
    )
}

/** The open editor's surface: raised card, 20 dp corners, a thin lime edge (no tinted fill). */
@Composable
private fun EditorCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = Vf.colors
    Column(
        modifier.fillMaxWidth().clip(VfRadius.l).background(c.raised).border(VfSize.hairline, c.accent.copy(alpha = 0.55f), VfRadius.l)
            .padding(horizontal = if (Vf.compact) VfSpace.l else VfSpace.xl, vertical = VfSpace.l),
    ) { content() }
}

/**
 * P0-1 call-site hook: the same editor for a task shown by id (e.g. a Plan block or the Now hero). Renders nothing if
 * the task is not in [items] (deleted, or not loaded yet).
 */
@Composable
fun TaskEditorPanel(itemId: String, items: List<ItemUiModel>, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit, onClose: () -> Unit) {
    val item = items.firstOrNull { it.id == itemId && !it.isPending } ?: return
    EditorCard { TaskEditorForm(item, projects, onClose = onClose, onIntent = onIntent) }
}

@Composable
private fun ItemChips(item: ItemUiModel, projects: List<ProjectUiModel>) {
    // At most MAX_ROW_CHIPS chips, safety flags first. "Task" is implied and the due time is the trailing label.
    data class Spec(val text: String, val tone: Tone, val icon: ImageVector?)
    val archived = tr(S.TASK_ARCHIVED_CHIP)
    val specs = buildList {
        if (item.caps.any { it != CapSource.USER }) add(Spec("From outside", Tone.WARNING, VfIcons.Shield))
        if (item.isPending) add(Spec("Queued", Tone.WARNING, null))
        if (item.status == STATUS_ARCHIVED) add(Spec(archived, Tone.NEUTRAL, VfIcons.Archive))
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

/** Priority chips: captures start at 0, which reads as Normal. */
internal fun priorityChoice(p: Int): Int = when {
    p <= 0 -> 2
    else -> p.coerceIn(1, 3)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskEditorForm(item: ItemUiModel, projects: List<ProjectUiModel>, onClose: () -> Unit, onIntent: (VaultFlowIntent) -> Unit) {
    val nowMs = LocalVfNowMs.current ?: item.updatedAt
    val lang = LocalUiLang.current
    val compact = Vf.compact
    val initialDue = item.dueAt?.let(DuePicker::fromEpochMs)
    var title by remember(item.id) { mutableStateOf(item.title) }
    // A capture whose notes just repeat the title shows empty notes; untouched notes are saved back unchanged.
    val shownBody = item.body.takeIf { it != item.title }.orEmpty()
    var body by remember(item.id) { mutableStateOf(shownBody) }
    var date by remember(item.id) { mutableStateOf(initialDue?.first) }
    var minute by remember(item.id) { mutableStateOf(initialDue?.second ?: DuePicker.EVENING_MIN) }
    var customTime by remember(item.id) { mutableStateOf("") }
    var priority by remember(item.id) { mutableStateOf(priorityChoice(item.priority)) }
    var energy by remember(item.id) { mutableStateOf(item.energy) }
    var estimate by remember(item.id) { mutableStateOf(item.estimateMin?.toString() ?: "") }
    var projectId by remember(item.id) { mutableStateOf(item.projectId) }
    var kind by remember(item.id) { mutableStateOf(item.kind) }
    var area by remember(item.id) { mutableStateOf(item.area) }
    var more by remember(item.id) { mutableStateOf(false) }
    var confirmDelete by remember(item.id) { mutableStateOf(false) }

    val customMinute = customTime.takeIf { it.isNotBlank() }?.let(DuePicker::parseTime)
    val customBad = customTime.isNotBlank() && customMinute == null
    val effectiveMinute = customMinute ?: minute
    val dueAt = date?.let { DuePicker.toEpochMs(it, effectiveMinute) }
    val titleOk = title.isNotBlank()
    val canSave = titleOk && !customBad

    val save = save@{
        if (!canSave) return@save
        val kindChange = kind.takeIf { it != item.kind }
        val areaChange = area?.takeIf { it != item.area }
        if (kindChange != null || areaChange != null) onIntent(VaultIntent.CorrectLabels(item.id, kindChange, areaChange))
        val p = priority.takeIf { it != priorityChoice(item.priority) }
        onIntent(GoalsIntent.SaveTask(item.id, title, if (body == shownBody) item.body else body, p, energy, estimate, dueAt, projectId))
        onClose()
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(VfSpace.l),
        modifier = Modifier.fillMaxWidth().padding(top = VfSpace.xs, bottom = VfSpace.xs),
    ) {
        // Title + notes: the task itself, written big and calm. Done check on the left, close on the right.
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            if (!compact) Box(Modifier.padding(top = VfSpace.s)) {
                VfCheck(
                    checked = item.status == "done",
                    onToggle = { onIntent(GoalsIntent.SetTaskDone(item.id, item.status != "done")) },
                    description = if (item.status == "done") "Reopen ${item.title}" else "Mark ${item.title} done",
                    tone = Tone.SUCCESS,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = tr(S.TASK_TITLE_HINT),
                    large = true,
                    textStyle = Vf.type.title,
                    singleLine = !compact, // phones wrap a long title instead of cutting it off
                    onSubmit = if (compact) null else save,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!titleOk) Text(tr(S.TASK_TITLE_REQUIRED), style = Vf.type.caption, color = Vf.colors.danger, modifier = Modifier.padding(start = VfSpace.xs))
                VfTextField(
                    value = body,
                    onValueChange = { body = it },
                    placeholder = tr(S.TASK_NOTES_HINT),
                    singleLine = false,
                    leadingIcon = VfIcons.Edit,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Box(Modifier.padding(top = VfSpace.xs)) { VfIconButton(VfIcons.Close, tr(S.TASK_CLOSE), onClose) }
        }

        val pickDate: (LocalDate?) -> Unit = { d ->
            if (d != null && date == null && customMinute == null) minute = DuePicker.defaultMinute(d, nowMs)
            date = d
        }
        val whenBlock = @Composable {
            Section(tr(S.TASK_WHEN), trailing = dueAt?.let { HumanFormat.friendly(it, nowMs, lang) } ?: tr(S.TASK_NO_DATE)) {
                WhenChips(
                    date = date,
                    minute = effectiveMinute,
                    customTime = customTime,
                    customBad = customBad,
                    nowMs = nowMs,
                    onDate = pickDate,
                    onMinute = { minute = it; customTime = "" },
                    onCustom = { customTime = it },
                )
            }
        }
        val priorityBlock = @Composable {
            Section(tr(S.TASK_PRIORITY)) {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    for ((value, key) in listOf(1 to S.TASK_P_LOW, 2 to S.TASK_P_NORMAL, 3 to S.TASK_P_HIGH)) {
                        ChoicePill(tr(key), selected = priority == value, icon = if (value == 3) VfIcons.Flag else null) { priority = value }
                    }
                }
            }
        }
        if (compact) {
            whenBlock()
            MonthGrid(date, nowMs, Modifier.fillMaxWidth(), pickDate)
            priorityBlock()
        } else {
            // Wide: when + priority on the left, the month grid on the right (no dead space under the chips).
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl), modifier = Modifier.padding(start = VfSpace.xxxl)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.xl)) {
                    whenBlock()
                    priorityBlock()
                }
                MonthGrid(date, nowMs, Modifier.width(280.dp), pickDate)
            }
        }

        // More details: the planner's inputs, folded away.
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m), modifier = Modifier.padding(start = if (compact) 0.dp else VfSpace.xxxl)) {
            Row(
                Modifier.clip(VfRadius.s).clickable(role = Role.Button) { more = !more }.padding(vertical = VfSpace.xs, horizontal = VfSpace.xxs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
            ) {
                Icon(VfIcons.ChevronRight, contentDescription = null, tint = Vf.colors.textMuted, modifier = Modifier.size(VfSize.iconS).rotate(if (more) 90f else 0f))
                Text(tr(S.TASK_MORE), style = Vf.type.label, color = Vf.colors.textMuted)
            }
            AnimatedVisibility(more) {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m), modifier = Modifier.padding(start = VfSpace.l)) {
                    LabeledControl(tr(S.TASK_ENERGY) + (energy?.let { " · " + HumanFormat.energy(it) } ?: "")) {
                        Segmented((1..5).map { it to if (compact) "$it" else HumanFormat.energy(it) }, energy, { energy = if (energy == it) null else it }, description = "Energy: 1 very low to 5 high")
                    }
                    Field(tr(S.TASK_ESTIMATE), estimate, Modifier.width(if (compact) 160.dp else 200.dp)) { estimate = it.filter(Char::isDigit).take(3) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        val none = tr(S.TASK_NONE)
                        Picker(
                            label = tr(S.TASK_PROJECT),
                            selected = projects.firstOrNull { it.id == projectId }?.title ?: none,
                            options = listOf<Pair<String?, String>>(null to none) + projects.filter { !it.archived }.map { it.id to it.title },
                            onPick = { projectId = it },
                        )
                        Picker(tr(S.TASK_KIND), kind, KIND_OPTIONS.map { it to it }) { kind = it }
                        Picker(tr(S.TASK_AREA), area ?: none, AREA_OPTIONS.map { it to it }) { area = it }
                    }
                }
            }
        }

        VfDivider()
        if (confirmDelete) {
            // Inline confirm (no dialog): quiet text, one destructive button.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Text(tr(S.TASK_DELETE_ASK), style = Vf.type.body, color = Vf.colors.text, modifier = Modifier.weight(1f))
                VfButton(tr(S.TASK_KEEP), { confirmDelete = false }, kind = ButtonKind.GHOST)
                VfButton(tr(S.TASK_DELETE), {
                    onIntent(GoalsIntent.DeleteTask(item.id))
                    onClose()
                }, kind = ButtonKind.DANGER)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton(tr(S.TASK_SAVE), save, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, enabled = canSave, touch = compact)
                VfButton(tr(S.TASK_CANCEL), onClose, kind = ButtonKind.GHOST, touch = compact)
                Spacer(Modifier.weight(1f))
                val archived = item.status == STATUS_ARCHIVED
                VfButton(tr(if (archived) S.TASK_RESTORE else S.TASK_ARCHIVE), {
                    onIntent(GoalsIntent.SetTaskArchived(item.id, !archived))
                    onClose()
                }, kind = ButtonKind.GHOST, icon = VfIcons.Archive, compact = compact)
                QuietDanger(tr(S.TASK_DELETE)) { confirmDelete = true }
            }
        }
    }
}

/** Overline label (+ optional right-aligned value) above a block of controls. */
@Composable
private fun Section(label: String, trailing: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label.uppercase(), style = Vf.type.overline, color = Vf.colors.textMuted, modifier = Modifier.weight(1f))
            if (trailing != null) Text(trailing, style = Vf.type.bodyStrong, color = Vf.colors.text)
        }
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhenChips(
    date: LocalDate?,
    minute: Int,
    customTime: String,
    customBad: Boolean,
    nowMs: Long,
    onDate: (LocalDate?) -> Unit,
    onMinute: (Int) -> Unit,
    onCustom: (String) -> Unit,
) {
    val quick = DuePicker.quickFor(date, nowMs)
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for ((q, key) in QUICK_CHIPS) {
                ChoicePill(tr(key), selected = quick == q, icon = if (q == DuePicker.Quick.NONE) VfIcons.Close else null) { onDate(DuePicker.quickDate(q, nowMs)) }
            }
        }
        AnimatedVisibility(date != null) {
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    for ((m, key) in TIME_CHIPS) {
                        ChoicePill("${tr(key)} · ${HumanFormat.clock12(m / 60, m % 60)}", selected = customTime.isBlank() && minute == m, icon = VfIcons.Clock) { onMinute(m) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    Text(tr(S.TASK_CUSTOM_TIME), style = Vf.type.label, color = Vf.colors.textMuted)
                    VfTextField(
                        value = customTime.ifBlank { if (minute !in TIME_CHIPS.map { it.first }) DuePicker.formatMinute(minute) else "" },
                        onValueChange = { onCustom(it.filter { ch -> ch.isDigit() || ch == ':' }.take(5)) },
                        placeholder = "hh:mm",
                        modifier = Modifier.width(96.dp),
                    )
                    if (customBad) Text(tr(S.TASK_BAD_TIME), style = Vf.type.caption, color = Vf.colors.danger)
                }
            }
        }
    }
}

/** Small month grid (Monday first, IST). Past days are faint but still pickable (an overdue task keeps its date). */
@Composable
private fun MonthGrid(selected: LocalDate?, nowMs: Long, modifier: Modifier, onPick: (LocalDate?) -> Unit) {
    val lang = LocalUiLang.current
    val today = DuePicker.today(nowMs)
    val start = selected ?: today
    var shown by remember(selected == null) { mutableStateOf(start.year to start.month) }
    val (year, month) = shown
    val c = Vf.colors
    Column(
        modifier.clip(VfRadius.l).background(c.sunken).border(VfSize.hairline, c.border, VfRadius.l).padding(VfSpace.m),
        verticalArrangement = Arrangement.spacedBy(VfSpace.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${VfStrings.monthsLong(lang)[month.ordinal]} $year", style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f).padding(start = VfSpace.xs))
            VfIconButton(VfIcons.ChevronRight, tr(S.TASK_PREV_MONTH), { shown = DuePicker.shiftMonth(year, month, -1) }, modifier = Modifier.rotate(180f), size = 28.dp)
            VfIconButton(VfIcons.ChevronRight, tr(S.TASK_NEXT_MONTH), { shown = DuePicker.shiftMonth(year, month, 1) }, size = 28.dp)
        }
        Row(Modifier.fillMaxWidth()) {
            for (w in VfStrings.weekdaysShort(lang)) {
                Text(w.take(2), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1)
            }
        }
        for (week in DuePicker.monthGrid(year, month).chunked(7)) {
            Row(Modifier.fillMaxWidth()) {
                for (d in week) {
                    Box(Modifier.weight(1f).height(34.dp), contentAlignment = Alignment.Center) {
                        if (d != null) DayCell(d, isSelected = d == selected, isToday = d == today, isPast = d < today) { onPick(d) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(d: LocalDate, isSelected: Boolean, isToday: Boolean, isPast: Boolean, onClick: () -> Unit) {
    val c = Vf.colors
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.size(32.dp).clip(shape)
            .background(if (isSelected) c.accent else androidx.compose.ui.graphics.Color.Transparent)
            .then(if (isToday && !isSelected) Modifier.border(VfSize.hairline + VfSize.hairline / 2, c.accent, shape) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = d.toString(); selected = isSelected },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "${d.day}",
            style = Vf.type.bodySmall.copy(fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal),
            color = when {
                isSelected -> c.onAccent
                isPast -> c.textFaint
                else -> c.text
            },
        )
    }
}

/** Roomy choice pill (32 dp): selected = lime fill with black text, otherwise a quiet outline. */
@Composable
private fun ChoicePill(text: String, selected: Boolean, icon: ImageVector? = null, onClick: () -> Unit) {
    val c = Vf.colors
    val shape = VfRadius.pill
    Row(
        Modifier.heightIn(min = 32.dp).clip(shape)
            .background(if (selected) c.accent else c.surface)
            .border(VfSize.hairline, if (selected) c.accent else c.borderStrong, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = VfSpace.m, vertical = VfSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = if (selected) c.onAccent else c.textMuted, modifier = Modifier.size(VfSize.iconS))
        Text(text, style = Vf.type.label, color = if (selected) c.onAccent else c.text, maxLines = 1)
    }
}

/** Delete: plain danger-coloured text button, no fill, so it never competes with Save. */
@Composable
private fun QuietDanger(text: String, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = VfSize.control).clip(VfRadius.m).clickable(role = Role.Button, onClick = onClick).padding(horizontal = VfSpace.m),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Vf.type.bodyStrong, color = Vf.colors.danger) }
}

@Composable
internal fun LabeledControl(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(label, style = Vf.type.label, color = Vf.colors.textMuted)
        content()
    }
}

private val QUICK_CHIPS = listOf(
    DuePicker.Quick.TODAY to S.TASK_TODAY,
    DuePicker.Quick.TOMORROW to S.TASK_TOMORROW,
    DuePicker.Quick.WEEKEND to S.TASK_WEEKEND,
    DuePicker.Quick.NEXT_WEEK to S.TASK_NEXT_WEEK,
    DuePicker.Quick.NONE to S.TASK_NO_DATE,
)
private val TIME_CHIPS = listOf(
    DuePicker.MORNING_MIN to S.TASK_MORNING,
    DuePicker.AFTERNOON_MIN to S.TASK_AFTERNOON,
    DuePicker.EVENING_MIN to S.TASK_EVENING,
)
private val KIND_OPTIONS = listOf("task", "note", "reminder")
private val AREA_OPTIONS = listOf("work", "health", "home", "learning", "social", "personal")
