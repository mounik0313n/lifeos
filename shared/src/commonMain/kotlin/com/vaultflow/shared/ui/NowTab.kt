package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.BentoAccentButton
import com.vaultflow.shared.ui.kit.BentoBar
import com.vaultflow.shared.ui.kit.BentoCard
import com.vaultflow.shared.ui.kit.BentoEmpty
import com.vaultflow.shared.ui.kit.BentoGap
import com.vaultflow.shared.ui.kit.BentoLink
import com.vaultflow.shared.ui.kit.BentoNumber
import com.vaultflow.shared.ui.kit.BentoPill
import com.vaultflow.shared.ui.kit.BentoRing
import com.vaultflow.shared.ui.kit.BentoRow
import com.vaultflow.shared.ui.kit.BentoTitle
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.TimePill
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.WeekCell
import com.vaultflow.shared.ui.kit.WeekCellState
import com.vaultflow.shared.ui.kit.phoneTouchTarget
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.ui.widget.WidgetSnapshot

/** The Desk Work panel id (WorkSensor focus); the Focus card opens it. */
private const val DESK_WORK_DESTINATION = "desk-work"

/** Widest the bento grows (2560 px windows keep readable cards). */
private val BENTO_MAX = 1960.dp

/**
 * Home "Now" (owner 2026-12-26 declutter: "What should I do now?"): the greeting is the screen title (shell), then
 * the solid Next card, ONE Today card (timeline + today's tasks, "3 of 8 done" bar), Habits and Health (with the
 * energy check-in). Desk adds a small Focus tile under Next. Goals sit in "More for today". Every tap is an existing
 * intent (task done, block done, habit check-in, energy check-in, open a screen). Rows: [NowHome.rows].
 */
