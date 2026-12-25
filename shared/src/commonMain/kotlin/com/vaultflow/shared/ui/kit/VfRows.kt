package com.vaultflow.shared.ui.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Standard list row: leading (checkbox / icon), title, meta chips, trailing (time), and actions that
 * appear on hover (Desk) or always when [alwaysShowActions]. [expanded] content renders below.
 */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    done: Boolean = false,
    subtitle: String? = null,
    leading: @Composable (() -> Unit)? = null,
    meta: @Composable (RowScope.() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
    actions: @Composable (RowScope.() -> Unit)? = null,
    alwaysShowActions: Boolean = false,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    expanded: @Composable (ColumnScope.() -> Unit)? = null,
) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = VfRadius.l
    var m = modifier
        .fillMaxWidth()
        .clip(shape)
        .background(if (selected) c.accentSoft else if (hovered) c.raised else c.surface)
        .then(if (selected) Modifier.border(VfSize.hairline, c.accent.copy(alpha = 0.45f), shape) else Modifier.glassBorder(shape))
        .hoverable(interaction)
    if (onClick != null) m = m.clickable(interactionSource = interaction, indication = null, onClick = onClick)
    Column(m.padding(horizontal = VfSpace.m, vertical = VfSpace.s)) {
        Row(Modifier.fillMaxWidth().heightIn(min = VfSize.rowMin - VfSpace.l), verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) {
                leading()
                Spacer(Modifier.width(VfSpace.xs))
            }
            Column(Modifier.weight(1f).padding(vertical = VfSpace.xxs)) {
                Text(
                    title,
                    style = Vf.type.bodyStrong,
                    color = if (done) c.textFaint else c.text,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(subtitle, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xxs))
                }
                if (meta != null) {
                    Row(
                        Modifier.padding(top = VfSpace.xs + VfSpace.xxs),
                        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs),
                        verticalAlignment = Alignment.CenterVertically,
                        content = meta,
                    )
                }
            }
            if (actions != null) {
                AnimatedVisibility(visible = hovered || alwaysShowActions, enter = fadeIn(), exit = fadeOut()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xxs), verticalAlignment = Alignment.CenterVertically, content = actions)
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(VfSpace.s))
                trailing()
            }
        }
        if (expanded != null) expanded()
    }
}

/** Empty state with a vector-only illustration. */
enum class EmptyArt { INBOX, CALENDAR, CHAT, SEARCH, MOON, TARGET, CHECK }

@Composable
fun EmptyState(
    art: EmptyArt,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: @Composable (() -> Unit)? = null,
) {
    val c = Vf.colors
    Column(
        modifier.fillMaxWidth().padding(vertical = VfSpace.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Illustration(art)
        Spacer(Modifier.height(VfSpace.m))
        Text(title, style = Vf.type.title, color = c.text)
        Spacer(Modifier.height(VfSpace.xs))
        Text(body, style = Vf.type.bodySmall, color = c.textMuted)
        if (action != null) {
            Spacer(Modifier.height(VfSpace.l))
            action()
        }
    }
}

@Composable
private fun Illustration(art: EmptyArt) {
    val c = Vf.colors
    val icon: ImageVector = when (art) {
        EmptyArt.INBOX -> VfIcons.Inbox
        EmptyArt.CALENDAR -> VfIcons.Plan
        EmptyArt.CHAT -> VfIcons.Sparkle
        EmptyArt.SEARCH -> VfIcons.Search
        EmptyArt.MOON -> VfIcons.Moon
        EmptyArt.TARGET -> VfIcons.Target
        EmptyArt.CHECK -> VfIcons.Check
    }
    val gA = c.gradA
    val gB = c.gradB
    val ring = c.borderStrong
    // Minimal line art: two thin concentric arcs in the signature gradient around a line glyph.
    Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(96.dp)) {
            val r = size.minDimension / 2
            drawCircle(ring, radius = r - 1f, style = Stroke(1f))
            drawArc(
                Brush.sweepGradient(listOf(gA, gB, gA)),
                startAngle = -70f,
                sweepAngle = 140f,
                useCenter = false,
                style = Stroke(1.5f, cap = androidx.compose.ui.graphics.StrokeCap.Round),
            )
            drawCircle(ring.copy(alpha = 0.5f), radius = r * 0.66f, style = Stroke(1f))
        }
        Icon(icon, contentDescription = null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconL + VfSpace.xs))
    }
}
/** Shimmering placeholder block. */
@Composable
fun Skeleton(modifier: Modifier = Modifier, width: Dp? = null, height: Dp = 12.dp) {
    val c = Vf.colors
    val t = rememberInfiniteTransition()
    // Shimmer: a soft highlight band sweeping left → right across the placeholder.
    val x by t.animateFloat(-0.4f, 1.4f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart))
    val base = if (c.isDark) c.raised else c.sunken
    val hi = if (c.isDark) c.highlight else c.surface
    var m = modifier.height(height)
    m = if (width != null) m.width(width) else m.fillMaxWidth()
    Box(
        m.clip(VfRadius.s).background(base).drawBehind {
            val w = size.width
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, hi, Color.Transparent), startX = (x - 0.3f) * w, endX = (x + 0.3f) * w))
        },
    )
}

