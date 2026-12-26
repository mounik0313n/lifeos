package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.engines.DayAlignment
import com.vaultflow.shared.engines.LaneKind
import com.vaultflow.shared.engines.MatchSource
import com.vaultflow.shared.engines.MatchStatus
import com.vaultflow.shared.engines.NowKind
import com.vaultflow.shared.engines.NowStatus
import com.vaultflow.shared.engines.WorkAlignmentService
import com.vaultflow.shared.engines.WorkAsk
import com.vaultflow.shared.engines.WorkSession
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.ProgressRing
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Phone: More → Work (read-only laptop summary that arrives by sync; labels sync back). */
const val WORK_SYNC_PHONE_ID = "phone-work"

/** "2h 07m" / "38m" / "40s". */
fun workHm(seconds: Int): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m"
    else -> "${seconds / 3600}h ${((seconds % 3600) / 60).toString().padStart(2, '0')}m"
}

/** The live status line ("In sync with X", "Drifting: 14 min in brave during X", …). */
@Composable
fun nowLine(n: NowStatus): String = when (n.kind) {
    NowKind.IN_SYNC -> tr(S.WK_NOW_SYNC, n.blockTitle.orEmpty())
    NowKind.DRIFTING -> tr(S.WK_NOW_DRIFT, n.minutes, n.app.orEmpty(), "'${n.blockTitle.orEmpty()}'")
    NowKind.OTHER_TASK -> tr(S.WK_NOW_OTHER, n.otherTitle ?: tr(S.WK_OTHER_WORK), "'${n.blockTitle.orEmpty()}'")
    NowKind.NO_BLOCK -> tr(S.WK_NOW_FREE, n.app.orEmpty())
    NowKind.IDLE -> tr(S.WK_NOW_IDLE)
}

/** Phone destination: loads [service] every 60 s (read models only; labels are events). */
fun workSyncDestination(id: String, group: String?, service: () -> WorkAlignmentService?): ExtraDestination = ExtraDestination(
    nav = NavItem(id, "Work", VfIcons.Activity, group = group),
    title = "Work",
    subtitle = "Laptop time next to today's plan",
) { WorkSyncHost(service) }

@Composable
fun WorkSyncHost(service: () -> WorkAlignmentService?) {
    var model by remember { mutableStateOf<DayAlignment?>(null) }
    var version by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val saved = tr(S.WK_SAVED)
    LaunchedEffect(version) {
        while (true) {
            val s = service()
            if (s != null) model = withContext(Dispatchers.Default) { runCatching { s.today() }.getOrNull() } ?: model
            delay(if (model == null) 2_000L else 60_000L)
        }
    }
    WorkSyncScreen(
        a = model,
        nowMs = service()?.now() ?: 0L,
        emptyBody = tr(S.WK_EMPTY_PHONE),
        message = message,
        onLabel = { session, itemId, notWork ->
            val s = service() ?: return@WorkSyncScreen
            scope.launch {
                withContext(Dispatchers.Default) { runCatching { s.label(session, itemId, notWork) } }
                message = saved
                version++
            }
        },
    )
}

/**
 * The Work screen (shared by Desk and phone): bento (in-sync ring · focus · off plan · now), plan-vs-laptop
 * timeline (plan blocks above, laptop activity below), "where time went" per task, and the activity list where a tap
 * answers "This was for: [task] / Not work". Window titles are hidden by default; private titles never exist here.
 */