@Composable
internal fun NowTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val layout = NowLayout.of(state)
    val summary = LocalTodaySummary.current
    val nowMs = LocalVfNowMs.current
    val compact = Vf.compact
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cols = NowHome.columns(minOf(maxWidth, BENTO_MAX).value)
        val today = NowHome.todayRows(state.plan, state.nowItems, layout.hero?.id, nowMs)
        val present = setOf(HomeCard.NEXT, HomeCard.SCHEDULE, HomeCard.HABITS, HomeCard.HEALTH)
        val focusMin = summary?.focusMin?.takeIf { !compact }
        val rows = NowHome.rows(cols, present)
        LazyColumn(
            Modifier.widthIn(max = BENTO_MAX).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(BentoGap),
            contentPadding = PaddingValues(bottom = VfSpace.huge),
        ) {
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
            for (row in rows) {
                item(key = "row:" + row.joinToString(",") { it.card.name }) {
                    BentoRow(row.map { cell -> cell.span to { m: Modifier -> HomeCardView(cell.card, cell.span, m, state, layout, today, summary, focusMin, nowMs, onIntent) } })
                }
            }
            if (layout.moreCount > 0 || state.goals.goals.any { !it.archived }) {
                item(key = "more-today") {
                    VfButton(
                        if (layout.moreCount > 0) tr(S.NOW_MORE_FOR_TODAY, layout.moreCount) else tr(S.HOME_GOALS),
                        { onIntent(VaultFlowIntent.SelectTab(if (layout.moreCount > 0) VaultFlowTab.TODAY else VaultFlowTab.GOALS)) },
                        kind = ButtonKind.GHOST,
                        icon = VfIcons.ChevronRight,
                        compact = true,
                        touch = compact,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeCardView(
    card: HomeCard,
    span: Int,
    m: Modifier,
    state: VaultFlowUiState,
    layout: NowLayout,
    today: List<HomeTodayRow>,
    summary: WidgetSnapshot?,
    focusMin: Int?,
    nowMs: Long?,
    onIntent: (VaultFlowIntent) -> Unit,
) {
    val open = { tab: VaultFlowTab -> onIntent(VaultFlowIntent.SelectTab(tab)) }
    when (card) {
        // Desk: the small Focus number sits under the Next card, in the hero row.
        HomeCard.NEXT -> if (focusMin != null) {
            Column(m, verticalArrangement = Arrangement.spacedBy(BentoGap)) {
                NextCard(Modifier.fillMaxWidth().weight(1f), state, layout, nowMs, onIntent)
                FocusCard(Modifier.fillMaxWidth(), focusMin)
            }
        } else NextCard(m, state, layout, nowMs, onIntent)
        // One "Plan my day" on screen: the Next card offers it when there is nothing to do.
        HomeCard.SCHEDULE -> TodayCard(m, state.plan, today, nowMs, onIntent, planCta = layout.hero != null || layout.primary == NowPrimary.GUIDE) { open(VaultFlowTab.PLAN) }
        HomeCard.HABITS -> HabitsCard(m, NowHome.habits(state.goals.habits), nowMs, onIntent)
        HomeCard.HEALTH -> HealthCard(m, summary, wide = span >= 2, energy = state.plan.latestEnergy, onIntent = onIntent)
        HomeCard.FOCUS -> FocusCard(m, focusMin ?: 0)
    }
}

/** The one solid accent card: the guide's action, else the top task, else "You're clear". */
@Composable
private fun NextCard(m: Modifier, state: VaultFlowUiState, layout: NowLayout, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    val compact = Vf.compact
    BentoCard(m, accent = true) {
        val guide = state.guide.primary.takeIf { layout.primary == NowPrimary.GUIDE }
        val hero = layout.hero
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.HOME_NEXT), style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = c.onAccent.copy(alpha = 0.72f), modifier = Modifier.weight(1f))
            val due = hero?.dueAt
            if (guide == null && due != null && nowMs != null) {
                val overdue = HumanFormat.isOverdue(due, nowMs)
                Text(
                    if (overdue) tr(S.DAY_OVERDUE) else HumanFormat.friendly(due, nowMs, lang),
                    style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold),
                    color = c.onAccent,
                    maxLines = 1,
                    modifier = Modifier.clip(VfRadius.pill).background(c.onAccent.copy(alpha = if (overdue) 0.22f else 0.1f)).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs),
                )
            }
        }
        Spacer(Modifier.height(VfSpace.s))
        val title = guide?.label ?: hero?.title ?: tr(S.NOW_EMPTY_TITLE)
        Text(
            title,
            style = Vf.type.headline.copy(fontSize = if (compact) 22.sp else 28.sp, lineHeight = if (compact) 28.sp else 34.sp, fontWeight = FontWeight.Bold),
            color = c.onAccent,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = guide?.why?.takeIf { it.isNotBlank() }
            ?: hero?.let { h -> listOfNotNull(h.projectId?.let { pid -> state.goals.projects.firstOrNull { it.id == pid }?.title }, h.estimateMin?.let { "$it min" }).joinToString(" · ").ifBlank { null } }
            ?: if (hero == null && guide == null) tr(S.NOW_EMPTY_BODY) else null
        if (sub != null) Text(sub, style = Vf.type.body, color = c.onAccent.copy(alpha = 0.72f), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xs))
        Spacer(Modifier.weight(1f).heightIn(min = VfSpace.l))
        // Device pass 2026-12-26: wraps instead of clipping ("Snooze 30m" showed as "Snooze" on a 360 dp phone).
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            when {
                guide != null -> guide.buttons.take(if (compact) 2 else 3).forEachIndexed { i, b ->
                    BentoAccentButton(com.vaultflow.shared.guide.guideLabel(b), { onIntent(GuideIntent.Act(guide, b)) }, primary = i == 0, icon = if (i == 0) VfIcons.Check else null)
                }
                hero != null && !hero.isPending -> BentoAccentButton(tr(S.NOW_MARK_DONE), { onIntent(GoalsIntent.SetTaskDone(hero.id, true)) }, icon = VfIcons.Check)
                hero == null -> BentoAccentButton(tr(S.HOME_PLAN_DAY), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) }, icon = VfIcons.Plan)
            }
        }
    }
}

/**
 * ONE Today card (timeline + today's tasks): "3 of 8 done" with a thin bar in the header, then at most 5 rows of
 * time pill · title · check. The current block is lime-tinted (the Next card stays the one solid accent); done rows
 * are dimmed; overdue time in warning only.
 */
@Composable
private fun TodayCard(m: Modifier, plan: PlanUiState, rows: List<HomeTodayRow>, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit, planCta: Boolean, onOpen: () -> Unit) {
    val c = Vf.colors
    val (done, total) = NowHome.progress(plan)
    BentoCard(m) {
        BentoTitle(tr(S.HOME_SCHEDULE), VfIcons.Clock) {
            if (total > 0) Text(tr(S.HOME_DONE_OF, done, total), style = Vf.type.label, color = c.textMuted, maxLines = 1, modifier = Modifier.padding(end = VfSpace.xs))
            BentoLink(tr(S.HOME_SEE_ALL), onOpen)
        }
        if (total > 0) BentoBar(done.toFloat() / total, Modifier.padding(bottom = VfSpace.m))
        if (rows.isEmpty()) {
            BentoEmpty(tr(S.HOME_NO_PLAN), tr(S.HOME_PLAN_DAY).takeIf { planCta }, onOpen)
            return@BentoCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xxs)) {
            for (r in rows) TodayRowView(r, nowMs, onIntent)
        }
    }
}

