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

/**
 * Calm Now (Desk + phone; owner 2026-12-26: "one next action, a short day strip, capture; the rest moves to More"):
 * at most one banner, ONE primary card (the guide's action, else the hero task), the day strip (≤ [NOW_STRIP_MAX]
 * pills) and one quiet "More for today · N" row that opens [TodayTab]. What goes where is [NowLayout.of].
 */
@Composable
internal fun NowTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val layout = NowLayout.of(state)
    // Desk: the Today strip (WidgetSnapshot) sits on top and REPLACES the block pills + the hero's "N/M done".
    val summary = LocalTodaySummary.current?.takeIf { !Vf.compact }
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        if (summary != null) item(key = "today-strip") { TodaySummaryStrip(summary, onIntent) }
        when (layout.banner) {
            NowBanner.GOALS_DANGER -> state.goals.message?.let { msg ->
                item(key = "msg") {
                    com.vaultflow.shared.ui.kit.Banner(msg, tone = Tone.DANGER) {
                        VfButton(tr(S.C_OK), { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true)
                    }
                }
            }
            NowBanner.GUIDE_MESSAGE -> item(key = "guide-msg") { com.vaultflow.shared.guide.GuideMessageBanner(state.guide, onIntent) }
            null -> Unit
        }
        when (layout.primary) {
            NowPrimary.GUIDE -> item(key = "guide") { com.vaultflow.shared.guide.GuidePrimaryCard(state.guide, onIntent) }
            NowPrimary.HERO -> layout.hero?.let { hero ->
                item(key = "hero") { HeroCard(hero, state.goals.projects, state.nowItems.count { it.status == "done" }, if (summary != null) 0 else state.nowItems.size, onIntent) }
            }
            NowPrimary.NONE -> item(key = "empty") { EmptyState(EmptyArt.CHECK, tr(S.NOW_EMPTY_TITLE), tr(S.NOW_EMPTY_BODY)) }
        }
        if (summary == null) item(key = "today") { TodayStrip(state.plan, layout.stripMax, onIntent) }
        if (layout.moreCount > 0) {
            item(key = "more-today") {
                VfButton(
                    tr(S.NOW_MORE_FOR_TODAY, layout.moreCount),
                    { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.TODAY)) },
                    kind = ButtonKind.GHOST,
                    icon = VfIcons.ChevronRight,
                    compact = true,
                )
            }
        }
    }
}

/**
 * "More for today" (phone More sheet, Desk More hub, the Now ghost row): everything that left Now: the guide's
 * alternatives / work-life / overload / close-the-day / routine cards, the Up next list + "N more in Inbox", and the
 * Morning briefing.
 */
@Composable
internal fun TodayTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val t = NowLayout.of(state).today
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        item(key = "guide-today") { com.vaultflow.shared.guide.GuideTodaySection(state.guide, onIntent) }
        if (t.upNext.isNotEmpty()) {
            item(key = "up-next") { SectionHeader(tr(S.NOW_UP_NEXT), count = t.upNextTotal) }
            items(t.upNext, key = { it.id }) { item ->
                Box(Modifier.animateItem(fadeInSpec = VfMotion.base(), placementSpec = VfMotion.listPlacement, fadeOutSpec = VfMotion.fast())) {
                    TaskItemCard(item, state.goals.projects, onIntent)
                }
            }
        }
        if (t.moreInInbox > 0) {
            item(key = "more") {
                VfButton(tr(S.NOW_MORE_IN_INBOX, t.moreInInbox), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.INBOX)) }, kind = ButtonKind.GHOST, icon = VfIcons.Inbox, compact = true)
            }
        }
        t.pack?.let { pack -> item(key = "pack") { MorningPackCard(pack, onIntent, collapsible = true) } } // Slice 9b
        if (t.count == 0 && t.workLife == null && t.moreInInbox == 0) {
            item(key = "empty") { EmptyState(EmptyArt.CHECK, tr(S.TODAY_EMPTY_TITLE), tr(S.NOW_EMPTY_BODY)) }
        }
    }
}

