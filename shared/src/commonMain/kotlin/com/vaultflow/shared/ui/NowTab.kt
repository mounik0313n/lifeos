package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.vaultflow.shared.ui.kit.gradientBorder
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.tone
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Now: hero "next action", the rest of Now, and a right rail with today's blocks + Morning Pack. */
@Composable
internal fun NowTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val open = state.nowItems.filter { it.status != "done" }
    val hero = open.firstOrNull()
    // nowItems is already ranked and capped by the runtime; nowMoreCount is what stayed in Inbox.
    val rest = state.nowItems.filter { it.id != hero?.id }
    val more = state.nowMoreCount
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
        LazyColumn(
            Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(VfSpace.s),
            contentPadding = PaddingValues(bottom = VfSpace.huge + VfSpace.huge),
        ) {
            state.goals.message?.let { msg ->
                item(key = "msg") {
                    com.vaultflow.shared.ui.kit.Banner(msg, tone = Tone.DANGER) {
                        VfButton("OK", { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true)
                    }
                }
            }
            if (hero != null) {
                item(key = "hero") { HeroCard(hero, state.goals.projects, state.nowItems.count { it.status == "done" }, state.nowItems.size, onIntent) }
            }
            if (rest.isNotEmpty()) {
                item(key = "up-next") { SectionHeader("Up next", count = rest.count { it.status != "done" }) }
                items(rest, key = { it.id }) { item ->
                    Box(Modifier.animateItem(fadeInSpec = VfMotion.base(), placementSpec = VfMotion.listPlacement, fadeOutSpec = VfMotion.fast())) {
                        TaskItemCard(item, state.goals.projects, onIntent)
                    }
                }
                if (more > 0) {
                    item(key = "more") {
                        VfButton("+$more more in Inbox", { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.INBOX)) }, kind = ButtonKind.GHOST, icon = VfIcons.Inbox, compact = true)
                    }
                }
            }
            if (hero == null && rest.isEmpty()) {
                item(key = "empty") {
                    EmptyState(EmptyArt.CHECK, "You're clear for now", "Capture something above, or open Plan to see your day.") {
                        VfButton("Open plan", { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, icon = VfIcons.Plan)
                    }
                }
            }
        }
        Column(
            Modifier.width(VfSize.inspector).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
            verticalArrangement = Arrangement.spacedBy(VfSpace.l),
        ) {
            TodayCard(state.plan, onIntent)
            state.morningPack?.let { MorningPackCard(it, onIntent) } // Slice 9b
        }
    }
}

@Composable
private fun HeroCard(item: ItemUiModel, projects: List<ProjectUiModel>, done: Int, total: Int, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    val shape = VfRadius.xl
    // Signature card: gradient hairline, faint violet wash from the top-left, glass fill.
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(c.raised)
            .background(Brush.linearGradient(listOf(c.gradA.copy(alpha = if (c.isDark) 0.16f else 0.07f), Color.Transparent, c.gradB.copy(alpha = if (c.isDark) 0.07f else 0.04f))))
            .gradientBorder(shape),
    ) {
        Row(Modifier.fillMaxWidth().padding(VfSpace.xxl), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text("NEXT ACTION", style = Vf.type.overline.copy(brush = Vf.gradientH), color = c.accent)
                Spacer(Modifier.height(VfSpace.m))
                Text(item.title, style = Vf.type.headline.copy(fontSize = 24.sp, lineHeight = 30.sp), color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (item.body.isNotBlank() && item.body != item.title) {
                    Text(item.body, style = Vf.type.body, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xs))
                }
                // At most three chips: project, area, priority (estimate lives in the countdown column).
                Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs)) {
                    item.projectId?.let { pid -> VfChip(projects.firstOrNull { it.id == pid }?.title ?: "project", icon = VfIcons.Target, tone = Tone.ACCENT) }
                    item.area?.let { VfChip(it, tone = Tone.INFO) }
                    if (item.priority > 0) VfChip("P${item.priority}", tone = Tone.WARNING, icon = VfIcons.Flag)
                }
                Row(Modifier.padding(top = VfSpace.xl), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    if (!item.isPending) {
                        VfButton("Mark done", { onIntent(GoalsIntent.SetTaskDone(item.id, true)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check)
                    }
                    VfButton("Open plan", { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, icon = VfIcons.Plan)
                }
            }
            Spacer(Modifier.width(VfSpace.xxl))
            Column(horizontalAlignment = Alignment.End) {
                val due = item.dueAt
                if (due != null && nowMs != null) {
                    val overdue = HumanFormat.isOverdue(due, nowMs)
                    Text(if (overdue) "OVERDUE BY" else "DUE IN", style = Vf.type.overline, color = if (overdue) c.danger else c.textFaint)
                    Text(
                        countdown(kotlin.math.abs(due - nowMs)),
                        style = Vf.type.time.copy(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.04).em),
                        color = if (overdue) c.danger else c.text,
                    )
                    Text("at " + HumanFormat.due(due, nowMs), style = Vf.type.caption, color = c.textMuted)
                } else {
                    item.estimateMin?.let {
                        Text("ESTIMATE", style = Vf.type.overline, color = c.textFaint)
                        Text("${it}m", style = Vf.type.time.copy(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Medium), color = c.text)
                    }
                }
                Spacer(Modifier.height(VfSpace.l))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text("TODAY", style = Vf.type.overline, color = c.textFaint)
                        Text("$done/$total done", style = Vf.type.time, color = c.textMuted)
                    }
                    Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
                    com.vaultflow.shared.ui.kit.ProgressRing(
                        if (total == 0) 0f else done.toFloat() / total,
                        size = VfSize.ring,
                        stroke = 3.dp,
                        label = if (total == 0) "0%" else "${done * 100 / total}%",
                        description = "$done of $total done today",
                    )
                }
            }
        }
    }
}

