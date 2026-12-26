package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.night.PackEntryKind
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.BarSeries
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.DashCardBox
import com.vaultflow.shared.ui.kit.DashCardTitle
import com.vaultflow.shared.ui.kit.DetailsDisclosure
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.ProgressRing
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.StatTileData
import com.vaultflow.shared.ui.kit.StatTileRow
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Night (redesign, night-day-review 2026-12-26): the day in one glance and tomorrow ready to accept.
 * Hero ring "Yesterday: 62% done" + 4 bento stats (Tasks · Focus · Habits · Sleep), deterministic explanation lines,
 * tomorrow's night draft with Accept / Not now (the existing draft flow), 7-day completion bars, What slipped,
 * Goodnight + the overnight run's steps (clear done / failed), and the memory browser behind a disclosure.
 * Backups and the recovery key moved to Settings → Your data ([BackupsSection]).
 * [pack] stays in the signature for callers; the full briefing lives on Now.
 */
@Composable
fun NightTab(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit, pack: MorningPackUiModel? = null, nowMsArg: Long? = null) {
    val nowMs = nowMsArg ?: com.vaultflow.shared.ui.theme.LocalVfNowMs.current
    val compact = Vf.compact
    Column(Modifier.fillMaxSize()) {
        night.message?.let { msg ->
            Banner(msg, tone = Tone.INFO) { VfButton("OK", { onIntent(NightIntent.DismissMessage) }, kind = ButtonKind.GHOST, compact = true) }
            Spacer(Modifier.size(VfSpace.s))
        }
        night.undo?.let { u ->
            Banner(u.label, tone = Tone.SUCCESS) { VfButton(tr(S.REV_UNDO), { onIntent(NightIntent.Undo(u)) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true) }
            Spacer(Modifier.size(VfSpace.s))
        }
        if (compact) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
                verticalArrangement = Arrangement.spacedBy(VfSpace.m),
            ) {
                ReviewColumn(night, onIntent, nowMs, compact = true)
                OvernightCard(night, onIntent)
                MemorySection(night, onIntent)
            }
        } else {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xl)) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
                    verticalArrangement = Arrangement.spacedBy(VfSpace.l),
                ) {
                    ReviewColumn(night, onIntent, nowMs, compact = false)
                    MemorySection(night, onIntent)
                }
                Column(
                    Modifier.width(VfSize.inspector + 40.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
                    verticalArrangement = Arrangement.spacedBy(VfSpace.l),
                ) {
                    OvernightCard(night, onIntent)
                }
            }
        }
    }
}

