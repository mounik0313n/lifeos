package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private const val DP_PER_MIN = 1.5f
private const val LABEL_WIDTH_DP = 52

/**
 * Plan tab (ARCHITECTURE §8 + §18): today's timeline, lock, drag (long-press) / ±15 min,
 * fixed events, energy check-in, re-plan, and "Not today". Emits intents only; all state
 * changes happen in the runtime through `EventStore.append()`.
 */
@Composable
fun PlanTab(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var selectedBlockId by remember { mutableStateOf<String?>(null) }
    var selectedFixedId by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PlanHeader(plan, onIntent)
        plan.message?.let { msg ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(VaultFlowIntent.DismissPlanMessage) }) { Text("OK") }
            }
        }
        // Slice 8d: propose_plan drafts (nothing changes until Accept) + undo of the last accepted draft.
        for (d in plan.drafts) PlanDraftCard(d, onIntent)
        plan.acceptedDraftId?.let { id ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Draft accepted.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { onIntent(BrainToolsIntent.UndoAcceptDraft(id)) }) { Text("Undo accept") }
            }
        }
        FixedEventForm(onIntent)

        val block = plan.blocks.firstOrNull { it.id == selectedBlockId }
        val fixed = plan.fixedEvents.firstOrNull { it.id == selectedFixedId }
        if (block != null) {
            SelectedBlockBar(block, onIntent)
        } else if (fixed != null) {
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${fixed.title} · ${IstFormatter.formatTime(fixed.startAt)}–${IstFormatter.formatTime(fixed.endAt)}", modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    onIntent(VaultFlowIntent.DeleteFixedEvent(fixed.id))
                    selectedFixedId = null
                }) { Text("Remove") }
            }
        }

        Spacer(Modifier.height(8.dp))
        if (plan.dayEndMs > plan.dayStartMs) {
            Timeline(
                plan = plan,
                selectedBlockId = selectedBlockId,
                onSelectBlock = { selectedBlockId = it; selectedFixedId = null },
                onSelectFixed = { selectedFixedId = it; selectedBlockId = null },
                onIntent = onIntent,
            )
        }

        Spacer(Modifier.height(12.dp))
        Text("Not today", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        if (plan.notToday.isEmpty()) {
            Text("Everything open fits today.", style = MaterialTheme.typography.bodySmall)
        } else {
            for (n in plan.notToday) {
                    Text("• ${n.title.ifEmpty { n.itemId }}: ${PlanMessages.notTodayReason(n.reason)}", style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PlanHeader(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = if (plan.hasPlan) "Plan for ${plan.day}" else "No plan yet for ${plan.day}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Button(onClick = { onIntent(VaultFlowIntent.RequestReplan) }) { Text("Re-plan") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Energy:", modifier = Modifier.padding(top = 12.dp))
        for (v in 1..5) {
            val selected = plan.latestEnergy == v
            if (selected) {
                Button(onClick = { onIntent(VaultFlowIntent.LogEnergy(v)) }) { Text("$v") }
            } else {
                OutlinedButton(onClick = { onIntent(VaultFlowIntent.LogEnergy(v)) }) { Text("$v") }
            }
        }
    }
}

@Composable
private fun FixedEventForm(onIntent: (VaultFlowIntent) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("") }
    var end by remember { mutableStateOf("") }
    if (!open) {
        TextButton(onClick = { open = true }) { Text("+ Fixed event") }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = start, onValueChange = { start = it }, label = { Text("Start (HH:mm)") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = end, onValueChange = { end = it }, label = { Text("End (HH:mm)") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                onIntent(VaultFlowIntent.AddFixedEvent(title, start, end))
                title = ""; start = ""; end = ""; open = false
            }) { Text("Add") }
            TextButton(onClick = { open = false }) { Text("Cancel") }
        }
    }
}

