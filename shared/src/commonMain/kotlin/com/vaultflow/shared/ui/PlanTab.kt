package com.vaultflow.shared.ui

import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.TimelineBlock
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import kotlin.math.roundToInt

private const val DP_PER_MIN = 1.5f

/**
 * Plan tab (ARCHITECTURE §8 + §18; owner 2026-12-26 declutter: "What does my day look like?"). Default = a clean
 * agenda from the current hour to the end of the day ("Earlier · N done" collapsed on top): time pill · title ·
 * duration · check, the current block solid accent, done rows dimmed, fixed events outlined, a "now" line. Tap a
 * row for Start · Done · Skip · Lock · Move. Desk keeps the hour-grid timeline (drag to move) behind "Timeline".
 * Header: "+" (fixed event) and Re-plan. Desk rail: the draft (only when one exists) and "N didn't fit · Show".
 * The energy check-in lives on Now. Emits intents only; every change goes through `EventStore.append()`.
 */
@Composable
fun PlanTab(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var selectedBlockId by remember { mutableStateOf<String?>(null) }
    var selectedFixedId by remember { mutableStateOf<String?>(null) }
    var fixedFormOpen by remember { mutableStateOf(false) }
    var timeline by remember { mutableStateOf(false) }

    val compact = Vf.compact
    val showTimeline = timeline && !compact
    val block = plan.blocks.firstOrNull { it.id == selectedBlockId }.takeIf { showTimeline }
    val fixed = plan.fixedEvents.firstOrNull { it.id == selectedFixedId }.takeIf { showTimeline }
    // Desk rail: only while something needs it (no help card).
    val railNeeded = !compact && (plan.drafts.isNotEmpty() || plan.notToday.isNotEmpty() || fixedFormOpen || block != null || fixed != null)
    com.vaultflow.shared.ui.kit.SplitPane(compact) { mainMod ->
        Column(mainMod.fillMaxHeight()) {
            // Desk: Agenda / Timeline toggle + the quiet actions. Phone: the actions share the agenda's first row.
            if (!compact) PlanHeader(showTimeline, onToggle = { timeline = it; selectedBlockId = null; selectedFixedId = null }, onIntent, onAddFixed = { fixedFormOpen = !fixedFormOpen })
            plan.message?.let { msg ->
                Banner(msg, tone = Tone.WARNING, modifier = Modifier.padding(top = VfSpace.s)) {
                    VfButton(tr(S.C_OK), { onIntent(VaultFlowIntent.DismissPlanMessage) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
            // Slice 8d: undo of the last accepted propose_plan draft.
            plan.acceptedDraftId?.let { id ->
                Banner("Draft accepted.", tone = Tone.SUCCESS, icon = VfIcons.Check, modifier = Modifier.padding(top = VfSpace.s)) {
                    VfButton("Undo accept", { onIntent(BrainToolsIntent.UndoAcceptDraft(id)) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
                }
            }
            if (!compact) Spacer(Modifier.height(VfSpace.m))
            when {
                plan.dayEndMs <= plan.dayStartMs ->
                    EmptyState(EmptyArt.CALENDAR, tr(S.PLAN_EMPTY_TITLE), tr(S.PLAN_EMPTY_BODY)) {
                        VfButton(tr(S.PLAN_MY_DAY), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh)
                    }
                showTimeline -> VfSurface(Modifier.fillMaxWidth().weight(1f)) {
                    Timeline(
                        plan = plan,
                        selectedBlockId = selectedBlockId,
                        onSelectBlock = { selectedBlockId = it; selectedFixedId = null },
                        onSelectFixed = { selectedFixedId = it; selectedBlockId = null },
                        onIntent = onIntent,
                    )
                }
                else -> Agenda(plan, Modifier.weight(1f), onIntent, phoneActions = if (compact) ({ PlanActions(onIntent) { fixedFormOpen = !fixedFormOpen } }) else null) {
                    // Phone: drafts, the fixed-event form and "didn't fit" stack inside the agenda list.
                    if (compact) {
                        for (d in plan.drafts) PlanDraftCard(d, onIntent)
                        if (fixedFormOpen) FixedEventForm(onIntent, onClose = { fixedFormOpen = false })
                        NotTodayLine(plan)
                    }
                }
            }
        }
        if (railNeeded) Column(
            Modifier.width(VfSize.inspector).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
            verticalArrangement = Arrangement.spacedBy(VfSpace.l),
        ) {
            // Slice 8d: propose_plan drafts. Nothing changes until Accept.
            for (d in plan.drafts) PlanDraftCard(d, onIntent)
            when {
                block != null -> BlockInspector(block, onIntent, onClose = { selectedBlockId = null })
                fixed != null -> VfCard {
                    Text(tr(S.PLAN_FIXED_EVENT_OVERLINE), style = Vf.type.overline, color = Vf.colors.textMuted)
                    Text(fixed.title, style = Vf.type.title, color = Vf.colors.text, modifier = Modifier.padding(top = VfSpace.xs))
                    Text("${IstFormatter.formatTime(fixed.startAt)}–${IstFormatter.formatTime(fixed.endAt)}", style = Vf.type.time, color = Vf.colors.textMuted)
                    Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        VfButton(tr(S.C_REMOVE), {
                            onIntent(VaultFlowIntent.DeleteFixedEvent(fixed.id))
                            selectedFixedId = null
                        }, kind = ButtonKind.DANGER)
                        VfButton(tr(S.C_CLOSE), { selectedFixedId = null }, kind = ButtonKind.GHOST)
                    }
                }
            }
            if (fixedFormOpen) FixedEventForm(onIntent, onClose = { fixedFormOpen = false })
            NotTodayLine(plan)
        }
    }
}

/** Header: Agenda / Timeline (Desk only), then the quiet "+" (fixed event) and Re-plan pair. */
@Composable
private fun PlanHeader(timeline: Boolean, onToggle: (Boolean) -> Unit, onIntent: (VaultFlowIntent) -> Unit, onAddFixed: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!Vf.compact) Segmented(listOf(false to tr(S.PLAN_AGENDA), true to tr(S.PLAN_TIMELINE)), timeline, onToggle, description = "Agenda or hour timeline")
        Spacer(Modifier.weight(1f))
        PlanActions(onIntent, onAddFixed)
    }
}

/** The two quiet Plan actions: "+ Fixed event" (icon only on the phone) and Re-plan. */
@Composable
private fun PlanActions(onIntent: (VaultFlowIntent) -> Unit, onAddFixed: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        if (Vf.compact) com.vaultflow.shared.ui.kit.VfIconButton(VfIcons.Plus, tr(S.PLAN_FIXED_EVENT), onAddFixed, size = VfSize.touch)
        else VfButton(tr(S.PLAN_FIXED_EVENT), onAddFixed, kind = ButtonKind.GHOST, icon = VfIcons.Plus, compact = true)
        VfButton(tr(S.PLAN_REPLAN), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true, touch = Vf.compact)
    }
}

/** The agenda list ([PlanAgenda.view]); [footer] = phone-only extras under the rows. */
@Composable
private fun Agenda(plan: PlanUiState, modifier: Modifier, onIntent: (VaultFlowIntent) -> Unit, phoneActions: (@Composable () -> Unit)? = null, footer: @Composable () -> Unit) {
    val nowMs = LocalVfNowMs.current
    val view = PlanAgenda.view(plan, nowMs)
    var showEarlier by remember { mutableStateOf(false) }
    var openId by remember { mutableStateOf<String?>(null) }
    androidx.compose.foundation.lazy.LazyColumn(
        modifier.fillMaxWidth().widthIn(max = 820.dp),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = VfSpace.huge),
    ) {
        if (phoneActions != null) item(key = "phone-head") {
            // Phone: "Earlier · 3 done" on the left, "+" and Re-plan on the right: one row, not two.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { if (view.earlier.isNotEmpty()) EarlierLine(view, showEarlier) { showEarlier = !showEarlier } }
                phoneActions()
            }
        }
        if (view.earlier.isNotEmpty()) {
            if (phoneActions == null) item(key = "earlier") { EarlierLine(view, showEarlier) { showEarlier = !showEarlier } }
            if (showEarlier) for (r in view.earlier) item(key = "e-" + r.id) { AgendaRowView(r, r.id == openId, { openId = if (openId == r.id) null else r.id }, onIntent) }
        }
        if (view.rows.isEmpty() && view.earlier.isEmpty()) item(key = "empty") {
            EmptyState(EmptyArt.CALENDAR, tr(S.PLAN_EMPTY_TITLE), tr(S.PLAN_EMPTY_BODY)) {
                VfButton(tr(S.PLAN_MY_DAY), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh)
            }
        }
        if (view.rows.isEmpty() && view.earlier.isNotEmpty()) item(key = "day-done") {
            Text(tr(S.PLAN_DAY_DONE), style = Vf.type.body, color = Vf.colors.textMuted, modifier = Modifier.padding(VfSpace.m))
        }
        view.rows.forEachIndexed { i, r ->
            if (view.nowLineBefore == i && nowMs != null) item(key = "now-line") { NowLine(nowMs) }
            item(key = "r-" + r.id) { AgendaRowView(r, r.id == openId, { openId = if (openId == r.id) null else r.id }, onIntent) }
        }
        if (view.nowLineBefore != null && view.nowLineBefore >= view.rows.size && nowMs != null && view.rows.isNotEmpty()) item(key = "now-line") { NowLine(nowMs) }
        item(key = "footer") { Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) { footer() } }
    }
}