@Composable
private fun ReviewColumn(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit, nowMs: Long?, compact: Boolean) {
    val rv = night.review
    val lang = LocalUiLang.current
    if (rv == null) {
        DashCardBox(Modifier.fillMaxWidth()) {
            EmptyState(EmptyArt.MOON, tr(S.REV_EMPTY_TITLE), tr(S.REV_EMPTY_BODY)) {
                VfButton(tr(S.REV_GOODNIGHT), { onIntent(NightIntent.Goodnight(force = false)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Moon, enabled = !night.running)
            }
        }
        night.tomorrow?.let { TomorrowCard(it, nowMs, onIntent) }
        return
    }
    val tiles = reviewTiles(rv, lang)
    if (compact) {
        HeroCard(rv, night.tomorrow, nowMs, lang, Modifier.fillMaxWidth())
        StatTileRow(tiles, minTile = 140.dp)
        night.tomorrow?.let { TomorrowCard(it, nowMs, onIntent) } ?: DraftEmptyCard()
        WeekCard(night.reviewWeek, lang, Modifier.fillMaxWidth())
        SlippedCard(rv, night.tomorrow, Modifier.fillMaxWidth())
    } else {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth > 760.dp
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    HeroCard(rv, night.tomorrow, nowMs, lang, Modifier.weight(1f))
                    Column(Modifier.weight(1f)) { StatTileRow(tiles.take(2), minTile = 120.dp); Spacer(Modifier.size(VfSpace.m)); StatTileRow(tiles.drop(2), minTile = 120.dp) }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    HeroCard(rv, night.tomorrow, nowMs, lang, Modifier.fillMaxWidth())
                    StatTileRow(tiles, minTile = 130.dp)
                }
            }
        }
        night.tomorrow?.let { TomorrowCard(it, nowMs, onIntent) } ?: DraftEmptyCard()
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth > 760.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    WeekCard(night.reviewWeek, lang, Modifier.weight(1f))
                    SlippedCard(rv, night.tomorrow, Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    WeekCard(night.reviewWeek, lang, Modifier.fillMaxWidth())
                    SlippedCard(rv, night.tomorrow, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

internal fun reviewTiles(rv: DayReviewUiModel, lang: UiLang): List<StatTileData> = listOf(
    StatTileData("tasks", VfIcons.Check, if (rv.tasksPlanned > 0) "${rv.tasksDone}/${rv.tasksPlanned}" else "${rv.tasksDone + rv.unplannedDone}", null, S.REV_TASKS.of(lang)),
    StatTileData("focus", VfIcons.Clock, DayReviewText.hm(rv.focusMin), null, S.REV_FOCUS.of(lang)),
    StatTileData("habits", VfIcons.Target, if (rv.habitsDue > 0) "${rv.habitsDone}/${rv.habitsDue}" else "—", null, S.REV_HABITS.of(lang)),
    StatTileData("sleep", VfIcons.Moon, rv.sleepMin?.let { DayReviewText.hm(it) } ?: "—", null, S.REV_SLEEP.of(lang), attention = (rv.sleepMin ?: Int.MAX_VALUE) < DayReviewText.SHORT_SLEEP_MIN),
)

@Composable
private fun HeroCard(rv: DayReviewUiModel, tomorrow: TomorrowDraftUiModel?, nowMs: Long?, lang: UiLang, modifier: Modifier) {
    val c = Vf.colors
    DashCardBox(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Narrow phones (320 dp at font scale 1.3): ring on top, text below; otherwise side by side.
            val stacked = maxWidth < 380.dp
            val ring: @Composable () -> Unit = {
                ProgressRing(
                    value = rv.completionPct?.toDouble() ?: 0.0, goal = 100.0, label = S.REV_DONE_WORD.of(lang), sublabel = null,
                    centerText = rv.completionPct?.let { "$it%" } ?: "—", size = if (stacked) 116.dp else 132.dp, stroke = 13.dp,
                )
            }
            val text: @Composable (Modifier) -> Unit = { m ->
                Column(m) {
                    Text(DayReviewText.dayWord(rv.day, nowMs, lang), style = Vf.type.headline, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (rv.tasksPlanned > 0) VfStrings.get(S.REV_HERO_SUB, lang, rv.tasksDone, rv.tasksPlanned) else S.REV_NO_PLAN.of(lang),
                        style = Vf.type.bodySmall, color = c.textMuted,
                    )
                    if (rv.unplannedDone > 0) Text(VfStrings.get(S.REV_UNPLANNED, lang, rv.unplannedDone), style = Vf.type.caption, color = c.textFaint)
                    Spacer(Modifier.size(VfSpace.m))
                    for (line in DayReviewText.lines(rv, tomorrow, lang, draftIsToday(tomorrow, nowMs, rv.day))) {
                        Row(Modifier.padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.Top) {
                            Box(Modifier.padding(top = 7.dp).size(6.dp).clip(CircleShape).background(c.accent))
                            Spacer(Modifier.width(VfSpace.s))
                            Text(line, style = Vf.type.bodySmall, color = c.text)
                        }
                    }
                }
            }
            if (stacked) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        ring()
                    }
                    Spacer(Modifier.size(VfSpace.m))
                    text(Modifier.fillMaxWidth())
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ring()
                    Spacer(Modifier.width(VfSpace.xl))
                    text(Modifier.weight(1f))
                }
            }
        }
    }
}

/** The planned day is today: the draft is for today, or (no draft) the reviewed day was before today (device pass 2026-12-26: it said "tomorrow" the next morning). */
private fun draftIsToday(d: TomorrowDraftUiModel?, nowMs: Long?, reviewedDay: String? = null): Boolean {
    if (nowMs == null) return false
    val today = com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs).date.toString()
    return if (d != null) d.day == today else reviewedDay != null && reviewedDay < today
}