/** Skeleton list rows while data loads. */
@Composable
fun SkeletonRows(rows: Int = 4, modifier: Modifier = Modifier) {
    Column(modifier.semantics { contentDescription = "Loading" }, verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        repeat(rows) { i ->
            VfSurface {
                Column(Modifier.fillMaxWidth().padding(VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    Skeleton(width = if (i % 2 == 0) 220.dp else 160.dp, height = 12.dp)
                    Skeleton(width = 96.dp, height = 8.dp)
                }
            }
        }
    }
}

/** Progress ring for habits and goals; [progress] in 0..1. */
@Composable
fun ProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    size: Dp = VfSize.ring,
    stroke: Dp = 4.dp,
    color: Color? = null,
    label: String? = null,
    description: String = "",
) {
    val c = Vf.colors
    val fg = color ?: c.accent
    val p = progress.coerceIn(0f, 1f)
    val gA = c.gradA
    val gB = c.gradB
    Box(modifier.size(size).semantics { if (description.isNotEmpty()) contentDescription = description }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val sw = stroke.toPx()
            val inset = sw / 2
            val arcSize = Size(this.size.width - sw, this.size.height - sw)
            drawArc(c.sunken, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(sw))
            drawArc(c.border, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(1f))
            if (p > 0f) {
                if (color == null) {
                    drawArc(Brush.linearGradient(listOf(gA, gB)), -90f, 360f * p, false, Offset(inset, inset), arcSize, style = Stroke(sw, cap = StrokeCap.Round))
                } else {
                    drawArc(fg, -90f, 360f * p, false, Offset(inset, inset), arcSize, style = Stroke(sw, cap = StrokeCap.Round))
                }
            }
        }
        if (label != null) Text(label, style = Vf.type.time, color = c.text)
    }
}

/**
 * Plan timeline block: left accent bar, title, time, tags. [fixed] blocks are hatched and neutral;
 * [locked] shows a lock; [done] fades.
 */
@Composable
fun TimelineBlock(
    title: String,
    time: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.ACCENT,
    fixed: Boolean = false,
    locked: Boolean = false,
    done: Boolean = false,
    selected: Boolean = false,
    compact: Boolean = false,
    tags: List<Pair<String, Tone>> = emptyList(),
) {
    val c = Vf.colors
    val t = c.tone(if (fixed) Tone.NEUTRAL else tone)
    val shape = VfRadius.m
    val hatch = c.border
    // Glass chip: surface fill, a faint wash of the block colour fading left → right, coloured left edge.
    val wash = if (fixed || done) Brush.horizontalGradient(listOf(c.sunken, c.sunken)) else Brush.horizontalGradient(listOf(t.fg.copy(alpha = if (c.isDark) 0.16f else 0.10f), t.fg.copy(alpha = 0.03f)))
    Row(
        modifier
            .clip(shape)
            .background(c.bg) // opaque base so grid lines never show through the glass
            .background(if (fixed) c.sunken else c.surface)
            .background(wash)
            .drawBehind {
                if (fixed) {
                    val step = 10.dp.toPx()
                    var x = -size.height
                    while (x < size.width) {
                        drawLine(hatch, Offset(x, size.height), Offset(x + size.height, 0f), strokeWidth = 1f)
                        x += step
                    }
                }
            }
            .then(
                if (selected) {
                    Modifier.border(VfSize.focusRing, Brush.horizontalGradient(listOf(c.gradA, c.gradB)), shape)
                } else {
                    Modifier.border(VfSize.hairline, if (fixed) c.border else t.fg.copy(alpha = 0.22f), shape)
                },
            ),
    ) {
        Box(Modifier.width(VfSize.accentBar).fillMaxHeight().background(if (done) c.borderStrong else if (fixed) c.textFaint else t.fg))
        Column(
            Modifier.weight(1f).fillMaxHeight().padding(horizontal = VfSpace.s + VfSpace.xxs, vertical = if (compact) VfSpace.xxs else VfSpace.xs + VfSpace.xxs),
            verticalArrangement = if (compact) Arrangement.Center else Arrangement.Top,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (locked) {
                    Icon(VfIcons.Lock, "Locked", tint = c.textMuted, modifier = Modifier.size(VfSize.iconXs - VfSpace.xxs))
                    Spacer(Modifier.width(VfSpace.xs))
                }
                if (fixed) {
                    Icon(VfIcons.Plan, "Fixed event", tint = c.textMuted, modifier = Modifier.size(VfSize.iconXs - VfSpace.xxs))
                    Spacer(Modifier.width(VfSpace.xs))
                }
                Text(
                    title,
                    style = Vf.type.bodyStrong,
                    color = if (done) c.textFaint else c.text,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (compact) {
                    Spacer(Modifier.width(VfSpace.s))
                    Text(time, style = Vf.type.time, color = c.textMuted, maxLines = 1)
                }
            }
            if (!compact) {
                Row(
                    Modifier.padding(top = VfSpace.xxs),
                    horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(time, style = Vf.type.time, color = c.textMuted, modifier = Modifier.padding(end = VfSpace.xs))
                    for ((label, tagTone) in tags) VfChip(label, tone = tagTone)
                }
            }
        }
    }
}