@Composable
private fun EarlierLine(view: PlanAgendaView, open: Boolean, onToggle: () -> Unit) {
    val c = Vf.colors
    Row(
        Modifier.fillMaxWidth().clip(VfRadius.l).clickable(onClick = onToggle).padding(horizontal = VfSpace.m, vertical = VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s))
        val open2 = view.earlierOpen
        Text(
            tr(S.PLAN_EARLIER, view.earlierDone) + if (open2 > 0) " · " + tr(S.PLAN_EARLIER_OPEN, open2) else "",
            style = Vf.type.bodySmall,
            color = c.textMuted,
        )
    }
}

@Composable
private fun NowLine(nowMs: Long) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
        Text(
            NowHome.time12(nowMs),
            style = Vf.type.time,
            color = c.onAccent,
            maxLines = 1,
            modifier = Modifier.clip(VfRadius.pill).background(c.accent).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs),
        )
        Box(Modifier.weight(1f).height(1.5.dp).background(c.accent))
    }
}

/** One agenda row (big rounded, airy) + its inline action row when open. */
@Composable
private fun AgendaRowView(r: AgendaRow, open: Boolean, onToggle: () -> Unit, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val shape = VfRadius.l
    val fg = if (r.isNow) c.onAccent else c.text
    Column(Modifier.fillMaxWidth().alpha(if (r.done && !open) 0.5f else 1f)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = VfSize.rowMin + VfSpace.s).clip(shape)
                .background(if (r.isNow) c.accent else if (r.fixed) androidx.compose.ui.graphics.Color.Transparent else c.surface)
                .border(VfSize.hairline, if (r.isNow) c.accent else if (r.fixed) c.borderStrong else c.border, shape)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onToggle)
                .semantics { contentDescription = (if (r.fixed) "Fixed event " else "Block ") + r.title }
                .padding(horizontal = VfSpace.m, vertical = VfSpace.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            com.vaultflow.shared.ui.kit.TimePill(NowHome.time12(r.startAt), active = false, muted = r.done, onAccent = r.isNow)
            Spacer(Modifier.width(VfSpace.m))
            Column(Modifier.weight(1f)) {
                Text(
                    r.title,
                    style = Vf.type.bodyStrong.copy(textDecoration = if (r.done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null),
                    color = fg,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                val sub = listOfNotNull(
                    if (r.isNow) tr(S.PLAN_NOW_UNTIL, NowHome.time12(r.endAt)) else com.vaultflow.shared.ui.widget.WidgetSnapshot.hm(r.minutes),
                    tr(S.HOME_HABITS).takeIf { r.kind == "habit" },
                    tr(S.DAY_OVERDUE).takeIf { r.overdue && !r.done },
                ).joinToString(" · ")
                Text(sub, style = Vf.type.caption, color = if (r.isNow) c.onAccent.copy(alpha = 0.72f) else if (r.overdue && !r.done) c.warning else c.textMuted, maxLines = 1)
            }
            if (r.locked) Icon(VfIcons.Lock, "Locked", tint = if (r.isNow) c.onAccent else c.textMuted, modifier = Modifier.size(VfSize.iconS).padding(end = VfSpace.xxs))
            val blockId = r.blockId
            if (blockId != null) {
                Spacer(Modifier.width(VfSpace.s))
                com.vaultflow.shared.ui.kit.VfCheck(r.done, { if (!r.done) onIntent(GoalsIntent.DoneBlock(blockId)) }, "Done: ${r.title}", enabled = !r.done, tone = if (r.isNow) Tone.NEUTRAL else Tone.ACCENT)
            }
        }
        if (open) AgendaActions(r, onIntent)
    }
}