@Composable
fun WorkSyncScreen(
    a: DayAlignment?,
    nowMs: Long,
    onLabel: (WorkSession, String?, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    emptyBody: String? = null,
    message: String? = null,
    /** Extra line(s) in the Now card (Desk: sensor state). */
    nowDetail: (@Composable () -> Unit)? = null,
    top: LazyListScope.() -> Unit = {},
    bottom: LazyListScope.() -> Unit = {},
    /** Selftest: open this session's label chooser. */
    initialOpenKey: String? = null,
    maxSessions: Int = 40,
) {
    val c = Vf.colors
    var openKey by remember { mutableStateOf(initialOpenKey) }
    var showTitles by remember { mutableStateOf(false) }
    LazyColumn(
        modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        item(key = "wk-bento") { Bento(a, nowDetail) }
        top()
        if (message != null) item(key = "wk-msg") { Text(message, style = Vf.type.caption, color = c.textMuted) }
        a?.ask?.let { ask -> item(key = "wk-ask:" + ask.session.key) { AskCard(ask, onLabel) } }
        if (a == null || a.activeSeconds == 0) {
            item(key = "wk-empty") {
                VfCard { EmptyState(EmptyArt.CALENDAR, tr(S.WK_EMPTY_T), emptyBody ?: tr(S.WK_EMPTY_B)) }
            }
            if (a != null && a.blocks.isNotEmpty()) item(key = "wk-tl") { TimelineCard(a, nowMs) }
        } else {
            item(key = "wk-tl") { TimelineCard(a, nowMs) }
            item(key = "wk-where") { WhereCard(a) }
            val sessions = a.sessions.take(maxSessions)
            item(key = "wk-act-h") {
                SectionHeader(tr(S.WK_ACTIVITY), count = a.sessions.size, caption = tr(S.WK_LEARNING, a.labelCount)) {
                    VfChip(if (showTitles) tr(S.WK_HIDE_TITLES) else tr(S.WK_SHOW_TITLES), selected = showTitles, outlined = !showTitles, onClick = { showTitles = !showTitles })
                }
            }
            items(sessions, key = { "wk-s:" + it.key }) { s ->
                SessionRow(
                    s = s,
                    a = a,
                    open = openKey == s.key,
                    showTitle = showTitles,
                    onToggle = { openKey = if (openKey == s.key) null else s.key },
                    onLabel = { itemId, notWork ->
                        onLabel(s, itemId, notWork)
                        openKey = null
                    },
                )
            }
        }
        bottom()
    }
}

/** One-tap cold-start question for the biggest unmatched session (an ordinary `work.label` answer). */
@Composable
private fun AskCard(ask: WorkAsk, onLabel: (WorkSession, String?, Boolean) -> Unit) {
    val c = Vf.colors
    val s = ask.session
    val where = s.app + (s.repo?.let { " · $it" } ?: "")
    VfCard {
        Text(tr(S.WK_ASK_T).uppercase(), style = Vf.type.overline, color = c.textMuted)
        Text(
            tr(S.WK_ASK_Q, workHm(s.seconds), where, ask.taskTitle.take(60)),
            style = Vf.type.title, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = VfSpace.xs),
        )
        Text(
            "${IstFormatter.formatTime(s.startMs)}–${IstFormatter.formatTime(s.endMs)}",
            style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs),
        )
        Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.WK_YES), { onLabel(s, ask.itemId, false) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, touch = Vf.compact)
            VfButton(tr(S.WK_NOT_WORK), { onLabel(s, null, true) }, kind = ButtonKind.GHOST, touch = Vf.compact)
        }
    }
}

@Composable
private fun Bento(a: DayAlignment?, nowDetail: (@Composable () -> Unit)?) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = when {
            maxWidth >= 760.dp -> 4
            maxWidth >= 300.dp -> 2
            else -> 1
        }
        val cards: List<@Composable (Modifier) -> Unit> = listOf(
            { m -> RingCard(a, m, compact = cols < 4) },
            { m -> FocusCard(a, m) },
            { m -> OffPlanCard(a, m) },
            { m -> NowCard(a?.now, m, nowDetail) },
        )
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
            for (row in cards.chunked(cols)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                    for (card in row) card(Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
private fun BentoCard(modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier) { VfCard(Modifier.fillMaxHeight()) { content() } }
}

@Composable
private fun RingCard(a: DayAlignment?, modifier: Modifier, compact: Boolean) {
    val c = Vf.colors
    val pct = a?.alignedPct
    BentoCard(modifier) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            ProgressRing(
                value = pct?.toDouble(),
                goal = 100.0,
                label = tr(S.WK_RING),
                sublabel = null,
                centerText = pct?.let { "$it%" } ?: "–",
                size = if (compact) 104.dp else 120.dp,
                stroke = if (compact) 10.dp else 12.dp,
            )
            Text(tr(S.WK_OF_PLANNED), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
        }
    }
}

