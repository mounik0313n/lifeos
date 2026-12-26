package com.vaultflow.shared.ui.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/*
 * Bento kit (home "Today" overview, owner 2026-12-26): rounded cards of mixed spans in equal-height rows, one solid
 * accent card, time pills, slim progress bars, a habit week cell and a small ring. One theme: surfaces, borders and
 * the lime accent (black text on lime) from VfTokens; no gradients, no second hue.
 */

private val BentoShape = RoundedCornerShape(24.dp)

/** Gap between bento cards (and rows). */
val BentoGap: Dp = VfSpace.m

/**
 * One bento row: [cells] = (span, content); each cell gets [span] of the row's width (weight) and the row's full
 * height, so cards in a row line up.
 */
@Composable
fun BentoRow(cells: List<Pair<Int, @Composable (Modifier) -> Unit>>, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(BentoGap)) {
        for ((span, content) in cells) content(Modifier.weight(span.toFloat()).fillMaxHeight())
    }
}

/**
 * A bento card. [accent] = the one solid lime card (content should use [Vf.colors].onAccent). [onClick] makes the
 * whole card a button (opens the detail screen).
 */
@Composable
fun BentoCard(
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: (() -> Unit)? = null,
    description: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Vf.colors
    Column(
        modifier.clip(BentoShape)
            .background(if (accent) c.accent else c.surface)
            .then(if (accent) Modifier else Modifier.border(VfSize.hairline, c.border, BentoShape))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(if (Vf.compact) VfSpace.l else VfSpace.xl),
        content = content,
    )
}

/** Card header: small icon + title on the left, optional [trailing] (pill / link) on the right. */
@Composable
fun BentoTitle(title: String, icon: ImageVector? = null, onAccent: Boolean = false, trailing: @Composable RowScope.() -> Unit = {}) {
    val c = Vf.colors
    val fg = if (onAccent) c.onAccent else c.textMuted
    Row(Modifier.fillMaxWidth().padding(bottom = VfSpace.m), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(VfSize.iconS))
            Box(Modifier.size(VfSpace.s))
        }
        Text(title, style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        trailing()
    }
}

/** Accent-soft pill ("4-day streak", "3 of 7"). */
@Composable
fun BentoPill(text: String, modifier: Modifier = Modifier, strong: Boolean = false) {
    val c = Vf.colors
    Text(
        text,
        style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold),
        color = if (strong) c.onAccent else c.accent,
        maxLines = 1,
        modifier = modifier.clip(VfRadius.pill).background(if (strong) c.accent else c.accentSoft)
            .padding(horizontal = VfSpace.s + VfSpace.xxs, vertical = VfSpace.xxs + 1.dp),
    )
}

/** A text link inside a card ("View all", "Open Plan"); ≥ 44 dp tall on the phone. */
@Composable
fun BentoLink(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, onAccent: Boolean = false) {
    val c = Vf.colors
    Box(
        modifier.clip(VfRadius.pill).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = if (Vf.compact) VfSize.rowMin else VfSize.controlS)
            .padding(horizontal = VfSpace.s),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = if (onAccent) c.onAccent else c.accent, maxLines = 1)
    }
}

