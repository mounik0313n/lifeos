package com.vaultflow.shared.sleep

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.datetime.LocalDate

/** What the sleep card can ask for. The health screen maps these to its own actions. */
sealed interface SleepCardAction {
    data class Fix(val day: LocalDate, val bedMs: Long, val wakeMs: Long) : SleepCardAction
    data class Remove(val day: LocalDate) : SleepCardAction
    data object AllowUsageAccess : SleepCardAction
}

/** "7h 12m" (Latin digits in every language, like the rest of the app). */
fun sleepHm(min: Int): String = "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m"

/** "23:40" in IST. */
fun sleepClock(ms: Long): String {
    val m = SleepEstimator.istMinuteOfDay(ms)
    return "${(m / 60).toString().padStart(2, '0')}:${(m % 60).toString().padStart(2, '0')}"
}

/**
 * Sleep card (Health screen, phone + Desk): last night "7h 12m · 23:40 → 06:52", 7 bars against the goal,
 * average / goal nights / bedtime spread, and "Fix times". Calm empty states explain where nights come from.
 */
@Composable
fun SleepCard(summary: SleepSummary?, onAction: (SleepCardAction) -> Unit, modifier: Modifier = Modifier) {
    val c = Vf.colors
    var editing by remember(summary?.lastNight?.id, summary?.lastNight?.wakeMs) { mutableStateOf(false) }
    VfCard(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).clip(VfRadius.s).background(c.accentSoft), contentAlignment = Alignment.Center) {
                Icon(VfIcons.Moon, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
            }
            Text(tr(S.SLP_TITLE), style = Vf.type.title, color = c.text, modifier = Modifier.padding(start = VfSpace.s).weight(1f))
            if (summary != null && !summary.needsUsageAccess && !editing && (summary.lastNight != null || !summary.tracksHere)) {
                VfButton(if (summary.lastNight != null) tr(S.SLP_FIX) else tr(S.SLP_ADD_LAST), { editing = true }, kind = ButtonKind.GHOST, icon = VfIcons.Edit, compact = true)
            }
        }
        if (summary == null) return@VfCard
        val last = summary.lastNight
        when {
            editing -> SleepEditor(summary, onSave = { d, b, w -> onAction(SleepCardAction.Fix(d, b, w)); editing = false },
                onRemove = last?.let { n -> { onAction(SleepCardAction.Remove(n.day)); editing = false } }, onCancel = { editing = false })
            summary.needsUsageAccess && summary.nightsTracked == 0 -> Empty(tr(S.SLP_ALLOW_TITLE), tr(S.SLP_ALLOW_BODY)) {
                VfButton(tr(S.SLP_ALLOW), { onAction(SleepCardAction.AllowUsageAccess) }, kind = ButtonKind.PRIMARY, compact = true)
            }
            summary.nightsTracked == 0 && last == null ->
                if (summary.tracksHere) Empty(tr(S.SLP_EMPTY_PHONE_TITLE), tr(S.SLP_EMPTY_PHONE_BODY)) else Empty(tr(S.SLP_EMPTY_DESK_TITLE), tr(S.SLP_EMPTY_DESK_BODY))
            else -> Filled(summary, onFix = { editing = true })
        }
        if (!editing && summary.needsUsageAccess && summary.nightsTracked > 0) {
            Row(Modifier.padding(top = VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(S.SLP_ALLOW_TITLE), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.weight(1f))
                VfButton(tr(S.SLP_ALLOW), { onAction(SleepCardAction.AllowUsageAccess) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

@Composable
private fun Empty(title: String, body: String, action: (@Composable () -> Unit)? = null) {
    Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(title, style = Vf.type.bodyStrong, color = Vf.colors.text)
        Text(body, style = Vf.type.bodySmall, color = Vf.colors.textMuted)
        if (action != null) Box(Modifier.padding(top = VfSpace.s)) { action() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Filled(s: SleepSummary, onFix: () -> Unit) {
    val c = Vf.colors
    val last = s.lastNight
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = VfSpace.m)) {
        val wide = maxWidth >= 560.dp
        val headline: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xxs)) {
                Text(tr(S.SLP_LAST_NIGHT).uppercase(), style = Vf.type.overline, color = c.textMuted)
                if (last != null) {
                    Text(sleepHm(last.asleepMin), style = Vf.type.display, color = c.text,
                        modifier = Modifier.semantics { contentDescription = "${sleepHm(last.asleepMin)}, ${sleepClock(last.bedMs)} to ${sleepClock(last.wakeMs)}" })
                    Text("${sleepClock(last.bedMs)} → ${sleepClock(last.wakeMs)}", style = Vf.type.subtitle, color = c.text)
                    val wakes = when (last.interruptions) {
                        0 -> tr(S.SLP_NO_WAKEUPS)
                        1 -> tr(S.SLP_WAKEUP_ONE)
                        else -> tr(S.SLP_WAKEUPS, last.interruptions)
                    }
                    Text(wakes, style = Vf.type.bodySmall, color = c.textMuted)
                } else {
                    Text("—", style = Vf.type.display, color = c.textFaint)
                }
            }
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xl), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.widthIn(min = 160.dp)) { headline() }
                Box(Modifier.weight(1f)) { SleepBars(s, Modifier.widthIn(max = 640.dp).fillMaxWidth()) }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                headline()
                SleepBars(s, Modifier.fillMaxWidth())
            }
        }
    }
    FlowRow(Modifier.fillMaxWidth().padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        s.avgMin?.let { Stat(tr(S.SLP_AVG, sleepHm(it))) }
        Stat(tr(if (s.goal.fromUser) S.SLP_GOAL else S.SLP_GOAL_SUGGESTED, goalText(s.goal.minutes), s.nightsMet, s.bars.size), accent = s.nightsMet > 0)
        s.bedtimeSpreadMin?.let { Stat(tr(S.SLP_SPREAD, it)) }
    }
    if (last != null) {
        val src = when (last.source) {
            SleepSource.SCREEN -> tr(S.SLP_SRC_SCREEN)
            SleepSource.HEALTH_CONNECT -> tr(S.SLP_SRC_HC)
            SleepSource.MANUAL -> tr(S.SLP_SRC_MANUAL)
        }
        val conf = if (last.source == SleepSource.SCREEN && last.confidence == SleepConfidence.LOW) " · " + tr(S.SLP_CONF_LOW) else ""
        Text(src + conf, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.s))
        // A screen-based night we are not sure about: the fix is one tap away, right under the evidence.
        if (last.source == SleepSource.SCREEN && last.confidence != SleepConfidence.HIGH) {
            VfButton(tr(S.SLP_LOOKS_WRONG), onFix, kind = ButtonKind.GHOST, icon = VfIcons.Edit, compact = true)
        }
    }
}