@Composable
private fun BigStat(label: String, value: String, caption: String?, fraction: Float?, color: Color) {
    val c = Vf.colors
    Text(label.uppercase(), style = Vf.type.overline, color = c.textMuted)
    Text(value, style = Vf.type.display.copy(fontFeatureSettings = "tnum"), color = c.text, maxLines = 1, modifier = Modifier.padding(top = VfSpace.xs))
    if (caption != null) Text(caption, style = Vf.type.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (fraction != null) {
        Box(Modifier.padding(top = VfSpace.s).fillMaxWidth().height(6.dp).clip(VfRadius.pill).background(c.sunken)) {
            if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).height(6.dp).clip(VfRadius.pill).background(color))
        }
    }
}

@Composable
private fun FocusCard(a: DayAlignment?, modifier: Modifier) {
    BentoCard(modifier) {
        val frac = a?.takeIf { it.activeSeconds > 0 }?.let { it.focusSeconds.toFloat() / it.activeSeconds }
        BigStat(tr(S.WK_FOCUS), a?.let { workHm(it.focusSeconds) } ?: "–", tr(S.WK_FOCUS_CAP), frac ?: 0f, Vf.colors.accent)
    }
}

@Composable
private fun OffPlanCard(a: DayAlignment?, modifier: Modifier) {
    BentoCard(modifier) {
        val apps = a?.topOffPlanApps.orEmpty()
        val caption = if (apps.isEmpty()) tr(S.WK_OFF_NONE) else apps.joinToString(" · ") { "${it.app} ${workHm(it.seconds)}" }
        val frac = a?.takeIf { it.activeSeconds > 0 }?.let { it.offPlanSeconds.toFloat() / it.activeSeconds }
        BigStat(tr(S.WK_OFF_PLAN), a?.let { workHm(it.offPlanSeconds) } ?: "–", caption, frac ?: 0f, Vf.colors.warning)
    }
}