/** Big tile number ("3/7", "25 min") with an optional unit. */
@Composable
fun BentoNumber(value: String, unit: String? = null, onAccent: Boolean = false) {
    val c = Vf.colors
    Row(verticalAlignment = Alignment.Bottom) {
        // One line, never silently cut (ellipsis); a little smaller on the phone's half-width tiles.
        Text(
            value,
            style = Vf.type.display.copy(fontSize = if (Vf.compact) 24.sp else 30.sp, lineHeight = if (Vf.compact) 30.sp else 34.sp),
            color = if (onAccent) c.onAccent else c.text,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (unit != null) Text(" $unit", style = Vf.type.bodySmall, color = if (onAccent) c.onAccent else c.textMuted, maxLines = 1, modifier = Modifier.padding(bottom = VfSpace.xs))
    }
}

/** Slim progress bar (accent on sunken track). */
@Composable
fun BentoBar(fraction: Float, modifier: Modifier = Modifier, onAccent: Boolean = false) {
    val c = Vf.colors
    val p by animateFloatAsState(fraction.coerceIn(0f, 1f), VfMotion.slow(), label = "bar")
    val track = if (onAccent) c.onAccent.copy(alpha = 0.18f) else c.border
    val fill = if (onAccent) c.onAccent else c.accent
    Box(modifier.fillMaxWidth().height(6.dp).clip(VfRadius.pill).background(track)) {
        if (p > 0f) Box(Modifier.fillMaxWidth(p).height(6.dp).clip(VfRadius.pill).background(fill))
    }
}

/**
 * Time pill ("10:00 AM"); [active] = the current row (solid accent, black text). [warn] = overdue (warning text only);
 * [onAccent] = the pill sits on a solid accent row (black text on a faint black tint).
 */
@Composable
fun TimePill(text: String, active: Boolean, modifier: Modifier = Modifier, muted: Boolean = false, warn: Boolean = false, onAccent: Boolean = false) {
    val c = Vf.colors
    Text(
        text,
        style = Vf.type.time,
        color = when {
            active || onAccent -> c.onAccent
            warn -> c.warning
            muted -> c.textFaint
            else -> c.text
        },
        maxLines = 1,
        textAlign = TextAlign.Center,
        modifier = modifier.widthIn(min = if (Vf.compact) 0.dp else 76.dp).clip(VfRadius.pill)
            .background(
                when {
                    active -> c.accent
                    onAccent -> c.onAccent.copy(alpha = 0.12f)
                    else -> c.border
                },
            )
            .padding(horizontal = VfSpace.s, vertical = VfSpace.xs),
    )
}

/** Habit week cell state. */
enum class WeekCellState { DONE, OPEN, OFF, FUTURE }

/**
 * One square of the habit week grid (M T W T F S S): DONE = accent fill + check, OPEN = scheduled, not done
 * (outlined), OFF = not a scheduled day (faint), FUTURE = scheduled, still ahead. [onClick] only for today's cell.
 */
@Composable
fun WeekCell(state: WeekCellState, today: Boolean, description: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val c = Vf.colors
    val fill by animateColorAsState(if (state == WeekCellState.DONE) c.accent else Color.Transparent, VfMotion.fast())
    val shape = VfRadius.s
    val border = when {
        state == WeekCellState.DONE -> c.accent
        today -> c.accent
        state == WeekCellState.OFF -> c.border
        else -> c.borderStrong
    }
    Box(
        modifier
            .then(if (onClick != null) Modifier.phoneTouchTarget().clip(shape).clickable(role = Role.Checkbox, onClick = onClick) else Modifier)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (state == WeekCellState.OFF && !today) {
            // Not a scheduled day: a quiet dot, so the scheduled squares stand out.
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(VfSize.dot).clip(VfRadius.pill).background(c.borderStrong)) }
        } else Box(
            Modifier.size(22.dp).clip(shape).background(fill)
                .border(if (today) 1.5.dp else VfSize.hairline, border, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (state == WeekCellState.DONE) Icon(com.vaultflow.shared.ui.theme.VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconXs))
        }
    }
}

/** Small ring ([fraction] 0..1, accent on sunken) with [center] content. */
@Composable
fun BentoRing(fraction: Float, modifier: Modifier = Modifier, size: Dp = 96.dp, stroke: Dp = 10.dp, description: String = "", center: @Composable BoxScope.() -> Unit = {}) {
    val c = Vf.colors
    val p by animateFloatAsState(fraction.coerceIn(0f, 1f), VfMotion.slow(), label = "ring")
    Box(modifier.size(size).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val sw = stroke.toPx()
            val inset = sw / 2
            val arc = Size(this.size.width - sw, this.size.height - sw)
            drawArc(c.border, 0f, 360f, false, Offset(inset, inset), arc, style = Stroke(sw))
            if (p > 0f) drawArc(c.accent, -90f, 360f * p, false, Offset(inset, inset), arc, style = Stroke(sw, cap = StrokeCap.Round))
        }
        center()
    }
}

/** One-line empty state with a one-tap action ("No habits yet · Add one"). */
@Composable
fun BentoEmpty(text: String, action: String?, onAction: (() -> Unit)?, modifier: Modifier = Modifier) {
    val c = Vf.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(text, style = Vf.type.body, color = c.textMuted)
        if (action != null && onAction != null) BentoLink(action, onAction, Modifier.padding(start = 0.dp))
    }
}

/** Button on the accent card: [primary] = solid near-black with lime text; otherwise outlined in near-black. */
@Composable
fun BentoAccentButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = true, icon: ImageVector? = null) {
    val c = Vf.colors
    val shape = VfRadius.pill
    Row(
        modifier.heightIn(min = if (Vf.compact) VfSize.touch else VfSize.control + VfSpace.xs).clip(shape)
            .background(if (primary) c.onAccent else Color.Transparent)
            .then(if (primary) Modifier else Modifier.border(VfSize.hairline + VfSize.hairline / 2, c.onAccent.copy(alpha = 0.55f), shape))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = VfSpace.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs, Alignment.CenterHorizontally),
    ) {
        val fg = if (primary) c.accent else c.onAccent
        if (icon != null) Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(VfSize.iconS))
        Text(text, style = Vf.type.bodyStrong, color = fg, maxLines = 1)
    }
}

