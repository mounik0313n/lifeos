package com.vaultflow.shared.ui.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Screens audit 2026-12-26 (owner reference style): linear progress bars for goals, a week grid + streak pill for
 * habits, a quiet "Details" disclosure for technical facts, and a one-tap empty state. One accent (lime + shades).
 */

/** Pure text for a progress line: "65% · 32.5/50" ([unit] appended when given: "1/2 projects"). */
object ProgressText {
    fun percent(fraction: Float): Int = (fraction.coerceIn(0f, 1f) * 100).toInt()

    fun line(done: Number, total: Number, unit: String? = null): String {
        val t = total.toDouble()
        val f = if (t <= 0.0) 0f else (done.toDouble() / t).toFloat()
        return "${percent(f)}% · ${num(done)}/${num(total)}" + (unit?.let { " $it" } ?: "")
    }

    private fun num(n: Number): String {
        val d = n.toDouble()
        return if (d == kotlin.math.floor(d)) d.toLong().toString() else ((kotlin.math.round(d * 10)) / 10.0).toString()
    }
}

/** A rounded linear progress bar ([fraction] 0..1) with an optional label row above: [title] left, [value] right. */
@Composable
fun VfProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    title: String? = null,
    value: String? = null,
    height: Dp = 8.dp,
    description: String = value ?: "",
) {
    val c = Vf.colors
    val p by animateFloatAsState(fraction.coerceIn(0f, 1f), VfMotion.slow(), label = "bar")
    Column(modifier.fillMaxWidth().semantics { contentDescription = listOfNotNull(title, description).joinToString(": ") }) {
        if (title != null || value != null) {
            Row(Modifier.fillMaxWidth().padding(bottom = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                if (title != null) Text(title, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.weight(1f), maxLines = 1)
                else Spacer(Modifier.weight(1f))
                if (value != null) Text(value, style = Vf.type.label, color = c.text, maxLines = 1)
            }
        }
        Box(Modifier.fillMaxWidth().height(height).clip(VfRadius.pill).background(c.sunken)) {
            if (p > 0f) Box(Modifier.fillMaxWidth(p).fillMaxHeight().clip(VfRadius.pill).background(c.accent))
        }
    }
}

/** One day in a [WeekGrid]: its short label ("M"), whether it was scheduled, done, and whether it is today. */
data class WeekDay(val label: String, val scheduled: Boolean, val done: Boolean, val today: Boolean = false)

/** Seven small rounded squares (Mon..Sun): filled = done, outlined = scheduled, faint = not scheduled. */
@Composable
fun WeekGrid(days: List<WeekDay>, modifier: Modifier = Modifier, cell: Dp = 22.dp, description: String = "") {
    val c = Vf.colors
    Row(
        modifier.semantics { contentDescription = description.ifEmpty { "${days.count { it.done }} of ${days.count { it.scheduled }} done this week" } },
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
    ) {
        for (d in days) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val shape = VfRadius.s
                val base = Modifier.size(cell).clip(shape)
                val box = when {
                    d.done -> base.background(c.accent)
                    d.scheduled -> base.background(c.sunken).border(VfSize.hairline, if (d.today) c.accent else c.borderStrong, shape)
                    else -> base.background(c.sunken.copy(alpha = c.sunken.alpha * 0.5f))
                }
                Box(box, contentAlignment = Alignment.Center) {
                    if (d.done) androidx.compose.material3.Icon(VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconXs - VfSpace.xxs))
                }
                Text(d.label, style = Vf.type.caption, color = if (d.today) c.text else c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs))
            }
        }
    }
}

/** Streak pill: "12-day streak" on the accent-soft surface; "No streak yet" when [days] is 0. */
@Composable
fun StreakPill(days: Int, modifier: Modifier = Modifier, label: (Int) -> String = { if (it <= 0) "No streak yet" else "$it-day streak" }) {
    VfChip(label(days), modifier, tone = if (days > 0) Tone.ACCENT else Tone.NEUTRAL, icon = if (days > 0) VfIcons.Flag else null)
}

/** A quiet "Details" toggle; [content] (ids, timings, technical facts) shows only when opened. */
@Composable
fun DetailsDisclosure(
    modifier: Modifier = Modifier,
    label: String = "Details",
    hideLabel: String = "Hide details",
    initiallyOpen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by remember { mutableStateOf(initiallyOpen) }
    Column(modifier.fillMaxWidth()) {
        Row {
            VfButton(if (open) hideLabel else label, { open = !open }, kind = ButtonKind.GHOST, compact = true, icon = if (open) VfIcons.ChevronDown else VfIcons.ChevronRight)
        }
        AnimatedVisibility(open) {
            Column(Modifier.fillMaxWidth().padding(top = VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs), content = content)
        }
    }
}

/** Empty state with one primary action (owner: real empty states with a one-tap action, never sample data). */
@Composable
fun EmptyStateAction(art: EmptyArt, title: String, body: String, actionLabel: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyState(art, title, body)
        VfButton(actionLabel, onAction, kind = ButtonKind.PRIMARY, icon = VfIcons.Plus, compact = true, modifier = Modifier.padding(top = VfSpace.s))
    }
}

/** A three-column board (e.g. To do / In progress / Done); on narrow widths the columns stack. */
@Composable
fun <T> BoardColumns(
    columns: List<Pair<String, List<T>>>,
    stacked: Boolean,
    modifier: Modifier = Modifier,
    empty: String = "Nothing here",
    card: @Composable (T) -> Unit,
) {
    val c = Vf.colors
    @Composable
    fun col(title: String, items: List<T>, m: Modifier) {
        Column(m.clip(VfRadius.l).background(c.sunken.copy(alpha = c.sunken.alpha * 0.6f)).padding(VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                Text(items.size.toString(), style = Vf.type.caption, color = c.textFaint)
            }
            if (items.isEmpty()) Text(empty, style = Vf.type.caption, color = c.textFaint)
            for (i in items) card(i)
        }
    }
    if (stacked) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for ((t, items) in columns) col(t, items, Modifier.fillMaxWidth())
        }
    } else {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
            for ((t, items) in columns) col(t, items, Modifier.weight(1f))
        }
    }
}