@Composable
private fun NowCard(n: NowStatus?, modifier: Modifier, nowDetail: (@Composable () -> Unit)?) {
    val c = Vf.colors
    BentoCard(modifier) {
        Text(tr(S.WK_NOW).uppercase(), style = Vf.type.overline, color = c.textMuted)
        val dot = when (n?.kind) {
            NowKind.IN_SYNC -> c.accent
            NowKind.DRIFTING -> c.warning
            NowKind.OTHER_TASK -> c.textMuted
            else -> c.borderStrong
        }
        Row(Modifier.padding(top = VfSpace.s), verticalAlignment = Alignment.Top) {
            Box(Modifier.padding(top = 6.dp).size(10.dp).clip(VfRadius.pill).background(dot))
            Spacer(Modifier.width(VfSpace.s))
            Text(n?.let { nowLine(it) } ?: tr(S.WK_NOW_IDLE), style = Vf.type.title, color = c.text, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        if (n?.kind == NowKind.IN_SYNC && n.minutes > 0) {
            Text(tr(S.WK_SINCE, n.minutes), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
        }
        if (nowDetail != null) Column(Modifier.padding(top = VfSpace.s)) { nowDetail() }
    }
}

private fun laneColor(kind: LaneKind, c: com.vaultflow.shared.ui.theme.VfColors): Color = when (kind) {
    LaneKind.ON_PLAN -> c.accent
    LaneKind.OTHER_WORK -> c.textFaint
    LaneKind.OFF_PLAN -> c.warning
}

/** Two lanes on one hour scale: plan blocks (top) and laptop activity (bottom); a thin line marks now. */
@Composable
private fun TimelineCard(a: DayAlignment, nowMs: Long) {
    val c = Vf.colors
    val hour = 3_600_000L
    val ist = 19_800_000L // grid on whole IST hours (UTC+05:30)
    val firstStart = (a.blocks.map { it.startMs } + a.segments.map { it.startMs }).minOrNull() ?: return
    val lastEnd = (a.blocks.map { it.endMs } + a.segments.map { it.endMs }).maxOrNull() ?: return
    val start = ((firstStart + ist) / hour) * hour - ist
    val endRaw = maxOf(lastEnd, minOf(nowMs, lastEnd + hour))
    val end = ((endRaw + ist + hour - 1) / hour) * hour - ist
    val total = (end - start).coerceAtLeast(1L).toFloat()
    val laneLabelW = 64.dp
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(S.WK_TIMELINE).uppercase(), style = Vf.type.overline, color = c.textMuted, modifier = Modifier.weight(1f))
            Legend(c.accent, tr(S.WK_LEG_ON))
            Spacer(Modifier.width(VfSpace.m))
            Legend(c.textFaint, tr(S.WK_LEG_OTHER))
            Spacer(Modifier.width(VfSpace.m))
            Legend(c.warning, tr(S.WK_OFF_PLAN))
        }
        if (a.blocks.isEmpty()) Text(tr(S.WK_NO_PLAN), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.m)) {
            Column(Modifier.width(laneLabelW)) {
                Box(Modifier.height(34.dp), contentAlignment = Alignment.CenterStart) { Text(tr(S.WK_LANE_PLAN), style = Vf.type.label, color = c.textMuted) }
                Spacer(Modifier.height(VfSpace.s))
                Box(Modifier.height(26.dp), contentAlignment = Alignment.CenterStart) { Text(tr(S.WK_LANE_ACTUAL), style = Vf.type.label, color = c.textMuted) }
            }
            BoxWithConstraints(Modifier.weight(1f).height(34.dp + VfSpace.s + 26.dp + 22.dp)) {
                val w = maxWidth
                fun x(ms: Long): Dp = w * ((ms - start) / total)
                // Lane tracks.
                Box(Modifier.fillMaxWidth().height(34.dp).clip(VfRadius.s).background(c.sunken))
                Box(Modifier.offset(y = 34.dp + VfSpace.s).fillMaxWidth().height(26.dp).clip(VfRadius.s).background(c.sunken))
                // Hour grid.
                var h = start
                while (h <= end) {
                    Box(Modifier.offset(x = x(h)).width(VfSize.hairline).height(34.dp + VfSpace.s + 26.dp).background(c.border))
                    if (h < end) Text(IstFormatter.formatTime(h), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.offset(x = x(h) + VfSpace.xxs, y = 34.dp + VfSpace.s + 26.dp + VfSpace.xxs))
                    h += if (total > 10 * hour) 2 * hour else hour
                }
                // Plan blocks.
                for (b in a.blocks) {
                    val bw = (x(b.endMs) - x(b.startMs)).coerceAtLeast(4.dp)
                    val fill = if (b.activeSeconds > 0 && b.alignedSeconds * 2 >= b.activeSeconds) c.accentSoft else c.raised
                    Box(
                        Modifier.offset(x = x(b.startMs)).width(bw).height(34.dp).clip(VfRadius.s).background(fill)
                            .border(VfSize.hairline, if (b.done) c.accent else c.borderStrong, VfRadius.s)
                            .semantics { contentDescription = "${b.title} ${IstFormatter.formatTime(b.startMs)}" },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (bw > 56.dp) Text(b.title, style = Vf.type.caption, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = VfSpace.s))
                    }
                }
                // Laptop activity.
                for (s in a.segments) {
                    val sw = (x(s.endMs) - x(s.startMs)).coerceAtLeast(3.dp)
                    Box(
                        Modifier.offset(x = x(s.startMs), y = 34.dp + VfSpace.s + 3.dp).width(sw).height(20.dp).clip(VfRadius.xs)
                            .background(laneColor(s.kind, c)),
                    )
                }
                if (nowMs in start..end) {
                    Box(Modifier.offset(x = x(nowMs)).width(2.dp).height(34.dp + VfSpace.s + 26.dp).background(c.text.copy(alpha = 0.55f)))
                }
            }
        }
    }
}

@Composable
private fun Legend(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(VfRadius.pill).background(color))
        Spacer(Modifier.width(VfSpace.xs))
        Text(label, style = Vf.type.caption, color = Vf.colors.textMuted, maxLines = 1)
    }
}

