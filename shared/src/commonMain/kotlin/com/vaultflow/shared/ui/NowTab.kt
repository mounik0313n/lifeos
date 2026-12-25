package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.widthIn
import com.vaultflow.shared.ui.kit.glassBorder
import com.vaultflow.shared.ui.kit.readableWidth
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
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr

/** Max "Up next" rows on Now; the rest stays one tap away in Inbox. */
internal const val NOW_NEXT_MAX = 5

/**
 * Now (minimal, Desk + phone): hero "next action", a compact Today strip, up to [NOW_NEXT_MAX] next items,
 * and the Morning briefing as a collapsed card. One column; secondary detail sits behind disclosure.
 */
@Composable
internal fun NowTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val open = state.nowItems.filter { it.status != "done" }
    // GUIDE (docs/plans/guide-agentic.md): when the guide has a primary action it replaces the old hero card.
    val guideOn = state.guide.primary != null
    val hero = if (guideOn) null else open.firstOrNull()
    // nowItems is already ranked and capped by the runtime; nowMoreCount is what stayed in Inbox.
    val rest = open.filter { it.id != hero?.id }
    val shown = rest.take(NOW_NEXT_MAX)
    val more = state.nowMoreCount + (rest.size - shown.size)
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        state.goals.message?.let { msg ->
            item(key = "msg") {
                com.vaultflow.shared.ui.kit.Banner(msg, tone = Tone.DANGER) {
                    VfButton(tr(S.C_OK), { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
        if (guideOn) {
            item(key = "guide") { com.vaultflow.shared.guide.GuideSection(state.guide, onIntent) }
        }
        if (hero != null) {
            item(key = "hero") { HeroCard(hero, state.goals.projects, state.nowItems.count { it.status == "done" }, state.nowItems.size, onIntent) }
        }
        item(key = "today") { TodayStrip(state.plan, onIntent) }
        if (shown.isNotEmpty()) {
            item(key = "up-next") { SectionHeader(tr(S.NOW_UP_NEXT), count = rest.size) }
            items(shown, key = { it.id }) { item ->
                Box(Modifier.animateItem(fadeInSpec = VfMotion.base(), placementSpec = VfMotion.listPlacement, fadeOutSpec = VfMotion.fast())) {
                    TaskItemCard(item, state.goals.projects, onIntent)
                }
            }
        }
        if (more > 0) {
            item(key = "more") {
                VfButton(tr(S.NOW_MORE_IN_INBOX, more), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.INBOX)) }, kind = ButtonKind.GHOST, icon = VfIcons.Inbox, compact = true)
            }
        }
        if (hero == null && rest.isEmpty()) {
            item(key = "empty") { EmptyState(EmptyArt.CHECK, tr(S.NOW_EMPTY_TITLE), tr(S.NOW_EMPTY_BODY)) }
        }
        state.morningPack?.let { pack -> item(key = "pack") { MorningPackCard(pack, onIntent, collapsible = true) } } // Slice 9b
    }
}

