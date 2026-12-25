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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
 * Plan tab (ARCHITECTURE §8 + §18): vertical day timeline with time gutter and current-time line,
 * lock, drag (long-press) / ±15 min, fixed events, energy check-in, re-plan, and "Not today".
 * Emits intents only; all state changes happen in the runtime through `EventStore.append()`.
 */
@Composable
fun PlanTab(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var selectedBlockId by remember { mutableStateOf<String?>(null) }
    var selectedFixedId by remember { mutableStateOf<String?>(null) }
    var fixedFormOpen by remember { mutableStateOf(false) }

    val compact = Vf.compact
    // Phone: the inspector stacks under the timeline only while something needs it.
    val railNeeded = !compact || selectedBlockId != null || selectedFixedId != null || plan.drafts.isNotEmpty() || fixedFormOpen
    com.vaultflow.shared.ui.kit.SplitPane(compact) { mainMod ->
        Column(mainMod.fillMaxHeight()) {
            PlanToolbar(plan, onIntent, onAddFixed = { fixedFormOpen = true })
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
            Spacer(Modifier.height(VfSpace.m))
            if (plan.dayEndMs > plan.dayStartMs) {
                VfSurface(Modifier.fillMaxWidth().weight(1f)) {
                    Timeline(
                        plan = plan,
                        selectedBlockId = selectedBlockId,
                        onSelectBlock = { selectedBlockId = it; selectedFixedId = null },
                        onSelectFixed = { selectedFixedId = it; selectedBlockId = null },
                        onIntent = onIntent,
                    )
                }
            } else {
                EmptyState(EmptyArt.CALENDAR, tr(S.PLAN_EMPTY_TITLE), tr(S.PLAN_EMPTY_BODY)) {
                    VfButton(tr(S.PLAN_MY_DAY), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh)
                }
            }
        }
        if (railNeeded) Column(
            Modifier.then(if (compact) Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(top = VfSpace.s) else Modifier.width(VfSize.inspector).fillMaxHeight())
                .verticalScroll(rememberScrollState()).padding(bottom = if (compact) VfSpace.s else VfSpace.huge),
            verticalArrangement = Arrangement.spacedBy(if (compact) VfSpace.s else VfSpace.l),
        ) {
            // Slice 8d: propose_plan drafts. Nothing changes until Accept.
            for (d in plan.drafts) PlanDraftCard(d, onIntent)
            val block = plan.blocks.firstOrNull { it.id == selectedBlockId }
            val fixed = plan.fixedEvents.firstOrNull { it.id == selectedFixedId }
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
                compact -> Unit // phone: no hint card; tap a block to inspect it
                else -> VfCard {
                    Text(tr(S.PLAN_SELECT_BLOCK), style = Vf.type.bodyStrong, color = Vf.colors.text)
                    Text(
                        "Click a block to start, finish, skip, nudge or lock it. Long-press and drag to move it in 15-minute steps.",
                        style = Vf.type.bodySmall,
                        color = Vf.colors.textMuted,
                        modifier = Modifier.padding(top = VfSpace.xs),
                    )
                }
            }
            if (fixedFormOpen) FixedEventForm(onIntent, onClose = { fixedFormOpen = false })
            NotTodayCard(plan)
        }
    }
}