@Composable
private fun WhereCard(a: DayAlignment) {
    val c = Vf.colors
    val rows = a.perTask.take(6)
    val max = (rows.map { maxOf(it.seconds, it.plannedSeconds) } + a.offPlanSeconds).maxOrNull()?.coerceAtLeast(1) ?: 1
    VfCard {
        Text(tr(S.WK_WHERE).uppercase(), style = Vf.type.overline, color = c.textMuted)
        Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (t in rows) TimeBar(t.title, t.seconds, t.plannedSeconds, max, c.accent)
            if (a.offPlanSeconds > 0) TimeBar(tr(S.WK_OFF_PLAN), a.offPlanSeconds, 0, max, c.warning)
        }
    }
}

@Composable
private fun TimeBar(title: String, seconds: Int, planned: Int, max: Int, color: Color) {
    val c = Vf.colors
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(workHm(seconds), style = Vf.type.bodyStrong.copy(fontFeatureSettings = "tnum"), color = c.text)
            if (planned > 0) Text("  " + tr(S.WK_PLANNED, workHm(planned)), style = Vf.type.caption, color = c.textMuted, maxLines = 1)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = VfSpace.xs).height(8.dp)) {
            val w = maxWidth
            Box(Modifier.fillMaxWidth().height(8.dp).clip(VfRadius.pill).background(c.sunken))
            if (planned > 0) Box(Modifier.width(w * (planned.toFloat() / max)).height(8.dp).clip(VfRadius.pill).border(VfSize.hairline, c.borderStrong, VfRadius.pill))
            if (seconds > 0) Box(Modifier.width((w * (seconds.toFloat() / max)).coerceAtLeast(4.dp)).height(8.dp).clip(VfRadius.pill).background(color))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionRow(
    s: WorkSession,
    a: DayAlignment,
    open: Boolean,
    showTitle: Boolean,
    onToggle: () -> Unit,
    onLabel: (String?, Boolean) -> Unit,
) {
    val c = Vf.colors
    val dot = when (s.match.status) {
        MatchStatus.MATCHED, MatchStatus.PROJECT -> c.accent
        MatchStatus.NOT_WORK -> c.warning
        MatchStatus.UNRELATED -> c.borderStrong
    }
    val what = when (s.match.status) {
        MatchStatus.MATCHED, MatchStatus.PROJECT -> s.matchedTitle ?: tr(S.WK_OTHER_WORK)
        MatchStatus.NOT_WORK -> tr(S.WK_NOT_WORK)
        MatchStatus.UNRELATED -> tr(S.WK_UNMATCHED)
    }
    VfCard(padding = VfSpace.m) {
        Row(Modifier.fillMaxWidth().clip(VfRadius.s).clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(VfRadius.pill).background(dot))
            Spacer(Modifier.width(VfSpace.m))
            Column(Modifier.weight(1f)) {
                Text(
                    s.app + (s.repo?.let { " · $it" } ?: "") + "  →  " + what,
                    style = Vf.type.bodyStrong, color = if (s.match.status == MatchStatus.UNRELATED) c.textMuted else c.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = when {
                    s.isPrivate -> tr(S.WK_PRIVATE)
                    showTitle -> s.title?.take(90)
                    else -> null
                }
                Text(
                    "${IstFormatter.formatTime(s.startMs)}–${IstFormatter.formatTime(s.endMs)} · ${workHm(s.seconds)}" + (sub?.let { " · $it" } ?: ""),
                    style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (s.match.source == MatchSource.LABEL) VfChip(tr(S.WK_ANSWERED), tone = Tone.ACCENT)
            Spacer(Modifier.width(VfSpace.s))
            Icon(if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, contentDescription = null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconXs))
        }
        if (open) {
            VfDivider(Modifier.padding(vertical = VfSpace.s))
            Text(tr(S.WK_WAS_FOR), style = Vf.type.label, color = c.textMuted)
            FlowRow(Modifier.padding(top = VfSpace.xs), horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (t in a.tasks) {
                    VfChip(t.title.take(40), selected = s.match.itemId == t.id, outlined = s.match.itemId != t.id, tone = Tone.NEUTRAL, onClick = { onLabel(t.id, false) })
                }
                VfChip(tr(S.WK_NOT_WORK), selected = s.match.status == MatchStatus.NOT_WORK, outlined = true, tone = Tone.WARNING, onClick = { onLabel(null, true) })
                if (s.labeled) VfChip(tr(S.WK_CLEAR), outlined = true, onClick = { onLabel(null, false) })
            }
        }
    }
}