private fun goalText(min: Int): String = if (min % 60 == 0) "${min / 60}h" else sleepHm(min)

@Composable
private fun Stat(text: String, accent: Boolean = false) {
    val c = Vf.colors
    Box(Modifier.clip(VfRadius.pill).background(if (accent) c.accentSoft else c.sunken).padding(horizontal = VfSpace.m, vertical = VfSpace.xs)) {
        Text(text, style = Vf.type.label, color = if (accent) c.text else c.textMuted, maxLines = 1)
    }
}

/** Seven nights (oldest left), bar = minutes asleep, dashed line = goal. Met = accent, short = soft accent. */
@Composable
private fun SleepBars(s: SleepSummary, modifier: Modifier) {
    val c = Vf.colors
    val days = VfStrings.weekdaysShort(LocalUiLang.current)
    val maxMin = maxOf(s.goal.minutes + 60, s.bars.maxOfOrNull { it.asleepMin ?: 0 } ?: 0, 9 * 60).toFloat()
    val desc = s.bars.joinToString(", ") { b -> "${days[b.day.dayOfWeek.ordinal]} ${b.asleepMin?.let(::sleepHm) ?: "—"}" }
    Column(modifier.semantics { contentDescription = desc }) {
        Canvas(Modifier.fillMaxWidth().height(104.dp)) {
            val n = s.bars.size.coerceAtLeast(1)
            val slot = size.width / n
            val barW = (slot * 0.56f).coerceAtMost(28.dp.toPx())
            val goalY = size.height * (1f - s.goal.minutes / maxMin)
            for ((i, b) in s.bars.withIndex()) {
                val x = slot * i + (slot - barW) / 2
                val m = b.asleepMin
                if (m == null) {
                    drawRoundRect(c.sunken, Offset(x, size.height - 4.dp.toPx()), Size(barW, 4.dp.toPx()), CornerRadius(2.dp.toPx()))
                } else {
                    val h = (size.height * (m / maxMin)).coerceAtLeast(6.dp.toPx())
                    drawRoundRect(if (b.metGoal) c.accent else c.accent.copy(alpha = 0.32f), Offset(x, size.height - h), Size(barW, h), CornerRadius(6.dp.toPx()))
                }
            }
            drawLine(c.textMuted.copy(alpha = 0.6f), Offset(0f, goalY), Offset(size.width, goalY), strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
        }
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.xs)) {
            for (b in s.bars) {
                Text(days[b.day.dayOfWeek.ordinal], style = if (b.today) Vf.type.label.copy(fontWeight = FontWeight.Bold) else Vf.type.caption,
                    color = if (b.today) c.text else c.textFaint, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1)
            }
        }
    }
}