/** Compact Today strip: the next [max] blocks as glass pills (time + title); "Plan" opens the timeline. */
@Composable
private fun TodayStrip(plan: PlanUiState, max: Int, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    val rows = todayStripRows(plan, nowMs, max)
    Column(Modifier.fillMaxWidth().padding(top = VfSpace.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.NOW_TODAY), style = Vf.type.overline, color = c.textMuted)
            Spacer(Modifier.width(VfSpace.s))
            Text(if (rows.isEmpty()) tr(S.SUB_PLAN_NONE) else tr(S.NOW_AHEAD, rows.size), style = Vf.type.caption, color = c.textFaint)
            Spacer(Modifier.weight(1f))
            VfButton(tr(S.NAV_PLAN), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.ChevronRight)
        }
        if (rows.isNotEmpty()) {
            // Phone: the next two pills share the width (titles ellipsize; the rest is one tap away in Plan),
            // so large text never pushes one off-screen.
            val compact = Vf.compact
            Row(
                Modifier.fillMaxWidth().then(if (compact) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(top = VfSpace.xs),
                horizontalArrangement = Arrangement.spacedBy(VfSpace.s),
            ) {
                for ((start, end, any) in if (compact) rows.take(NOW_STRIP_PHONE) else rows) {
                    val isNow = nowMs != null && nowMs in start until end
                    val (title, tn) = when (any) {
                        is PlanBlockUiModel -> any.title.ifEmpty { "(untitled)" } to blockTone(any)
                        is FixedEventUiModel -> any.title to Tone.NEUTRAL
                        else -> "" to Tone.NEUTRAL
                    }
                    val shape = VfRadius.l
                    Row(
                        (if (compact) Modifier.weight(1f) else Modifier.widthIn(max = 220.dp)).clip(shape)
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
    // Signature card: flat raised fill, accent hairline.
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(c.raised)
            .gradientBorder(shape),
    ) {
        val compact = Vf.compact
        Column(Modifier.fillMaxWidth().padding(if (compact) VfSpace.l else VfSpace.xxl)) {
            Text(tr(S.NOW_NEXT_ACTION), style = Vf.type.overline, color = c.accent)
            Spacer(Modifier.height(VfSpace.m))
            Text(item.title, style = Vf.type.headline.copy(fontSize = if (compact) 22.sp else 24.sp, lineHeight = if (compact) 28.sp else 30.sp), color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (item.body.isNotBlank() && item.body != item.title) {
                Text(item.body, style = Vf.type.body, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xs))
            }
            // At most two chips: project (or area), priority.
            Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs)) {
                val project = item.projectId?.let { pid -> projects.firstOrNull { it.id == pid }?.title }
                if (project != null) VfChip(project, icon = VfIcons.Target, tone = Tone.ACCENT) else item.area?.let { VfChip(it, tone = Tone.NEUTRAL) }
                HumanFormat.priority(item.priority)?.let { VfChip(it, tone = if (item.priority >= 3) Tone.WARNING else Tone.NEUTRAL, icon = VfIcons.Flag) }
            }
            HeroStats(item, done, total)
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
    }
}

/** One quiet row under the title: due countdown (or estimate) on the left, "2/6 done" on the right. No ring. */
@Composable
private fun HeroStats(item: ItemUiModel, done: Int, total: Int) {
    val c = Vf.colors
    val nowMs = LocalVfNowMs.current
    Row(Modifier.fillMaxWidth().padding(top = VfSpace.m), verticalAlignment = Alignment.CenterVertically) {
        val due = item.dueAt
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            if (due != null && nowMs != null) {
                val overdue = HumanFormat.isOverdue(due, nowMs)
                Text(if (overdue) tr(S.NOW_OVERDUE_BY) else tr(S.NOW_DUE_IN), style = Vf.type.overline, color = if (overdue) c.danger else c.textFaint)
                Spacer(Modifier.width(VfSpace.s))
                Text(countdown(kotlin.math.abs(due - nowMs)), style = Vf.type.time, color = if (overdue) c.danger else c.text)
                Text(" · " + HumanFormat.friendly(due, nowMs, LocalUiLang.current), style = Vf.type.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                item.estimateMin?.let {
                    Text(tr(S.NOW_ESTIMATE), style = Vf.type.overline, color = c.textFaint)
                    Spacer(Modifier.width(VfSpace.s))
                    Text("${it}m", style = Vf.type.time, color = c.text)
                }
            }
        }
        if (total > 0) Text(tr(S.NOW_DONE_COUNT, done, total), style = Vf.type.time, color = c.textMuted)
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
    b.kind == "habit" -> Tone.NEUTRAL
    b.status == "started" -> Tone.AI
    else -> Tone.ACCENT
}

internal fun blockStatusLabel(b: PlanBlockUiModel): String? = when (b.status) {
    "started" -> "in progress"
    "done" -> "done"
    "skipped" -> "skipped"
    else -> if (b.kind == "habit") "habit" else null
}