@Composable
private fun WeekCard(week: List<ReviewDayBar>, lang: UiLang, modifier: Modifier) {
    val c = Vf.colors
    DashCardBox(modifier) {
        DashCardTitle(tr(S.REV_WEEK))
        val vals = week.map { it.pct?.toDouble() }
        val labels = week.map { DayReviewText.weekdayShort(it.day, lang) }
        BarSeries(vals, labels, height = 110.dp, format = { "${it.toInt()}%" }, description = tr(S.REV_WEEK))
        val known = week.mapNotNull { it.pct }
        if (known.isNotEmpty()) {
            Text(VfStrings.get(S.REV_WEEK_AVG, lang, known.sum() / known.size), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.s))
        }
    }
}

@Composable
private fun SlippedCard(rv: DayReviewUiModel, tomorrow: TomorrowDraftUiModel?, modifier: Modifier) {
    val c = Vf.colors
    DashCardBox(modifier) {
        DashCardTitle(tr(S.REV_SLIPPED))
        if (rv.slipped.isEmpty()) {
            // Device pass 2026-12-26: slipped tasks done or removed since the review are hidden, so "every planned task
            // got done" was false next to "0 of 2". Say it honestly when not everything planned was done.
            val allDone = rv.tasksDone >= rv.tasksPlanned
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(VfIcons.Check, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
                Spacer(Modifier.width(VfSpace.s))
                Text(tr(if (allDone) S.REV_NOTHING_SLIPPED else S.REV_SLIPPED_CLEARED), style = Vf.type.bodySmall, color = c.textMuted)
            }
            return@DashCardBox
        }
        val carriedTitles = tomorrow?.blocks?.filter { it.carried }?.map { it.title }?.toSet().orEmpty()
        rv.slipped.take(MAX_SLIPPED).forEachIndexed { i, s ->
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.title, style = Vf.type.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(slipReason(s.reason), style = Vf.type.caption, color = c.textFaint)
                }
                if (s.title in carriedTitles) VfChip(tr(S.REV_CARRIED), tone = Tone.ACCENT)
                val badge = provenanceBadge(s.caps)
                if (badge != "you") {
                    Spacer(Modifier.width(VfSpace.xs))
                    VfChip(badge, tone = Tone.WARNING, outlined = true)
                }
            }
        }
        if (rv.slipped.size > MAX_SLIPPED) {
            Text(tr(S.REV_MORE_BLOCKS, rv.slipped.size - MAX_SLIPPED), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
        }
    }
}

@Composable
private fun slipReason(reason: String): String = when (reason) {
    "skipped" -> tr(S.REV_SLIP_SKIPPED)
    "started" -> tr(S.REV_SLIP_STARTED)
    "overdue" -> tr(S.REV_SLIP_OVERDUE)
    else -> tr(S.REV_SLIP_NOT_STARTED)
}

@Composable
private fun DraftEmptyCard() {
    val c = Vf.colors
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.REV_TOMORROW))
        Text(tr(S.REV_DRAFT_EMPTY), style = Vf.type.bodySmall, color = c.textMuted)
    }
}