@Composable
private fun TodayRowView(r: HomeTodayRow, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    // The Next card is the one solid accent on Now: the current row is only tinted, its time pill solid.
    val fg = if (r.done) c.textFaint else c.text
    Row(
        Modifier.fillMaxWidth().heightIn(min = VfSize.rowMin).clip(VfRadius.l)
            .background(if (r.isNow) c.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
            .padding(horizontal = VfSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val start = r.startAt
        val label = when {
            start == null -> tr(S.HOME_ANYTIME)
            r.taskId != null -> HumanFormat.shortWhen(start, nowMs, lang)
            else -> NowHome.time12(start)
        }
        TimePill(label, active = r.isNow, muted = r.done || start == null, warn = r.overdue)
        Spacer(Modifier.width(VfSpace.m))
        Text(
            r.title,
            style = Vf.type.bodyStrong.copy(textDecoration = if (r.done) TextDecoration.LineThrough else null),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(vertical = VfSpace.xs),
        )
        val blockId = r.blockId
        val taskId = r.taskId
        when {
            blockId != null -> VfCheck(r.done, { if (!r.done) onIntent(GoalsIntent.DoneBlock(blockId)) }, "Done: ${r.title}", enabled = !r.done, tone = Tone.ACCENT)
            taskId != null -> VfCheck(false, { onIntent(GoalsIntent.SetTaskDone(taskId, true)) }, "Done: ${r.title}", enabled = !r.pending)
        }
    }
}

@Composable
private fun HabitsCard(m: Modifier, habits: List<HabitUiModel>, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    BentoCard(m) {
        val best = NowHome.bestStreak(habits)
        BentoTitle(tr(S.HOME_HABITS), VfIcons.Target) { if (best > 0) BentoPill(tr(S.HOME_STREAK, best)) }
        if (habits.isEmpty()) {
            BentoEmpty(tr(S.HOME_NO_HABITS), tr(S.HOME_ADD_ONE), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.GOALS)) })
            return@BentoCard
        }
        val todayIdx = nowMs?.let { NowHome.weekdayIndex(it) }
        val letters = VfStrings.weekdaysShort(lang).map { if (lang == UiLang.EN) it.take(1) else it.take(2) }
        // Day letters above the cells (title column on the left on wide cards, above the cells on the phone).
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            DayLetters(letters, todayIdx)
            for (h in habits) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(h.title, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (h.streak > 0) Text("${h.streak}d", style = Vf.type.caption, color = c.textMuted, maxLines = 1)
                    }
                    Row(Modifier.fillMaxWidth().padding(top = VfSpace.xxs), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        for (i in 0 until 7) {
                            val isToday = i == todayIdx
                            val done = NowHome.weekDone(h, i) ?: if (isToday) h.doneToday.takeIf { it || h.scheduledToday } else null
                            val st = when {
                                done == true -> WeekCellState.DONE
                                isToday -> WeekCellState.OPEN
                                done == null -> WeekCellState.OFF
                                todayIdx != null && i > todayIdx -> WeekCellState.FUTURE
                                else -> WeekCellState.OPEN
                            }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                WeekCell(
                                    st,
                                    today = isToday,
                                    description = "${h.title} ${letters[i]}: " + if (st == WeekCellState.DONE) "done" else "not done",
                                    onClick = if (isToday) ({ onIntent(GoalsIntent.SetHabitDoneToday(h.id, !h.doneToday)) }) else null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayLetters(letters: List<String>, todayIdx: Int?) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth()) {
        for (i in 0 until 7) {
            Text(
                letters[i],
                style = Vf.type.caption.copy(fontWeight = if (i == todayIdx) FontWeight.Bold else FontWeight.Normal),
                color = if (i == todayIdx) c.accent else c.textFaint,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun HealthCard(m: Modifier, s: WidgetSnapshot?, wide: Boolean, energy: Int?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val navigate = LocalVfNavigate.current
    val openHealth = { navigate(HEALTH_DESTINATION_ID) }
    BentoCard(m) {
        BentoTitle(tr(S.HOME_HEALTH), VfIcons.Activity) { BentoLink(tr(S.HOME_SEE_ALL), openHealth) }
        val steps = s?.steps
        val hasAny = s != null && (steps != null || (s.water?.glasses ?: 0) > 0 || s.water?.target != null || s.meds != null)
        if (!hasAny) {
            BentoEmpty(tr(S.HOME_NO_HEALTH), tr(S.HOME_OPEN_HEALTH), openHealth)
        } else {
            val goal = s.stepGoal
            val ring: @Composable () -> Unit = {
                BentoRing(
                    if (steps != null && goal != null) steps.toFloat() / goal else 0f,
                    size = if (wide) 104.dp else 92.dp,
                    description = "${tr(S.HOME_STEPS)} ${steps ?: 0}" + (goal?.let { " / $it" } ?: ""),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(steps?.let { com.vaultflow.shared.ui.kit.ChartMath.group(it.toLong()) } ?: "–", style = Vf.type.title.copy(fontWeight = FontWeight.Bold), color = c.text, maxLines = 1)
                        Text(goal?.let { "/ " + com.vaultflow.shared.ui.kit.ChartMath.group(it.toLong()) } ?: tr(S.HOME_STEPS), style = Vf.type.caption, color = c.textMuted, maxLines = 1)
                    }
                }
            }
            val lines: @Composable ColumnScope.() -> Unit = {
                s.water?.let { HealthLine(tr(S.HOME_WATER), it.label, it.target?.let { t -> it.glasses.toFloat() / t }, stacked = !wide) }
                s.meds?.let { HealthLine(tr(S.HOME_MEDS), it.label, if (it.scheduledToday > 0) it.takenToday.toFloat() / it.scheduledToday else null, alert = it.late, stacked = !wide) }
            }
            if (wide) {
                Row(Modifier.clickable(role = Role.Button, onClick = openHealth), verticalAlignment = Alignment.CenterVertically) {
                    ring()
                    Spacer(Modifier.width(VfSpace.xl))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.m), content = lines)
                }
            } else {
                Box(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = openHealth), contentAlignment = Alignment.Center) { ring() }
                Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s), content = lines)
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = VfSpace.m))
        EnergyRow(energy, onIntent)
    }
}