/** "Fix times": bedtime / wake steppers (10 min), Save, Cancel and "Not sleep". */
@Composable
private fun SleepEditor(s: SleepSummary, onSave: (LocalDate, Long, Long) -> Unit, onRemove: (() -> Unit)?, onCancel: () -> Unit) {
    val c = Vf.colors
    val last = s.lastNight
    val day = last?.day ?: s.bars.last().day
    val dayStart = SleepEstimator.istDayStartMs(day.toEpochDays())
    var bed by remember(last?.id) { mutableStateOf(last?.bedMs ?: (dayStart - 60 * SleepEstimator.MIN_MS)) } // 23:00
    var wake by remember(last?.id) { mutableStateOf(last?.wakeMs ?: (dayStart + 7 * 60 * SleepEstimator.MIN_MS)) } // 07:00
    val step = 10 * SleepEstimator.MIN_MS
    Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Stepper(tr(S.SLP_BED), bed, onMinus = { bed -= step }, onPlus = { if (bed + step < wake) bed += step })
        Stepper(tr(S.SLP_WOKE), wake, onMinus = { if (wake - step > bed) wake -= step }, onPlus = { wake += step })
        Text(sleepHm(((wake - bed) / SleepEstimator.MIN_MS).toInt()), style = Vf.type.bodySmall, color = c.textMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
            VfButton(tr(S.SLP_SAVE), { onSave(day, bed, wake) }, kind = ButtonKind.PRIMARY, compact = true)
            VfButton(tr(S.C_CANCEL), onCancel, kind = ButtonKind.GHOST, compact = true)
            if (onRemove != null) {
                Box(Modifier.weight(1f))
                VfButton(tr(S.SLP_NOT_SLEEP), onRemove, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

@Composable
private fun Stepper(label: String, ms: Long, onMinus: () -> Unit, onPlus: () -> Unit) {
    val c = Vf.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.width(88.dp))
        StepButton("−10", "$label ${tr(S.SLP_EARLIER)}", onMinus)
        Text(sleepClock(ms), style = Vf.type.title, color = c.text, modifier = Modifier.width(64.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        StepButton("+10", "$label ${tr(S.SLP_LATER)}", onPlus)
    }
}

@Composable
private fun StepButton(text: String, description: String, onClick: () -> Unit) {
    Box(Modifier.semantics { contentDescription = description }) { VfButton(text, onClick, kind = ButtonKind.SECONDARY, compact = true) }
}