@Composable
private fun TomorrowCard(d: TomorrowDraftUiModel, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    val isToday = nowMs != null && d.day == com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs).date.toString()
    DashCardBox(Modifier.fillMaxWidth(), attention = false) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (isToday) tr(S.REV_TODAY_DRAFT) else tr(S.REV_TOMORROW), style = Vf.type.title, color = c.text)
                Text(
                    listOfNotNull(
                        HumanFormat.friendlyDay(d.day, null, lang),
                        "${d.tasks} ${tr(S.REV_TASKS).lowercase()}",
                        d.carriedIn.takeIf { it > 0 }?.let { "$it ${tr(S.REV_CARRIED)}" },
                        d.leftForLater.takeIf { it > 0 }?.let { tr(S.REV_LEFT_FOR_LATER, it) },
                    ).joinToString(" · "),
                    style = Vf.type.caption, color = c.textMuted, maxLines = 2,
                )
            }
            when (d.status) {
                "accepted" -> VfChip(tr(S.REV_ACCEPTED), tone = Tone.ACCENT, icon = VfIcons.Check)
                "rejected" -> VfChip(tr(S.REV_SLIP_SKIPPED))
                else -> Unit
            }
        }
        Spacer(Modifier.size(VfSpace.m))
        for (b in d.blocks.take(MAX_DRAFT_BLOCKS)) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Text(IstFormatter.formatTime(b.startAtMs), style = Vf.type.mono, color = c.textMuted, modifier = Modifier.widthIn(min = 52.dp))
                Spacer(Modifier.width(VfSpace.s))
                Box(Modifier.size(width = 3.dp, height = 18.dp).clip(CircleShape).background(if (b.kind == "habit") c.borderStrong else c.accent))
                Spacer(Modifier.width(VfSpace.s))
                Text(b.title, style = Vf.type.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(DayReviewText.hm(((b.endAtMs - b.startAtMs) / 60_000L).toInt()), style = Vf.type.caption, color = c.textFaint)
                if (b.carried) {
                    Spacer(Modifier.width(VfSpace.s))
                    VfChip(tr(S.REV_CARRIED), tone = Tone.ACCENT, outlined = true)
                }
            }
        }
        if (d.blocks.size > MAX_DRAFT_BLOCKS) Text(tr(S.REV_MORE_BLOCKS, d.blocks.size - MAX_DRAFT_BLOCKS), style = Vf.type.caption, color = c.textFaint)
        when (d.status) {
            "draft" -> Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton(tr(S.REV_ACCEPT), { onIntent(BrainToolsIntent.AcceptDraft(d.draftId)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, touch = true)
                VfButton(tr(S.REV_NOT_NOW), { onIntent(BrainToolsIntent.RejectDraft(d.draftId)) }, kind = ButtonKind.GHOST, touch = true)
            }
            "accepted" -> Row(Modifier.padding(top = VfSpace.m)) {
                VfButton(tr(S.REV_UNDO), { onIntent(BrainToolsIntent.UndoAcceptDraft(d.draftId)) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
            }
            else -> Text(tr(S.REV_REJECTED), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.s))
        }
    }
}

@Composable
private fun OvernightCard(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    DashCardBox(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(VfIcons.Moon, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
            Spacer(Modifier.width(VfSpace.s))
            Text(tr(S.REV_OVERNIGHT), style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
        }
        Text(
            if (night.available) tr(S.REV_OVERNIGHT_BODY) else tr(S.REV_PHONE_BODY),
            style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs),
        )
        Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(
                if (night.running) tr(S.REV_RUNNING) else tr(S.REV_GOODNIGHT), { onIntent(NightIntent.Goodnight(force = false)) },
                kind = ButtonKind.PRIMARY, icon = VfIcons.Moon, enabled = !night.running, touch = true,
            )
            if (night.available || night.review != null) {
                VfButton(
                    tr(S.REV_RUN_AGAIN), { onIntent(NightIntent.Goodnight(force = true)) }, icon = VfIcons.Refresh,
                    enabled = !night.running && (night.lastRun != null || night.review != null), touch = true,
                )
            }
        }
        if (!night.available) return@DashCardBox
        val run = night.lastRun
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        if (run == null) {
            Text(tr(S.REV_NOT_RUN), style = Vf.type.bodySmall, color = c.textMuted)
            return@DashCardBox
        }
        val done = run.steps.count { it.status == JobStatus.DONE }
        val failed = run.steps.count { it.status == JobStatus.FAILED || it.status == JobStatus.SKIPPED }
        val (icon, tone, text) = when {
            failed > 0 -> Triple(VfIcons.Warning, Tone.DANGER, tr(S.REV_RUN_FAILED))
            done == run.steps.size -> Triple(VfIcons.Check, Tone.ACCENT, tr(S.REV_RUN_OK, run.steps.size))
            else -> Triple(VfIcons.Check, Tone.ACCENT, tr(S.REV_RUN_PARTIAL, done, run.steps.size))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val fg = if (tone == Tone.DANGER) c.danger else c.accent
            Box(Modifier.size(28.dp).clip(CircleShape).background(if (tone == Tone.DANGER) c.dangerSoft else c.accentSoft), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = fg, modifier = Modifier.size(VfSize.iconS))
            }
            Spacer(Modifier.width(VfSpace.s))
            Column(Modifier.weight(1f)) {
                Text(text, style = Vf.type.bodyStrong, color = c.text)
                Text(HumanFormat.friendlyDay(run.day, null, LocalUiLang.current) + run.finishedAt?.let { " · " + IstFormatter.formatTime(it) }.orEmpty(), style = Vf.type.caption, color = c.textFaint)
            }
        }
        val showSteps: @Composable () -> Unit = {
            Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (s in run.steps) StepRow(s)
            }
        }
        if (Vf.compact) {
            DetailsDisclosure(label = tr(S.REV_STEPS), hideLabel = tr(S.REV_HIDE_STEPS), initiallyOpen = failed > 0) { showSteps() }
        } else {
            showSteps()
        }
    }
}