/** Bento grid container: rows stacked with [BentoGap]. */
@Composable
fun BentoColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(BentoGap), content = content)
}

// ---------------- Life / Goals bento tiles (visual revamp, lane visual-revamp-rest) ----------------

/*
 * Visual revamp (owner 2026-12-26, "Life OS" bento reference): compact bento tiles, a few big bold numbers,
 * rings and week grids, the lime accent used sparingly, one-line empty states with one clear action.
 * Everything reads colour / type / spacing from the theme tokens; dark and light both pass VfContrastTest.
 */

/** Bento tile: icon + title row (chevron when tappable), then [content]. 22 dp corners, opaque surface. */
@Composable
fun BentoTile(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Vf.colors
    val shape = RoundedCornerShape(22.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(
        modifier
            .clip(shape)
            .background(if (hovered && onClick != null) c.raised else c.surface)
            .border(VfSize.hairline, c.border, shape)
            .hoverable(interaction)
            .then(if (onClick != null) Modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick) else Modifier)
            .padding(VfSpace.l),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(9.dp)).background(c.accentSoft), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = c.accent, modifier = Modifier.size(VfSize.iconS))
            }
            Spacer(Modifier.width(VfSpace.s))
            Text(title, style = Vf.type.title.copy(fontSize = 15.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (trailing != null) trailing()
            if (onClick != null) Icon(VfIcons.ChevronRight, null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconS))
        }
        Spacer(Modifier.height(VfSpace.m))
        content()
    }
}

/** Big bold number with a small unit and a muted caption under it ("6h 40m" · "avg sleep"). */
@Composable
fun BigNumber(value: String, caption: String?, modifier: Modifier = Modifier, unit: String? = null, size: Int = 30, attention: Boolean = false) {
    val c = Vf.colors
    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = Vf.type.number.copy(fontSize = size.sp, lineHeight = (size + 4).sp),
                color = if (attention) c.warning else c.text,
                maxLines = 1,
            )
            if (unit != null) {
                Spacer(Modifier.width(VfSpace.xs))
                Text(unit, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 1, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        if (caption != null) Text(caption, style = Vf.type.caption.copy(fontSize = 12.sp, lineHeight = 16.sp), color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Week-over-week change in points: "+12" accent pill, "−5" warning-muted text, "=" neutral; null draws nothing. */
@Composable
fun DeltaPill(points: Int?, modifier: Modifier = Modifier, suffix: String = "%") {
    if (points == null) return
    val c = Vf.colors
    val (text, fg, bg) = when {
        points > 0 -> Triple("+$points$suffix", c.accent, c.accentSoft)
        points < 0 -> Triple("\u2212${-points}$suffix", c.warning, c.warningSoft)
        else -> Triple("=", c.textMuted, c.sunken)
    }
    Box(modifier.clip(VfRadius.pill).background(bg).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs)) {
        Text(text, style = Vf.type.label, color = fg, maxLines = 1)
    }
}

/** Seven tiny bars (0..1 each, null = no data dot); today (last) is the solid accent, the rest a shade. */
@Composable
fun MiniBars(values: List<Float?>, modifier: Modifier = Modifier, height: Dp = 22.dp, barWidth: Dp = 5.dp, description: String = "") {
    val c = Vf.colors
    Row(
        modifier.height(height).semantics { if (description.isNotEmpty()) contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        values.forEachIndexed { i, v ->
            val last = i == values.lastIndex
            val h = v?.coerceIn(0f, 1f)
            Box(
                Modifier.width(barWidth)
                    .fillMaxHeight(if (h == null || h < 0.08f) 0.12f else h)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        when {
                            h == null -> c.sunken
                            last -> c.accent
                            else -> c.accent.copy(alpha = if (c.isDark) 0.45f else 0.5f)
                        },
                    ),
            )
        }
    }
}

/** Ring with the percentage in the middle (goal rows); null [fraction] = an empty ring with "—". */
@Composable
fun PercentRing(fraction: Float?, modifier: Modifier = Modifier, size: Dp = 44.dp, stroke: Dp = 5.dp, description: String = "") {
    val c = Vf.colors
    val p by animateFloatAsState((fraction ?: 0f).coerceIn(0f, 1f), VfMotion.slow(), label = "pring")
    Box(modifier.size(size).semantics { if (description.isNotEmpty()) contentDescription = description }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val sw = stroke.toPx()
            val arc = Size(this.size.width - sw, this.size.height - sw)
            drawArc(c.sunken, 0f, 360f, false, Offset(sw / 2, sw / 2), arc, style = Stroke(sw))
            if (fraction != null && p > 0f) drawArc(c.accent, -90f, 360f * p, false, Offset(sw / 2, sw / 2), arc, style = Stroke(sw, cap = StrokeCap.Round))
        }
        Text(
            fraction?.let { "${(it.coerceIn(0f, 1f) * 100 + 0.5f).toInt()}" } ?: "\u2014",
            style = Vf.type.label.copy(fontWeight = FontWeight.Bold, fontSize = if (size < 40.dp) 11.sp else 13.sp),
            color = if (fraction == null) c.textFaint else c.text,
        )
    }
}

/** One ring of a [ConcentricRings]: 0..1 [fraction] (null = no data yet) and its legend line. */
data class RingPart(val label: String, val value: String, val fraction: Float?)

/** Up to three concentric rings (activity-ring style) in accent shades, with a legend beside them. */
@Composable
fun ConcentricRings(parts: List<RingPart>, modifier: Modifier = Modifier, size: Dp = 108.dp, stroke: Dp = 10.dp) {
    val c = Vf.colors
    val shades = listOf(1f, 0.7f, 0.45f)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(size).semantics { contentDescription = parts.joinToString(", ") { "${it.label} ${it.value}" } }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(size)) {
                val sw = stroke.toPx()
                val gap = sw * 0.45f
                parts.take(3).forEachIndexed { i, part ->
                    val inset = sw / 2 + i * (sw + gap)
                    val d = this.size.width - 2 * inset
                    if (d <= 0f) return@forEachIndexed
                    drawArc(c.sunken, 0f, 360f, false, Offset(inset, inset), Size(d, d), style = Stroke(sw))
                    val f = (part.fraction ?: 0f).coerceIn(0f, 1f)
                    if (f > 0f) drawArc(c.accent.copy(alpha = shades[i]), -90f, 360f * f, false, Offset(inset, inset), Size(d, d), style = Stroke(sw, cap = StrokeCap.Round))
                }
            }
        }
        Spacer(Modifier.width(VfSpace.l))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            parts.take(3).forEachIndexed { i, part ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(VfRadius.pill).background(c.accent.copy(alpha = shades[i])))
                    Spacer(Modifier.width(VfSpace.s))
                    Column {
                        Text(part.value, style = Vf.type.bodyStrong.copy(fontWeight = FontWeight.SemiBold), color = if (part.fraction == null) c.textMuted else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(part.label, style = Vf.type.caption, color = c.textMuted, maxLines = 1)
                    }
                }
            }
        }
    }
}