/** The energy check-in folded into the Health card: "Energy" + five small 1–5 targets (tap = LogEnergy). */
@Composable
private fun EnergyRow(latest: Int?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val compact = Vf.compact
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(S.HOME_ENERGY), style = Vf.type.caption, color = c.textMuted, maxLines = 1, modifier = Modifier.weight(1f))
        for (v in 1..5) {
            val on = latest == v
            Box(
                Modifier.phoneTouchTarget().padding(start = VfSpace.xs).size(if (compact) 34.dp else 28.dp).clip(VfRadius.pill)
                    .background(if (on) c.accent else c.border)
                    .clickable(role = Role.Button) { onIntent(VaultFlowIntent.LogEnergy(v)) }
                    .semantics { contentDescription = "Energy $v of 5" },
                contentAlignment = Alignment.Center,
            ) {
                Text("$v", style = Vf.type.caption.copy(fontWeight = FontWeight.SemiBold), color = if (on) c.onAccent else c.text)
            }
        }
    }
}

@Composable
private fun HealthLine(label: String, value: String, fraction: Float?, alert: Boolean = false, stacked: Boolean = false) {
    val c = Vf.colors
    Column {
        if (stacked) {
            // Narrow card: label above the value so neither is cut.
            Text(label, style = Vf.type.caption, color = c.textMuted, maxLines = 1)
            Text(value, style = Vf.type.bodyStrong, color = if (alert) c.danger else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Vf.type.caption, color = c.textMuted, modifier = Modifier.weight(1f), maxLines = 1)
            Text(value, style = Vf.type.bodyStrong, color = if (alert) c.danger else c.text, maxLines = 1)
        }
        if (fraction != null) BentoBar(fraction, Modifier.padding(top = VfSpace.xs))
    }
}

/** Desk: the small Focus tile under the Next card (WorkSensor minutes today); tap = the Work panel. */
@Composable
private fun FocusCard(m: Modifier, minutes: Int) {
    val c = Vf.colors
    val navigate = LocalVfNavigate.current
    BentoCard(m, onClick = { navigate(DESK_WORK_DESTINATION) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(VfIcons.Target, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconS))
            Spacer(Modifier.width(VfSpace.s))
            Text(tr(S.HOME_FOCUS), style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = c.textMuted, maxLines = 1, modifier = Modifier.weight(1f))
            Text(WidgetSnapshot.hm(minutes), style = Vf.type.title.copy(fontWeight = FontWeight.Bold), color = c.text, maxLines = 1)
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
        // Goals left the Now home (they live in Life); one tap from here.
        item(key = "goals") {
            VfButton(tr(S.HOME_GOALS), { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.GOALS)) }, kind = ButtonKind.GHOST, icon = VfIcons.Flag, compact = true)
        }
        if (t.count == 0 && t.workLife == null && t.moreInInbox == 0) {
            item(key = "empty") { EmptyState(EmptyArt.CHECK, tr(S.TODAY_EMPTY_TITLE), tr(S.NOW_EMPTY_BODY)) }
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