/** Inline actions for a tapped row: Start · Done · Skip · Lock · Move (−15 / +15); fixed events: Remove. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AgendaActions(r: AgendaRow, onIntent: (VaultFlowIntent) -> Unit) {
    var moving by remember(r.id) { mutableStateOf(false) }
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(start = VfSpace.m, top = VfSpace.s, bottom = VfSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(VfSpace.s),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
    ) {
        val fixedId = r.fixedId
        val blockId = r.blockId
        if (fixedId != null) {
            VfButton(tr(S.C_REMOVE), { onIntent(VaultFlowIntent.DeleteFixedEvent(fixedId)) }, kind = ButtonKind.DANGER, compact = true, touch = Vf.compact)
        } else if (blockId != null) {
            val openBlock = r.status == "planned" || r.status == "started"
            if (r.status == "planned") VfButton(tr(S.G_START), { onIntent(GoalsIntent.StartBlock(blockId)) }, icon = VfIcons.Play, compact = true, touch = Vf.compact)
            if (openBlock) {
                VfButton(tr(S.G_DONE), { onIntent(GoalsIntent.DoneBlock(blockId)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, compact = true, touch = Vf.compact)
                VfButton(tr(S.PLAN_SKIP), { onIntent(GoalsIntent.SkipBlock(blockId)) }, kind = ButtonKind.GHOST, icon = VfIcons.Skip, compact = true, touch = Vf.compact)
            }
            VfButton(
                if (r.locked) "Unlock" else "Lock",
                { onIntent(VaultFlowIntent.SetBlockLocked(blockId, !r.locked)) },
                kind = ButtonKind.GHOST,
                icon = if (r.locked) VfIcons.Unlock else VfIcons.Lock,
                compact = true,
                touch = Vf.compact,
            )
            if (!moving) {
                VfButton(tr(S.PLAN_MOVE), { moving = true }, kind = ButtonKind.GHOST, icon = VfIcons.Clock, compact = true, touch = Vf.compact)
            } else {
                VfButton("−15", { onIntent(VaultFlowIntent.NudgeBlock(blockId, -PlanTimelineMath.GRID_MIN)) }, compact = true, touch = Vf.compact)
                VfButton("+15", { onIntent(VaultFlowIntent.NudgeBlock(blockId, PlanTimelineMath.GRID_MIN)) }, compact = true, touch = Vf.compact)
            }
        }
    }
}

/** "Not today" as one line ("2 didn't fit · Show"); the list with reasons folds out. */
@Composable
private fun NotTodayLine(plan: PlanUiState) {
    val c = Vf.colors
    if (plan.notToday.isEmpty()) return
    var showAll by remember { mutableStateOf(false) }
    VfCard(padding = VfSpace.m) {
        Row(Modifier.fillMaxWidth().clip(VfRadius.m).clickable { showAll = !showAll }, verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.PLAN_NOT_FIT, plan.notToday.size), style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
            Text(if (showAll) tr(S.C_HIDE) else tr(S.C_SHOW), style = Vf.type.label.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = c.accent)
        }
        if (showAll) for (n in plan.notToday.take(NOT_TODAY_CAP)) {
            Column(Modifier.fillMaxWidth().padding(top = VfSpace.s)) {
                Text(n.title.ifEmpty { n.itemId }, style = Vf.type.bodySmall, color = c.text)
                Text(PlanMessages.notTodayReason(n.reason), style = Vf.type.caption, color = c.textFaint)
            }
        }
    }
}

