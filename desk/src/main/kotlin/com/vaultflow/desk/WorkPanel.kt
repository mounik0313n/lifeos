package com.vaultflow.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.engines.PlannedVsActual
import com.vaultflow.shared.engines.WorkSpan
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.tone
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

internal const val DESK_WORK_ID = "desk-work"

/** Sidebar entry for the Desk-only Work screen. */
internal fun workDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(DESK_WORK_ID, "Work", VfIcons.Activity, group = "Desk"),
    title = "Work",
    subtitle = "Where your laptop time went today, next to your plan",
    content = content,
)

private fun mins(seconds: Int): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

/** Desk-only Work tab: live state from [DeskController]. */
@Composable
internal fun WorkPanel(controller: DeskController) {
    val s by controller.state.collectAsState()
    LaunchedEffect(Unit) { controller.refreshWork() }
    WorkScreen(s, System.currentTimeMillis(), controller::muteKey, controller::unmuteKey, controller::reloadSettings)
}

/** Stateless Work screen: stats, day bars, planned vs actual, nudges, settings. */
@Composable
internal fun WorkScreen(s: DeskWorkState, nowMs: Long, onMute: (String) -> Unit, onUnmute: (String) -> Unit, onReload: () -> Unit) {
    val c = Vf.colors
    val view = s.timeline
    LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        item(key = "stats") {
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                Stat("Focused", view?.activeSeconds?.let(::mins) ?: "–", Tone.ACCENT, Modifier.weight(1f))
                Stat("Distracted", view?.distractionSeconds?.let(::mins) ?: "–", Tone.WARNING, Modifier.weight(1f))
                Stat("Suggestions", "${s.nudgesToday}/${s.settings?.settings?.maxNudgesPerDay ?: 3}", Tone.NEUTRAL, Modifier.weight(1f))
                VfCard(Modifier.weight(1.4f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(VfSize.dot).clip(VfRadius.pill).background(if (s.ready && s.sensorOk) c.success else c.warning))
                        Spacer(Modifier.width(VfSpace.s))
                        Text(
                            if (!s.ready) "Starting…" else if (s.sensorOk) "Tracking" else "Paused (retrying)",
                            style = Vf.type.bodyStrong,
                            color = c.text,
                        )
                    }
                    Text(
                        s.lastSampleAtMs?.let { "Last check ${IstFormatter.formatTime(it)}" } ?: "Not checked yet",
                        style = Vf.type.caption,
                        color = c.textMuted,
                        modifier = Modifier.padding(top = VfSpace.xs),
                    )
                    Text("Now: ${blockSummary(s.currentBlock, nowMs)}", style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        s.lastNudge?.let { n ->
            item(key = "nudge") {
                Banner(
                    "${n.distractionSeconds / 60} min on ${n.nudgeKey} during \"${n.block?.title ?: ""}\"",
                    tone = Tone.WARNING,
                    title = "Off plan",
                ) { n.nudgeKey?.let { k -> VfButton("Stop suggesting $k", { onMute(k) }, kind = ButtonKind.GHOST, compact = true) } }
            }
        }
        val spans = view?.spans.orEmpty()
        item(key = "bars-h") { SectionHeader("Timeline", count = spans.size, caption = "Every 5 minutes; private window titles are hidden") }
        if (spans.isEmpty()) {
            item(key = "bars-empty") { EmptyState(EmptyArt.CALENDAR, "No activity yet today", "Saathi notes what you work on every 5 minutes while it is open.") }
        } else {
            item(key = "bars") { DayBars(spans, nowMs) }
            items(spans, key = { "s:${it.startMs}:${it.app}:${it.repo}" }) { SpanRow(it, spans) }
        }
        val pva = view?.plannedVsActual.orEmpty()
        item(key = "pva-h") { SectionHeader("Planned vs actual", count = pva.size) }
        if (pva.isEmpty()) {
            item(key = "pva-empty") { Text("Nothing planned today. Open Plan to make one.", style = Vf.type.bodySmall, color = c.textMuted) }
        }
        items(pva, key = { "p:" + it.blockId }) { PlannedRow(it) }
        item(key = "settings") {
            VfCard {
                s.settings?.errors?.forEach { Text("Warning: $it", style = Vf.type.caption, color = c.danger) }
                if (s.mutedKeys.isNotEmpty()) {
                    Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                        Text("Muted", style = Vf.type.label, color = c.textMuted)
                        for (k in s.mutedKeys.sorted()) VfChip("$k · allow again", onClick = { onUnmute(k) }, outlined = true)
                    }
                }
                com.vaultflow.shared.ui.kit.DetailsDisclosure(label = "Settings file", hideLabel = "Hide settings file") {
                    Text(s.settingsPath.ifEmpty { "–" }, style = Vf.type.mono, color = c.textMuted)
                    Text("Hotkey ${s.settings?.settings?.hotkey ?: "default"} ${if (s.hotkeyRegistered) "on" else "off"}", style = Vf.type.caption, color = c.textFaint)
                    Row { VfButton("Reload settings", onReload, icon = VfIcons.Refresh, kind = ButtonKind.GHOST, compact = true) }
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, tone: Tone, modifier: Modifier) {
    val c = Vf.colors
    VfCard(modifier) {
        Text(label.uppercase(), style = Vf.type.overline, color = c.textMuted)
        Text(value, style = Vf.type.display.copy(fontFeatureSettings = "tnum"), color = c.text, modifier = Modifier.padding(top = VfSpace.xs))
        Box(Modifier.padding(top = VfSpace.s).width(VfSpace.xxl).height(VfSize.accentBar).clip(VfRadius.pill).background(c.tone(tone).fg))
    }
}

@Composable
private fun spanColor(w: WorkSpan, all: List<WorkSpan>): Color {
    val c = Vf.colors
    if (w.distractionSeconds > w.seconds / 2) return c.warning
    val apps = all.map { it.repo ?: it.app }.distinct()
    // Lanes are accent shades and greys (SOLID theme); only distraction uses the warning shade (same as the Drift banner).
    val lanes = listOf(c.accent, c.textMuted, c.accentStrong, c.textFaint, c.borderStrong)
    return lanes[apps.indexOf(w.repo ?: w.app).coerceAtLeast(0) % lanes.size]
}

/** Horizontal day bar: every span placed on a [first start, now] track with an hour scale. */
@Composable
private fun DayBars(spans: List<WorkSpan>, nowMs: Long) {
    val c = Vf.colors
    val start = spans.minOf { it.startMs }
    val end = maxOf(spans.maxOf { it.endMs }, minOf(nowMs, spans.maxOf { it.endMs } + 3_600_000L))
    val total = (end - start).coerceAtLeast(1L).toFloat()
    VfCard {
        BoxWithConstraints(Modifier.fillMaxWidth().height(VfSpace.xxxl + VfSpace.l)) {
            val w = maxWidth
            Box(Modifier.fillMaxWidth().height(VfSpace.xxl).clip(VfRadius.s).background(c.sunken))
            for (sp in spans) {
                val x = w * ((sp.startMs - start) / total)
                val bw = w * ((sp.endMs - sp.startMs) / total)
                Box(
                    Modifier.offset(x = x).width(if (bw < VfSpace.xs) VfSpace.xs else bw).height(VfSpace.xxl)
                        .clip(VfRadius.xs).background(spanColor(sp, spans)),
                )
            }
            var h = ((start / 3_600_000L) + 1) * 3_600_000L
            while (h < end) {
                val x = w * ((h - start) / total)
                Box(Modifier.offset(x = x, y = VfSpace.xxl).width(VfSize.hairline).height(VfSpace.xs).background(c.borderStrong))
                Text(IstFormatter.formatTime(h), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.offset(x = x - VfSpace.m, y = VfSpace.xxl + VfSpace.xs))
                h += 3_600_000L
            }
        }
    }
}

@Composable
private fun SpanRow(w: WorkSpan, all: List<WorkSpan>) {
    val c = Vf.colors
    val maxSec = all.maxOf { it.seconds }.coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().padding(horizontal = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Text("${IstFormatter.formatTime(w.startMs)}–${IstFormatter.formatTime(w.endMs)}", style = Vf.type.time, color = c.textMuted, modifier = Modifier.width(VfSpace.huge + VfSpace.huge))
        Box(Modifier.size(VfSpace.s).clip(VfRadius.xs).background(spanColor(w, all)))
        Spacer(Modifier.width(VfSpace.s))
        Column(Modifier.weight(1f)) {
            Text(
                w.app + (w.repo?.let { " · $it" } ?: "") + (w.branch?.let { "@$it" } ?: ""),
                style = Vf.type.bodyStrong,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val labels = w.titleLabels.joinToString(" | ") + if (w.hasPrivateTitles) "  (private title hidden)" else ""
            if (labels.isNotBlank()) Text(labels, style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.width(VfSize.inspector / 2).height(VfSpace.xs + VfSpace.xxs).clip(VfRadius.pill).background(c.sunken)) {
            Box(Modifier.fillMaxWidth(w.seconds.toFloat() / maxSec).height(VfSpace.xs + VfSpace.xxs).clip(VfRadius.pill).background(spanColor(w, all)))
        }
        Text(mins(w.seconds), style = Vf.type.time, color = c.textMuted, maxLines = 1, modifier = Modifier.width(VfSpace.huge + VfSpace.l).padding(start = VfSpace.s))
        if (w.distractionSeconds > 0) VfChip("${mins(w.distractionSeconds)} off-plan", tone = Tone.WARNING)
    }
}

@Composable
private fun PlannedRow(p: PlannedVsActual) {
    val c = Vf.colors
    val total = (p.activeSeconds + p.distractionSeconds).coerceAtLeast(1)
    val verdictTone = when {
        p.verdict.contains("on", ignoreCase = true) && !p.verdict.contains("off", ignoreCase = true) -> Tone.ACCENT
        p.verdict.contains("drift", ignoreCase = true) || p.verdict.contains("off", ignoreCase = true) -> Tone.WARNING
        else -> Tone.NEUTRAL
    }
    VfCard(padding = VfSpace.m) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${IstFormatter.formatTime(p.startMs)}–${IstFormatter.formatTime(p.endMs)}", style = Vf.type.time, color = c.textMuted, modifier = Modifier.width(VfSpace.huge + VfSpace.huge))
            Column(Modifier.weight(1f)) {
                Text(p.plannedTitle, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Actual: ${p.actualTopLabel ?: "–"}", style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            VfChip(p.verdict, tone = verdictTone)
        }
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.s).height(VfSpace.xs + VfSpace.xxs).clip(VfRadius.pill).background(c.sunken)) {
            if (p.activeSeconds > 0) Box(Modifier.weight(p.activeSeconds.toFloat() / total).height(VfSpace.xs + VfSpace.xxs).background(c.accent))
            if (p.distractionSeconds > 0) Box(Modifier.weight(p.distractionSeconds.toFloat() / total).height(VfSpace.xs + VfSpace.xxs).background(c.warning))
        }
        Text("focused ${mins(p.activeSeconds)} · distracted ${mins(p.distractionSeconds)}", style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
    }
}

/** Synthetic Work data for screenshots / the UI self-test. */
internal object SyntheticWork {
    fun state(nowMs: Long): DeskWorkState {
        fun at(h: Int, m: Int) = SyntheticUi.at(h, m)
        val spans = listOf(
            WorkSpan(at(9, 0), at(9, 35), "Code", "lifeos", "main", 2100, listOf("SyncSimulationTest.kt"), 0, false),
            WorkSpan(at(9, 35), at(10, 0), "Chrome", null, null, 1500, listOf("#3fa9c2e1"), 900, true),
            WorkSpan(at(11, 0), at(12, 25), "Code", "lifeos", "sync-tests", 5100, listOf("NoiseXXpsk3VectorTest.kt", "PipeService.kt"), 0, false),
            WorkSpan(at(13, 50), at(14, 10), "Docs", "vaultflow-site", null, 1200, listOf("onboarding.md"), 0, false),
        )
        val pva = listOf(
            PlannedVsActual("b3", "Refactor sync tests", "p1", at(11, 0), at(12, 30), "lifeos@sync-tests (Code)", 5100, 0, "on plan"),
            PlannedVsActual("b2", "Inbox triage", null, at(9, 0), at(9, 30), "lifeos@main (Code)", 900, 900, "drift"),
        )
        return DeskWorkState(
            ready = true,
            timeline = com.vaultflow.shared.engines.WorkTimelineView("2026-12-25", spans, pva, 9900, 900),
            nudgesToday = 1,
            sensorOk = true,
            lastSampleAtMs = nowMs - 20_000,
            hotkeyRegistered = true,
            settingsPath = "%APPDATA%\\VaultFlow\\desk-settings.json",
        )
    }
}