@Composable
private fun StepRow(s: com.vaultflow.shared.night.NightStepView) {
    val c = Vf.colors
    val (icon, fg, bg) = when (s.status) {
        JobStatus.DONE -> Triple(VfIcons.Check, c.accent, c.accentSoft)
        JobStatus.FAILED, JobStatus.SKIPPED -> Triple(VfIcons.Close, c.danger, c.dangerSoft)
        JobStatus.RUNNING -> Triple(VfIcons.Refresh, c.text, c.sunken)
        else -> Triple(VfIcons.Dot, c.textFaint, c.sunken)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(20.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(12.dp))
        }
        Spacer(Modifier.width(VfSpace.s))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.label, style = Vf.type.bodySmall, color = c.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(statusLabel(s.status), style = Vf.type.caption, color = if (s.status == JobStatus.FAILED) c.danger else c.textFaint, maxLines = 1)
            }
            if (s.status == JobStatus.FAILED && !s.error.isNullOrBlank()) {
                Text(s.error.take(140), style = Vf.type.caption, color = c.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MemorySection(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    var showArchived by remember { mutableStateOf(false) }
    val c = Vf.colors
    SectionHeader(tr(S.REV_MEMORY), caption = tr(S.REV_MEMORY_CAP))
    DetailsDisclosure(label = tr(S.REV_MEMORY), hideLabel = tr(S.REV_MEMORY)) {
        VfButton(tr(if (showArchived) S.GH_HIDE_ARCHIVED else S.GH_SHOW_ARCHIVED), { showArchived = !showArchived }, kind = ButtonKind.GHOST, compact = true)
        val facts = night.facts.filter { showArchived || !it.archived }
        VfCard {
            Text(tr(S.REV_MEM_FACTS), style = Vf.type.overline, color = c.textMuted)
            if (facts.isEmpty()) Text(tr(S.REV_MEM_NONE), style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
            facts.forEachIndexed { i, f ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                MemoryRow(
                    title = "${f.subject} \u00B7 ${f.predicate} \u00B7 ${f.obj}",
                    chips = {
                        if (f.status != "active") VfChip(if (f.status == "candidate") tr(S.REV_MEM_CANDIDATE) else f.status.replaceFirstChar { it.uppercase() })
                        if (f.superseded) VfChip(tr(S.REV_MEM_REPLACED), tone = Tone.WARNING)
                        if (f.archived) VfChip(tr(S.REV_MEM_ARCHIVED))
                        ProvenanceChip(f.caps)
                    },
                    archived = f.archived,
                    onArchive = { onIntent(NightIntent.SetFactArchived(f.id, !f.archived)) },
                )
            }
        }
        Spacer(Modifier.size(VfSpace.m))
        val episodes = night.episodes.filter { showArchived || !it.archived }
        VfCard {
            Text(tr(S.REV_MEM_DAYS), style = Vf.type.overline, color = c.textMuted)
            if (episodes.isEmpty()) Text(tr(S.REV_MEM_NONE), style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
            episodes.take(60).forEachIndexed { i, e ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                MemoryRow(
                    title = e.summary,
                    chips = {
                        VfChip(HumanFormat.friendlyDay(e.day, null), icon = VfIcons.Plan)
                        if (e.sensitivity != "normal") VfChip(e.sensitivity.replaceFirstChar { it.uppercase() }, tone = Tone.WARNING, icon = VfIcons.Shield)
                        if (e.archived) VfChip(tr(S.REV_MEM_ARCHIVED))
                        ProvenanceChip(e.caps)
                    },
                    archived = e.archived,
                    onArchive = { onIntent(NightIntent.SetEpisodeArchived(e.id, !e.archived)) },
                )
            }
        }
    }
}

/**
 * Settings → Your data → Backups (moved from Night, night-day-review): back up now, test a restore, the backup list,
 * and the recovery key ONLY behind Reveal (the key file path is no longer shown).
 */
@Composable
internal fun BackupsSection(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    SectionHeader(tr(S.BK_TITLE), caption = tr(S.BK_CAPTION))
    VfCard {
        if (!night.backupAvailable) {
            Text(tr(S.BK_NA), style = Vf.type.bodySmall, color = c.textMuted)
            return@VfCard
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.BK_NOW), { onIntent(NightIntent.BackupNow) }, icon = VfIcons.Database, compact = true)
            VfButton(tr(S.BK_TEST), { onIntent(NightIntent.RunRestoreDrill(null)) }, kind = ButtonKind.GHOST, icon = VfIcons.Shield, enabled = night.backups.isNotEmpty(), compact = true)
        }
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        if (night.backups.isEmpty()) Text(tr(S.BK_NONE), style = Vf.type.bodySmall, color = c.textMuted)
        for (b in night.backups.take(6)) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${HumanFormat.friendlyDay(b.day, null)} \u00B7 ${IstFormatter.formatTime(b.createdAt)}", style = Vf.type.bodySmall, color = c.text)
                    Text(if (b.size >= 1024L * 1024L) "${b.size / (1024L * 1024L)} MB" else "${(b.size / 1024L).coerceAtLeast(1L)} KB", style = Vf.type.caption, color = c.textFaint)
                }
                val ok = b.drillStatus in setOf("pass", "PASS", "ok", "OK")
                VfChip(
                    when {
                        b.drillStatus == null -> tr(S.BK_NOT_TESTED)
                        ok -> tr(S.BK_TESTED)
                        else -> tr(S.BK_FAILED)
                    },
                    tone = when {
                        b.drillStatus == null -> Tone.NEUTRAL
                        ok -> Tone.ACCENT
                        else -> Tone.WARNING
                    },
                )
                VfIconButton(VfIcons.Play, tr(S.BK_TEST), { onIntent(NightIntent.RunRestoreDrill(b.id)) }, size = VfSize.controlS)
            }
        }
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        Text(tr(S.BK_KEY), style = Vf.type.overline, color = c.textMuted)
        Text(tr(S.BK_KEY_HINT), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs))
        if (night.revealedIdentity == null) {
            VfButton(tr(S.BK_REVEAL), { onIntent(NightIntent.RevealRecoveryKey) }, kind = ButtonKind.GHOST, icon = VfIcons.Unlock, compact = true)
        } else {
            Box(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs).clip(com.vaultflow.shared.ui.theme.VfRadius.m).background(c.sunken).padding(VfSpace.s)) {
                Text(night.revealedIdentity, style = Vf.type.mono, color = c.text)
            }
            VfButton(tr(S.BK_HIDE), { onIntent(NightIntent.HideRecoveryKey) }, kind = ButtonKind.GHOST, icon = VfIcons.Lock, compact = true)
        }
    }
}