@Composable
private fun FixedEventForm(onIntent: (VaultFlowIntent) -> Unit, onClose: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("") }
    var end by remember { mutableStateOf("") }
    VfCard {
        Text(tr(S.PLAN_NEW_FIXED), style = Vf.type.bodyStrong, color = Vf.colors.text)
        Spacer(Modifier.height(VfSpace.m))
        Field("Title", title) { title = it }
        Spacer(Modifier.height(VfSpace.s))
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Field("Start (HH:mm)", start, Modifier.weight(1f)) { start = it }
            Field("End (HH:mm)", end, Modifier.weight(1f)) { end = it }
        }
        Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.C_ADD), {
                onIntent(VaultFlowIntent.AddFixedEvent(title, start, end))
                title = ""; start = ""; end = ""
                onClose()
            }, kind = ButtonKind.PRIMARY)
            VfButton(tr(S.C_CANCEL), onClose, kind = ButtonKind.GHOST)
        }
    }
}

@Composable
private fun BlockInspector(block: PlanBlockUiModel, onIntent: (VaultFlowIntent) -> Unit, onClose: () -> Unit) {
    val c = Vf.colors
    VfCard(raised = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (block.kind == "habit") "HABIT" else "BLOCK"), style = Vf.type.overline, color = c.textMuted, modifier = Modifier.weight(1f))
            com.vaultflow.shared.ui.kit.VfIconButton(VfIcons.Close, "Close", onClose, size = VfSize.controlS)
        }
        Text(block.title.ifEmpty { "(untitled)" }, style = Vf.type.title, color = c.text)
        Text("${IstFormatter.formatTime(block.startAt)}–${IstFormatter.formatTime(block.endAt)}", style = Vf.type.time, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xxs))
        val tags = blockChips(block)
        if (tags.isNotEmpty() || block.locked) {
            Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                if (block.locked) VfChip("Locked", icon = VfIcons.Lock)
                for ((t, tone) in tags) VfChip(t, tone = tone)
            }
        }
        // Slice 5a: Start / Done / Skip (re-plans on > 50 % overrun or a second skip).
        val open = block.status == "planned" || block.status == "started"
        if (open) {
            Row(Modifier.padding(top = VfSpace.l), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                if (block.status == "planned") VfButton(tr(S.G_START), { onIntent(GoalsIntent.StartBlock(block.id)) }, icon = VfIcons.Play)
                VfButton(tr(S.G_DONE), { onIntent(GoalsIntent.DoneBlock(block.id)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check)
                VfButton(tr(S.PLAN_SKIP), { onIntent(GoalsIntent.SkipBlock(block.id)) }, kind = ButtonKind.GHOST, icon = VfIcons.Skip)
            }
        }
        Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton("−15", { onIntent(VaultFlowIntent.NudgeBlock(block.id, -PlanTimelineMath.GRID_MIN)) }, compact = true)
            VfButton("+15", { onIntent(VaultFlowIntent.NudgeBlock(block.id, PlanTimelineMath.GRID_MIN)) }, compact = true)
            VfButton(
                if (block.locked) "Unlock" else "Lock",
                { onIntent(VaultFlowIntent.SetBlockLocked(block.id, !block.locked)) },
                icon = if (block.locked) VfIcons.Unlock else VfIcons.Lock,
                compact = true,
            )
        }
    }
}