/** Mono countdown text: `2h 05m`, `45m`, `3d 4h`. */
internal fun countdown(ms: Long): String {
    val totalMin = ms / 60_000L
    val d = totalMin / (24 * 60)
    val h = (totalMin / 60) % 24
    val m = totalMin % 60
    return when {
        d > 0 -> "${d}d ${h}h"
        h > 0 -> "${h}h ${m.toString().padStart(2, '0')}m"
        else -> "${m}m"
    }
}
/** Compact list of today's blocks with the current one highlighted. */
@Composable
private fun TodayCard(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    VfCard(padding = VfSpace.l) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Today", style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
            VfButton("Open plan", { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.ChevronRight)
        }
        if (plan.blocks.isEmpty() && plan.fixedEvents.isEmpty()) {
            Text("No plan yet. Open Plan to build today from your tasks.", style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.s))
            return@VfCard
        }
        Spacer(Modifier.height(VfSpace.s))
        val rows = (plan.blocks.map { Triple(it.startAt, it.endAt, it) } + plan.fixedEvents.map { Triple(it.startAt, it.endAt, it) })
            .sortedBy { it.first }
            .filter { nowMs == null || it.second > nowMs }
            .take(7)
        for ((start, end, any) in rows) {
            val isNow = nowMs != null && nowMs in start until end
            val (title, tn, sub) = when (any) {
                is PlanBlockUiModel -> Triple(any.title.ifEmpty { "(untitled)" }, blockTone(any), blockStatusLabel(any))
                is FixedEventUiModel -> Triple(any.title, Tone.NEUTRAL, "fixed")
                else -> Triple("", Tone.NEUTRAL, null)
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = VfSpace.xs)
                    .clip(VfRadius.m).background(if (isNow) c.accentSoft else c.surface)
                    .padding(horizontal = VfSpace.s, vertical = VfSpace.xs + VfSpace.xxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(IstFormatter.formatTime(start), style = Vf.type.time, color = if (isNow) c.accent else c.textMuted, modifier = Modifier.width(VfSpace.huge - VfSpace.xs))
                Box(Modifier.width(VfSize.accentBar).height(VfSpace.xxl).clip(VfRadius.pill).background(c.tone(tn).fg))
                Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
                Column(Modifier.weight(1f)) {
                    Text(title, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${IstFormatter.formatTime(start)}–${IstFormatter.formatTime(end)}" + (sub?.let { " · $it" } ?: ""),
                        style = Vf.type.caption,
                        color = c.textFaint,
                    )
                }
                if (isNow) VfChip("Now", tone = Tone.ACCENT)
            }
        }
        if (plan.notToday.isNotEmpty()) {
            Row(Modifier.padding(top = VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
                Icon(VfIcons.Inbox, null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconXs))
                Spacer(Modifier.width(VfSpace.xs + VfSpace.xxs))
                Text("${plan.notToday.size} not today", style = Vf.type.caption, color = c.textFaint)
            }
        }
    }
}

internal fun blockTone(b: PlanBlockUiModel): Tone = when {
    b.status == "done" || b.status == "skipped" -> Tone.NEUTRAL
    b.overdue -> Tone.DANGER
    b.kind == "habit" -> Tone.SUCCESS
    b.status == "started" -> Tone.AI
    else -> Tone.ACCENT
}

internal fun blockStatusLabel(b: PlanBlockUiModel): String? = when (b.status) {
    "started" -> "in progress"
    "done" -> "done"
    "skipped" -> "skipped"
    else -> if (b.kind == "habit") "habit" else null
}

/** Up-next rows on Now (hero not counted); the rest is reachable from Inbox. */