@Composable
private fun MemoryRow(title: String, chips: @Composable () -> Unit, archived: Boolean, onArchive: () -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.body, color = if (archived) c.textMuted else c.text)
            Row(Modifier.padding(top = VfSpace.xs), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) { chips() }
        }
        VfIconButton(VfIcons.Archive, tr(if (archived) S.REV_MEM_RESTORE else S.REV_MEM_ARCHIVE), onArchive, size = VfSize.controlS)
    }
}

@Composable
private fun ProvenanceChip(caps: List<String>) {
    val badge = provenanceBadge(caps)
    VfChip(badge, tone = if (badge == "you") Tone.SUCCESS else Tone.WARNING, outlined = true, icon = if (badge == "you") VfIcons.Check else VfIcons.Shield)
}

@Composable
private fun statusLabel(status: String): String = when (status) {
    JobStatus.DONE -> tr(S.REV_STEP_DONE)
    JobStatus.UNAVAILABLE -> tr(S.REV_STEP_UNAVAILABLE)
    JobStatus.NOT_IMPLEMENTED -> tr(S.REV_STEP_LATER)
    JobStatus.FAILED, JobStatus.SKIPPED -> tr(S.REV_STEP_FAILED)
    JobStatus.RUNNING -> tr(S.REV_STEP_RUNNING)
    else -> tr(S.REV_STEP_WAITING)
}