@Composable
private fun Timeline(
    plan: PlanUiState,
    selectedBlockId: String?,
    onSelectBlock: (String) -> Unit,
    onSelectFixed: (String) -> Unit,
    onIntent: (VaultFlowIntent) -> Unit,
) {
    val c = Vf.colors
    val totalMin = PlanTimelineMath.durationMinutes(plan.dayStartMs, plan.dayEndMs)
    val density = LocalDensity.current
    val pxPerMin = with(density) { DP_PER_MIN.dp.toPx() }
    val nowMs = LocalVfNowMs.current
    val nowMin = nowMs?.takeIf { it in plan.dayStartMs..plan.dayEndMs }?.let { PlanTimelineMath.minutesFromTop(it, plan.dayStartMs) }
    val scroll = rememberScrollState()
    LaunchedEffect(plan.dayStartMs, nowMin != null) {
        if (nowMin != null) scroll.scrollTo(((nowMin - 90).coerceAtLeast(0) * pxPerMin).roundToInt())
    }
    val gutter = VfSize.timeGutter
    val laneStart = gutter + VfSpace.s
    Box(Modifier.fillMaxSize().verticalScroll(scroll).padding(vertical = VfSpace.m)) {
        Box(Modifier.fillMaxWidth().height((totalMin * DP_PER_MIN).dp)) {
            // Hour + half-hour grid with labels in the gutter.
            val firstHour = (60 - IstFormatter.formatTime(plan.dayStartMs).substringAfter(':').toInt()) % 60
            var m = firstHour
            while (m <= totalMin) {
                val at = plan.dayStartMs + m * 60_000L
                Box(Modifier.offset(y = (m * DP_PER_MIN).dp).padding(start = laneStart).fillMaxWidth().height(VfSize.hairline).background(c.border))
                Text(
                    IstFormatter.formatTime(at),
                    style = Vf.type.time,
                    color = c.textFaint,
                    modifier = Modifier.offset(y = (m * DP_PER_MIN).dp - VfSpace.s).width(gutter).padding(start = VfSpace.m),
                )
                val half = m + 30
                if (half <= totalMin) {
                    Box(Modifier.offset(y = (half * DP_PER_MIN).dp).padding(start = laneStart).fillMaxWidth().height(VfSize.hairline).background(c.border.copy(alpha = c.border.alpha * 0.5f)))
                }
                m += 60
            }

            // Now-line under the blocks so it never strikes through block text; the accent time pill
            // and pulse dot stay visible in the gutter.
            if (nowMin != null) {
                Row(Modifier.offset(y = (nowMin * DP_PER_MIN).dp - VfSpace.s).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(gutter).padding(start = VfSpace.xs), contentAlignment = Alignment.CenterStart) {
                        Text(
                            IstFormatter.formatTime(plan.dayStartMs + nowMin * 60_000L),
                            style = Vf.type.time,
                            color = c.onAccent,
                            maxLines = 1,
                            softWrap = false, // large text: one line that may overhang the gutter, never "14:1 / 0"
                            modifier = Modifier.wrapContentWidth(Alignment.Start, unbounded = true).clip(VfRadius.pill).background(c.accent).padding(horizontal = VfSpace.xs + VfSpace.xxs),
                        )
                    }
                    NowPulseDot()
                    // Now-line: one crisp 1.5 dp solid accent line.
                    Box(Modifier.weight(1f).height(VfSpace.s), contentAlignment = Alignment.CenterStart) {
                        Box(Modifier.fillMaxWidth().height(1.5.dp).background(c.accent))
                    }
                }
            }

            for (f in plan.fixedEvents) {
                val top = PlanTimelineMath.minutesFromTop(f.startAt, plan.dayStartMs)
                val dur = PlanTimelineMath.durationMinutes(maxOf(f.startAt, plan.dayStartMs), minOf(f.endAt, plan.dayEndMs))
                TimelineBlock(
                    title = f.title,
                    time = "${IstFormatter.formatTime(f.startAt)}–${IstFormatter.formatTime(f.endAt)}",
                    fixed = true,
                    compact = dur < 45,
                    modifier = Modifier
                        .offset(y = (top * DP_PER_MIN).dp)
                        .padding(start = laneStart, end = VfSpace.m)
                        .fillMaxWidth()
                        .height(maxOf((dur * DP_PER_MIN).dp - VfSpace.xxs, VfSize.controlS))
                        .clickable { onSelectFixed(f.id) }
                        .semantics { contentDescription = "Fixed event ${f.title}" },
                )
            }

            for (b in plan.blocks) {
                key(b.id) {
                    var dragPx by remember(b.id, b.startAt) { mutableFloatStateOf(0f) }
                    val top = PlanTimelineMath.minutesFromTop(b.startAt, plan.dayStartMs)
                    val dur = PlanTimelineMath.durationMinutes(b.startAt, b.endAt)
                    TimelineBlock(
                        title = b.title.ifEmpty { "(untitled)" },
                        time = "${IstFormatter.formatTime(b.startAt)}–${IstFormatter.formatTime(b.endAt)}",
                        tone = blockTone(b),
                        locked = b.locked,
                        done = b.status == "done" || b.status == "skipped",
                        selected = b.id == selectedBlockId,
                        compact = dur < 45,
                        tags = blockChips(b),
                        modifier = Modifier
                            .offset { IntOffset(0, (top * pxPerMin + dragPx).roundToInt()) }
                            .padding(start = laneStart, end = VfSpace.m)
                            .fillMaxWidth()
                            .height(maxOf((dur * DP_PER_MIN).dp - VfSpace.xxs, VfSize.controlS))
                            .clip(VfRadius.m)
                            .clickable { onSelectBlock(b.id) }
                            .pointerInput(b.id, b.startAt) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { onSelectBlock(b.id) },
                                    onDragEnd = {
                                        val newStart = PlanTimelineMath.draggedStartMs(b.startAt, dragPx, pxPerMin)
                                        dragPx = 0f
                                        if (newStart != b.startAt) onIntent(VaultFlowIntent.MoveBlock(b.id, newStart))
                                    },
                                    onDragCancel = { dragPx = 0f },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragPx += amount.y
                                    },
                                )
                            }
                            .semantics { contentDescription = "Block ${b.title}" + blockTags(b) },
                    )
                }
            }

        }
    }
}