@Composable
private fun SelectedBlockBar(block: PlanBlockUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            "${block.title} · ${IstFormatter.formatTime(block.startAt)}–${IstFormatter.formatTime(block.endAt)}" +
                (if (block.locked) " · locked" else "") + blockTags(block),
            style = MaterialTheme.typography.bodyMedium,
        )
        // Slice 5a: Start / Done / Skip (re-plans on > 50 % overrun or a second skip).
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val open = block.status == "planned" || block.status == "started"
            if (block.status == "planned") OutlinedButton(onClick = { onIntent(GoalsIntent.StartBlock(block.id)) }) { Text("Start") }
            if (open) Button(onClick = { onIntent(GoalsIntent.DoneBlock(block.id)) }) { Text("Done") }
            if (open) OutlinedButton(onClick = { onIntent(GoalsIntent.SkipBlock(block.id)) }) { Text("Skip") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onIntent(VaultFlowIntent.NudgeBlock(block.id, -PlanTimelineMath.GRID_MIN)) }) { Text("−15") }
            OutlinedButton(onClick = { onIntent(VaultFlowIntent.NudgeBlock(block.id, PlanTimelineMath.GRID_MIN)) }) { Text("+15") }
            Button(onClick = { onIntent(VaultFlowIntent.SetBlockLocked(block.id, !block.locked)) }) {
                Text(if (block.locked) "Unlock" else "Lock")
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
    val totalMin = PlanTimelineMath.durationMinutes(plan.dayStartMs, plan.dayEndMs)
    val density = LocalDensity.current
    val pxPerMin = with(density) { DP_PER_MIN.dp.toPx() }

    Box(modifier = Modifier.fillMaxWidth().height((totalMin * DP_PER_MIN).dp)) {
        // Hour grid lines + labels.
        var m = (60 - IstFormatter.formatTime(plan.dayStartMs).substringAfter(':').toInt()) % 60
        while (m <= totalMin) {
            val at = plan.dayStartMs + m * 60_000L
            Row(modifier = Modifier.offset(y = (m * DP_PER_MIN).dp).fillMaxWidth()) {
                Text(IstFormatter.formatTime(at), style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(LABEL_WIDTH_DP.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
            }
            m += 60
        }

        for (f in plan.fixedEvents) {
            val top = PlanTimelineMath.minutesFromTop(f.startAt, plan.dayStartMs)
            val dur = PlanTimelineMath.durationMinutes(maxOf(f.startAt, plan.dayStartMs), minOf(f.endAt, plan.dayEndMs))
            Box(
                modifier = Modifier
                    .offset(y = (top * DP_PER_MIN).dp)
                    .padding(start = LABEL_WIDTH_DP.dp)
                    .fillMaxWidth()
                    .height((dur * DP_PER_MIN).dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onSelectFixed(f.id) }
                    .padding(4.dp),
            ) {
                Text("${f.title} (fixed)", style = MaterialTheme.typography.labelMedium)
            }
        }

        for (b in plan.blocks) {
            key(b.id) {
                var dragPx by remember(b.id, b.startAt) { mutableFloatStateOf(0f) }
                val top = PlanTimelineMath.minutesFromTop(b.startAt, plan.dayStartMs)
                val dur = PlanTimelineMath.durationMinutes(b.startAt, b.endAt)
                val selected = b.id == selectedBlockId
                Box(
                    modifier = Modifier
                        .offset { IntOffset(0, (top * pxPerMin + dragPx).roundToInt()) }
                        .padding(start = LABEL_WIDTH_DP.dp)
                        .fillMaxWidth()
                        .height((dur * DP_PER_MIN).dp)
                        .background(blockColor(b))
                        .border(if (selected) 2.dp else 1.dp, MaterialTheme.colorScheme.primary)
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
                        .padding(4.dp),
                ) {
                    Text(
                        text = (if (b.locked) "\uD83D\uDD12 " else "") + b.title.ifEmpty { "(untitled)" } +
                            " · ${IstFormatter.formatTime(b.startAt)}–${IstFormatter.formatTime(b.endAt)}" + blockTags(b),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

/** Slice 5a labels: habit, overdue, progress, skip count. */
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

@Composable
private fun blockColor(b: PlanBlockUiModel) = when {
    b.status == "done" || b.status == "skipped" -> MaterialTheme.colorScheme.surfaceVariant
    b.overdue -> MaterialTheme.colorScheme.errorContainer
    b.kind == "habit" -> MaterialTheme.colorScheme.secondaryContainer
    else -> MaterialTheme.colorScheme.primaryContainer
}