private const val MAX_SLIPPED = 6
private const val MAX_DRAFT_BLOCKS = 8

/** Deterministic review copy (night-day-review): the explanation lines and small formatters. Pure. */
object DayReviewText {
    const val SHORT_SLEEP_MIN = 6 * 60

    /** "2h 7m" / "45m" / "0m". */
    fun hm(min: Int): String = when {
        min <= 0 -> "0m"
        min < 60 -> "${min}m"
        min % 60 == 0 -> "${min / 60}h"
        else -> "${min / 60}h ${min % 60}m"
    }

    fun dayWord(day: String, nowMs: Long?, lang: UiLang): String {
        if (nowMs == null) return HumanFormat.friendlyDay(day, null, lang)
        val today = com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs).date
        val d = runCatching { kotlinx.datetime.LocalDate.parse(day) }.getOrNull() ?: return day
        return when (today.toEpochDays() - d.toEpochDays()) {
            0L -> S.REV_TODAY.of(lang)
            1L -> S.REV_YESTERDAY.of(lang)
            else -> HumanFormat.friendlyDay(day, null, lang)
        }
    }

    fun weekdayShort(day: String, lang: UiLang): String {
        val d = runCatching { kotlinx.datetime.LocalDate.parse(day) }.getOrNull() ?: return ""
        return VfStrings.weekdaysShort(lang)[d.dayOfWeek.ordinal].take(if (lang == UiLang.EN) 1 else 3)
    }

    /** "You finished 5 of 8; planning 6 tomorrow, 2 carried over." + left-for-later / short-sleep / alignment lines. */
    fun lines(rv: DayReviewUiModel, tomorrow: TomorrowDraftUiModel?, lang: UiLang, draftIsToday: Boolean = false): List<String> {
        val out = mutableListOf<String>()
        val planning = tomorrow?.tasks ?: rv.capacityNext
        out += when {
            rv.tasksPlanned == 0 -> VfStrings.get(S.REV_LINE_NO_PLAN, lang, rv.tasksDone + rv.unplannedDone)
            planning != null -> VfStrings.get(if (draftIsToday) S.REV_LINE_FINISHED_TODAY else S.REV_LINE_FINISHED, lang, rv.tasksDone, rv.tasksPlanned, planning, rv.carried)
            else -> VfStrings.get(S.REV_LINE_FINISHED_NOCAP, lang, rv.tasksDone, rv.tasksPlanned, rv.carried)
        }
        if (rv.tasksPlanned == 0 && planning != null) out += VfStrings.get(S.REV_LINE_CAP, lang, planning)
        tomorrow?.leftForLater?.takeIf { it > 0 }?.let { out += VfStrings.get(S.REV_LINE_LEFT, lang, it) }
        if ((rv.sleepMin ?: Int.MAX_VALUE) < SHORT_SLEEP_MIN) out += S.REV_LINE_SHORT_SLEEP.of(lang)
        rv.alignmentPct?.let { out += VfStrings.get(S.REV_LINE_ALIGN, lang, it) }
        return out
    }
}

internal fun sectionTitle(kind: String): String = when (kind) {
    PackEntryKind.TOP_TASKS -> "Top tasks"
    PackEntryKind.PLAN_PREVIEW -> "Draft plan (open Plan to use it)"
    PackEntryKind.PLAN_TODAY -> "Today's plan"
    PackEntryKind.HABITS_DUE -> "Habits due"
    PackEntryKind.REMINDERS_TODAY -> "Reminders today"
    PackEntryKind.YESTERDAY_STATS -> "Yesterday"
    PackEntryKind.YESTERDAY_REVIEW -> "Yesterday's review"
    PackEntryKind.YESTERDAY_EPISODES -> "Yesterday in short"
    PackEntryKind.WARNINGS -> "Warnings"
    PackEntryKind.MEETINGS_TODAY -> "Meetings today"
    PackEntryKind.HEALTH -> "Health"
    PackEntryKind.SCREEN_TIME -> "Screen time"
    else -> kind
}