/** Compact Today strip: the next few blocks as glass pills (time + title); "Plan" opens the timeline. */
@Composable
private fun TodayStrip(plan: PlanUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    val rows = (plan.blocks.map { Triple(it.startAt, it.endAt, it) } + plan.fixedEvents.map { Triple(it.startAt, it.endAt, it) })
        .sortedBy { it.first }
        .filter { nowMs == null || it.second > nowMs }
        .take(6)
    Column(Modifier.fillMaxWidth().padding(top = VfSpace.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.NOW_TODAY), style = Vf.type.overline, color = c.textMuted)
            Spacer(Modifier.width(VfSpace.s))
            Text(if (rows.isEmpty()) tr(S.SUB_PLAN_NONE) else tr(S.NOW_AHEAD, rows.size), style = Vf.type.caption, color = c.textFaint)
            Spacer(Modifier.weight(1f))
            VfButton(tr(S.NAV_PLAN), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.ChevronRight)
        }
        if (rows.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = VfSpace.xs),
                horizontalArrangement = Arrangement.spacedBy(VfSpace.s),
            ) {
                for ((start, end, any) in rows) {
                    val isNow = nowMs != null && nowMs in start until end
                    val (title, tn) = when (any) {
                        is PlanBlockUiModel -> any.title.ifEmpty { "(untitled)" } to blockTone(any)
                        is FixedEventUiModel -> any.title to Tone.NEUTRAL
                        else -> "" to Tone.NEUTRAL
                    }
                    val shape = VfRadius.l
                    Row(
                        Modifier.widthIn(max = 220.dp).clip(shape)
                            .background(if (isNow) c.accentSoft else c.surface)
                            .then(if (isNow) Modifier.gradientBorder(shape) else Modifier.glassBorder(shape))
                            .padding(horizontal = VfSpace.m, vertical = VfSpace.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(VfSize.accentBar).height(VfSpace.xl).clip(VfRadius.pill).background(c.tone(tn).fg))
                        Spacer(Modifier.width(VfSpace.s))
                        Column {
                            Text(if (isNow) tr(S.NOW_STRIP_NOW) + " · " + IstFormatter.formatTime(end) else IstFormatter.formatTime(start), style = Vf.type.time, color = if (isNow) c.accent else c.textMuted)
                            Text(title, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
@Composable
private fun HeroCard(item: ItemUiModel, projects: List<ProjectUiModel>, done: Int, total: Int, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val shape = VfRadius.xl
    // Signature card: gradient hairline, faint violet wash from the top-left, glass fill.
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(c.raised)
            .background(Brush.linearGradient(listOf(c.gradA.copy(alpha = if (c.isDark) 0.16f else 0.07f), Color.Transparent, c.gradB.copy(alpha = if (c.isDark) 0.07f else 0.04f))))
            .gradientBorder(shape),
    ) {
        val compact = Vf.compact
        Row(Modifier.fillMaxWidth().padding(if (compact) VfSpace.l else VfSpace.xxl), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(tr(S.NOW_NEXT_ACTION), style = Vf.type.overline.copy(brush = Vf.gradientH), color = c.accent)
                Spacer(Modifier.height(VfSpace.m))
                Text(item.title, style = Vf.type.headline.copy(fontSize = if (compact) 22.sp else 24.sp, lineHeight = if (compact) 28.sp else 30.sp), color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (item.body.isNotBlank() && item.body != item.title) {
                    Text(item.body, style = Vf.type.body, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xs))
                }
                // At most two chips: project (or area), priority.
                Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs)) {
                    val project = item.projectId?.let { pid -> projects.firstOrNull { it.id == pid }?.title }
                    if (project != null) VfChip(project, icon = VfIcons.Target, tone = Tone.ACCENT) else item.area?.let { VfChip(it, tone = Tone.INFO) }
                    HumanFormat.priority(item.priority)?.let { VfChip(it, tone = Tone.WARNING, icon = VfIcons.Flag) }
                }
                if (compact) HeroStats(item, done, total, compact = true)
                // One primary action per screen.
                if (!item.isPending) {
                    VfButton(
                        tr(S.NOW_MARK_DONE),
                        { onIntent(GoalsIntent.SetTaskDone(item.id, true)) },
                        kind = ButtonKind.PRIMARY,
                        icon = VfIcons.Check,
                        touch = compact,
                        modifier = Modifier.padding(top = if (compact) VfSpace.l else VfSpace.xl).then(if (compact) Modifier.fillMaxWidth() else Modifier),
                    )
                }
            }
            if (!compact) {
                Spacer(Modifier.width(VfSpace.xxl))
                HeroStats(item, done, total, compact = false)
            }
        }
    }
}

/** Countdown + day ring. Desk: right column; phone: one row under the title. */
@Composable
private fun HeroStats(item: ItemUiModel, done: Int, total: Int, compact: Boolean) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    val big = Vf.type.time.copy(fontSize = if (compact) 28.sp else 34.sp, lineHeight = if (compact) 34.sp else 40.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.04).em)
    val countdownCol: @Composable () -> Unit = {
        Column(horizontalAlignment = if (compact) Alignment.Start else Alignment.End) {
                val due = item.dueAt
                if (due != null && nowMs != null) {
                    val overdue = HumanFormat.isOverdue(due, nowMs)
                    Text(if (overdue) tr(S.NOW_OVERDUE_BY) else tr(S.NOW_DUE_IN), style = Vf.type.overline, color = if (overdue) c.danger else c.textFaint)
                    Text(countdown(kotlin.math.abs(due - nowMs)), style = big, color = if (overdue) c.danger else c.text)
                    Text(HumanFormat.friendly(due, nowMs, LocalUiLang.current), style = Vf.type.caption, color = c.textMuted)
                } else {
                    item.estimateMin?.let {
                        Text(tr(S.NOW_ESTIMATE), style = Vf.type.overline, color = c.textFaint)
                        Text("${it}m", style = big, color = c.text)
                    }
                }
        }
    }
    val ringRow: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(tr(S.NOW_TODAY), style = Vf.type.overline, color = c.textFaint)
                        Text(tr(S.NOW_DONE_COUNT, done, total), style = Vf.type.time, color = c.textMuted)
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
    if (compact) {
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.l), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { countdownCol() }
            ringRow()
        }
    } else {
        Column(horizontalAlignment = Alignment.End) {
            countdownCol()
            Spacer(Modifier.height(VfSpace.l))
            ringRow()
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