@Composable
private fun PlanToolbar(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit, onAddFixed: () -> Unit) {
    if (Vf.compact) {
        // Phone: energy + one primary action; "Fixed event" becomes an icon.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.PLAN_ENERGY) + (plan.latestEnergy?.let { " · " + HumanFormat.energy(it) } ?: ""), style = Vf.type.label, color = Vf.colors.textMuted)
            Spacer(Modifier.width(VfSpace.s))
            Segmented((1..5).map { it to "$it" }, plan.latestEnergy, { onIntent(VaultFlowIntent.LogEnergy(it)) }, description = "Energy check-in: 1 low, 5 high. Re-plan puts deep work where your energy fits.")
            Spacer(Modifier.weight(1f))
            com.vaultflow.shared.ui.kit.VfIconButton(VfIcons.Plus, tr(S.PLAN_FIXED_EVENT), onAddFixed, size = com.vaultflow.shared.ui.theme.VfSize.touch)
            VfButton(tr(S.PLAN_REPLAN), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.PRIMARY, compact = true)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(S.PLAN_ENERGY_NOW), style = Vf.type.label, color = Vf.colors.textMuted)
        Spacer(Modifier.width(VfSpace.s))
        Segmented((1..5).map { it to HumanFormat.energy(it) }, plan.latestEnergy, { onIntent(VaultFlowIntent.LogEnergy(it)) }, description = "Energy check-in: 1 low, 5 high. Re-plan puts deep work where your energy fits.")
        Spacer(Modifier.weight(1f))
        VfButton(tr(S.PLAN_FIXED_EVENT), onAddFixed, icon = VfIcons.Plus)
        Spacer(Modifier.width(VfSpace.s))
        VfButton(tr(S.PLAN_REPLAN), { onIntent(VaultFlowIntent.RequestReplan) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh)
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
private fun NotTodayCard(plan: PlanUiState) {
    val c = Vf.colors
    var showAll by remember { mutableStateOf(false) }
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.PLAN_NOT_TODAY), style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
            if (plan.notToday.isNotEmpty()) Text("${plan.notToday.size}", style = Vf.type.time, color = c.textFaint)
        }
        if (plan.notToday.isEmpty()) {
            Text(tr(S.PLAN_ALL_FITS), style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
        } else {
            for (n in if (showAll) plan.notToday else plan.notToday.take(NOT_TODAY_CAP)) {
                Column(Modifier.fillMaxWidth().padding(top = VfSpace.s)) {
                    Text(n.title.ifEmpty { n.itemId }, style = Vf.type.bodySmall, color = c.text)
                    Text(PlanMessages.notTodayReason(n.reason), style = Vf.type.caption, color = c.textFaint)
                }
            }
            if (plan.notToday.size > NOT_TODAY_CAP) {
                VfButton(
                    if (showAll) "Show fewer" else "Show all ${plan.notToday.size}",
                    { showAll = !showAll },
                    kind = ButtonKind.GHOST,
                    compact = true,
                    modifier = Modifier.padding(top = VfSpace.xs),
                )
            }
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

            // Now-line under the blocks so it never strikes through block text; the gradient time pill\n            // and pulse dot stay visible in the gutter.
            if (nowMin != null) {
                Row(Modifier.offset(y = (nowMin * DP_PER_MIN).dp - VfSpace.s).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(gutter).padding(start = VfSpace.xs), contentAlignment = Alignment.CenterStart) {
                        Text(
                            IstFormatter.formatTime(plan.dayStartMs + nowMin * 60_000L),
                            style = Vf.type.time,
                            color = Color.White,
                            modifier = Modifier.clip(VfRadius.pill).background(Vf.gradientH).padding(horizontal = VfSpace.xs + VfSpace.xxs),
                        )
                    }
                    NowPulseDot()
                    // Glowing now-line: a soft wide band under a crisp 1.5 dp gradient line.
                    Box(Modifier.weight(1f).height(VfSpace.s), contentAlignment = Alignment.CenterStart) {
                        val gA = c.gradA
                        val gB = c.gradB
                        Box(
                            Modifier.fillMaxWidth().height(VfSpace.s).drawBehind {
                                drawRect(Brush.verticalGradient(listOf(Color.Transparent, gA.copy(alpha = 0.22f), Color.Transparent)))
                            },
                        )
                        Box(Modifier.fillMaxWidth().height(1.5.dp).background(Brush.horizontalGradient(listOf(gA, gB, gB.copy(alpha = 0.15f)))))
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

/** Now-line head: a solid gradient dot with a slow, soft halo pulse. */
@Composable
private fun NowPulseDot() {
    val c = Vf.colors
    val pulse = rememberInfiniteTransition()
    val r by pulse.animateFloat(0.35f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Reverse))
    val gA = c.gradA
    Box(Modifier.size(VfSpace.l), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(VfSpace.l).drawBehind {
                drawCircle(Brush.radialGradient(listOf(gA.copy(alpha = 0.55f * r), Color.Transparent)), radius = size.minDimension / 2)
            },
        )
        Box(Modifier.size(VfSpace.s).clip(VfRadius.pill).background(Vf.gradient))
    }
}