/** Slice 5a chips: habit, overdue, progress, skip count. */
internal fun blockChips(b: PlanBlockUiModel): List<Pair<String, Tone>> = buildList {
    if (b.kind == "habit") add("Habit" to Tone.SUCCESS)
    if (b.overdue) add("Overdue" to Tone.DANGER)
    when (b.status) {
        "started" -> add("In progress" to Tone.AI)
        "done" -> add("Done" to Tone.SUCCESS)
        "skipped" -> add("Skipped" to Tone.NEUTRAL)
    }
    if (b.skips > 0 && b.status != "skipped") add("Skipped ${b.skips}×" to Tone.WARNING)
}

/** Slice 5a labels: habit, overdue, progress, skip count (accessibility text). */
internal fun blockTags(b: PlanBlockUiModel): String = buildString {
    if (b.kind == "habit") append(" · habit")
    if (b.overdue) append(" · OVERDUE")
    when (b.status) {
        "started" -> append(" · ▶ started")
        "done" -> append(" · ✓ done")
        "skipped" -> append(" · skipped")
    }
    if (b.skips > 0 && b.status != "skipped") append(" · skipped ${b.skips}×")
}

private const val NOT_TODAY_CAP = 10

/** Now-line head: a solid accent dot with a slow, flat halo pulse. */
@Composable
private fun NowPulseDot() {
    val c = Vf.colors
    val pulse = rememberInfiniteTransition()
    val r by pulse.animateFloat(0.35f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Reverse))
    val a = c.accent
    Box(Modifier.size(VfSpace.l), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(VfSpace.l).drawBehind {
                drawCircle(a.copy(alpha = 0.22f * r), radius = size.minDimension / 2)
            },
        )
        Box(Modifier.size(VfSpace.s).clip(VfRadius.pill).background(a))
    }
}