/**
 * One-line empty state (owner: friendly, one clear action): icon, one sentence, one ghost/primary action.
 * Replaces the tall illustrated empty cards inside dense screens.
 */
@Composable
fun EmptyLine(text: String, modifier: Modifier = Modifier, icon: ImageVector = VfIcons.Plus, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    val c = Vf.colors
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp).clip(shape).background(c.sunken.copy(alpha = if (c.isDark) 0.7f else 1f))
            .border(VfSize.hairline, c.border, shape).padding(horizontal = VfSpace.m, vertical = VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s))
        Text(text, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(VfSpace.s))
            VfButton(actionLabel, onAction, kind = ButtonKind.SECONDARY, compact = true, icon = VfIcons.Plus)
        }
    }
}

/** A grid tile that opens a destination (More / Life hubs): icon, title, one-line description. */
@Composable
fun HubTile(title: String, caption: String?, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier, badge: Int? = null) {
    val c = Vf.colors
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(
        modifier.heightIn(min = 112.dp).clip(shape).background(if (hovered) c.raised else c.surface).border(VfSize.hairline, c.border, shape)
            .hoverable(interaction).clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(VfSpace.l),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(c.accentSoft), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
            }
            Spacer(Modifier.weight(1f))
            if (badge != null && badge > 0) {
                Box(Modifier.clip(VfRadius.pill).background(c.accent).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs)) {
                    Text(badge.toString(), style = Vf.type.label, color = c.onAccent)
                }
            }
        }
        Text(title, style = Vf.type.title.copy(fontSize = 15.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (caption != null) Text(caption, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

/** Lays [items] out in a grid of [columns] equal tiles (rows of weight-1 cells; short rows padded). */
@Composable
fun <T> TileGrid(items: List<T>, columns: Int, modifier: Modifier = Modifier, gap: Dp = VfSpace.m, tile: @Composable (T, Modifier) -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
        for (row in items.chunked(columns.coerceAtLeast(1))) {
            // Equal-height tiles in a row (the tallest caption sets the row height).
            Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (t in row) tile(t, Modifier.weight(1f).fillMaxHeight())
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
