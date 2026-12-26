package com.vaultflow.shared.ui.kit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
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
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Dashboard period (Day / Week / Month) shared by the Health and Life dashboards. */
enum class Period(val label: String, val days: Int) { DAY("Day", 1), WEEK("Week", 7), MONTH("Month", 30) }

/** Pure chart helpers (unit-tested; no Compose). */
object ChartMath {
    /** value / goal clamped to 0..1; a missing or non-positive goal gives 0. */
    fun fraction(value: Double?, goal: Double?): Float {
        if (value == null || goal == null || goal <= 0.0 || value.isNaN()) return 0f
        return (value / goal).coerceIn(0.0, 1.0).toFloat()
    }

    /** Percent clamped to 0..100. */
    fun clampPercent(p: Int?): Int = (p ?: 0).coerceIn(0, 100)

    /** done / planned as a 0..100 percent (0 when nothing is planned). */
    fun percent(done: Int, planned: Int): Int = if (planned <= 0) 0 else clampPercent((done * 100 + planned / 2) / planned)

    /** Bar heights 0..1 against the larger of the series max and [goal]; null / negative values → 0. */
    fun barHeights(values: List<Double?>, goal: Double? = null): List<Float> {
        val max = maxOf(values.maxOfOrNull { it ?: 0.0 } ?: 0.0, goal ?: 0.0)
        if (max <= 0.0) return values.map { 0f }
        return values.map { v -> ((v ?: 0.0).coerceAtLeast(0.0) / max).toFloat() }
    }

    /** Bar index under x in a chart [width] px wide with [count] equal slots (null outside). */
    fun hitIndex(x: Float, width: Float, count: Int): Int? {
        if (count <= 0 || width <= 0f || x < 0f || x > width) return null
        return (x / (width / count)).toInt().coerceIn(0, count - 1)
    }

    /** Grid columns for a [widthDp]-wide container: as many [minCellDp] cells as fit, 1..[max]. */
    fun gridColumns(widthDp: Float, minCellDp: Float, max: Int): Int =
        (widthDp / minCellDp).toInt().coerceIn(1, max.coerceAtLeast(1))

    /** Show every n-th axis label so 30 bars stay readable (7 → every label, 30 → every 5th). */
    fun labelEvery(count: Int): Int = when {
        count <= 12 -> 1
        count <= 31 -> 5
        else -> count / 6
    }

    /** Averages the non-null values (null when there are none). */
    fun avg(values: List<Number?>): Double? = values.mapNotNull { it?.toDouble() }.takeIf { it.isNotEmpty() }?.average()

    /** "7,420" style grouping (no locale API in commonMain). */
    fun group(n: Long): String {
        val s = kotlin.math.abs(n).toString()
        val out = StringBuilder()
        for ((i, ch) in s.withIndex()) {
            if (i > 0 && (s.length - i) % 3 == 0) out.append(',')
            out.append(ch)
        }
        return (if (n < 0) "-" else "") + out
    }
}

/** Big goal ring: [value] of [goal] (animated on change), the value in the middle, [label] / [sublabel] under it. */
@Composable
fun ProgressRing(
    value: Double?,
    goal: Double?,
    label: String,
    sublabel: String?,
    modifier: Modifier = Modifier,
    centerText: String = value?.let { ChartMath.group(it.toLong()) } ?: "—",
    size: Dp = 176.dp,
    stroke: Dp = 16.dp,
) {
    val c = Vf.colors
    val target = ChartMath.fraction(value, goal)
    val p by animateFloatAsState(target, VfMotion.slow(), label = "ring")
    val desc = "$label: $centerText" + (goal?.let { " of ${ChartMath.group(it.toLong())}" } ?: "")
    Box(modifier.size(size).semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val sw = stroke.toPx()
            val inset = sw / 2
            val arc = Size(this.size.width - sw, this.size.height - sw)
            drawArc(c.sunken, 0f, 360f, false, Offset(inset, inset), arc, style = Stroke(sw))
            if (p > 0f) drawArc(c.accent, -90f, 360f * p, false, Offset(inset, inset), arc, style = Stroke(sw, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(centerText, style = Vf.type.display.copy(fontSize = 34.sp, lineHeight = 38.sp), color = c.text, maxLines = 1)
            Text(label, style = Vf.type.label, color = c.textMuted, maxLines = 1)
            if (sublabel != null) Text(sublabel, style = Vf.type.caption, color = c.textFaint, maxLines = 1)
        }
    }
}

/** Half gauge (180°) for a 0..100 [percent]; the big number sits inside the arc. */
@Composable
fun HalfGauge(percent: Int, label: String, sublabel: String?, modifier: Modifier = Modifier, width: Dp = 220.dp, stroke: Dp = 18.dp) {
    val c = Vf.colors
    val p by animateFloatAsState(ChartMath.clampPercent(percent) / 100f, VfMotion.slow(), label = "gauge")
    Box(modifier.width(width).aspectRatio(1.7f).semantics { contentDescription = "$label: $percent%" }, contentAlignment = Alignment.BottomCenter) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1.7f)) {
            val sw = stroke.toPx()
            val d = this.size.width - sw
            val tl = Offset(sw / 2, sw / 2)
            drawArc(c.sunken, 180f, 180f, false, tl, Size(d, d), style = Stroke(sw, cap = StrokeCap.Round))
            if (p > 0f) drawArc(c.accent, 180f, 180f * p, false, tl, Size(d, d), style = Stroke(sw, cap = StrokeCap.Round))
        }
        Column(Modifier.padding(bottom = VfSpace.xs), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$percent%", style = Vf.type.display.copy(fontSize = 34.sp, lineHeight = 38.sp), color = c.text)
            Text(label, style = Vf.type.label, color = c.textMuted, maxLines = 1)
            if (sublabel != null) Text(sublabel, style = Vf.type.caption, color = c.textFaint, maxLines = 1)
        }
    }
}

/** One stat tile (icon, big value, unit, label). [attention] uses the warning shade; [onClick] opens its detail. */
data class StatTileData(
    val key: String,
    val icon: ImageVector,
    val value: String,
    val unit: String?,
    val label: String,
    val attention: Boolean = false,
    val onClick: (() -> Unit)? = null,
)

@Composable
fun StatTile(icon: ImageVector, value: String, unit: String?, label: String, modifier: Modifier = Modifier, attention: Boolean = false, selected: Boolean = false, onClick: (() -> Unit)? = null) {
    val c = Vf.colors
    val shape = RoundedCornerShape(20.dp)
    val fg = if (attention) c.warning else c.accent
    Column(
        modifier
            .clip(shape)
            .background(if (selected) c.accentSoft else c.surface)
            .border(VfSize.hairline, if (selected) c.accentFaint else c.border, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics { contentDescription = "$label: $value${unit?.let { " $it" } ?: ""}" }
            .padding(VfSpace.l),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(if (attention) c.warningSoft else c.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(VfSize.iconM))
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, style = Vf.type.headline.copy(fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold), color = if (attention) c.warning else c.text, maxLines = 1)
            if (unit != null) {
                Spacer(Modifier.width(VfSpace.xs))
                Text(unit, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 1, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        Text(label, style = Vf.type.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Tiles side by side (up to 4), wrapping to 2 or 1 per row on narrow widths. */
@Composable
fun StatTileRow(tiles: List<StatTileData>, modifier: Modifier = Modifier, selectedKey: String? = null, minTile: Dp = 150.dp) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val cols = ChartMath.gridColumns(maxWidth.value, minTile.value, minOf(4, tiles.size.coerceAtLeast(1)))
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
            for (row in tiles.chunked(cols)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                    for (t in row) StatTile(t.icon, t.value, t.unit, t.label, Modifier.weight(1f), t.attention, t.key == selectedKey, t.onClick)
                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** Day / Week / Month pill toggle; the selected pill is the solid accent. */
@Composable
fun PeriodToggle(selected: Period, onSelect: (Period) -> Unit, modifier: Modifier = Modifier) {
    PillToggle(Period.entries.map { it to it.label }, selected, onSelect, modifier, "Period")
}

/** Generic pill toggle (metric pickers etc.). */
@Composable
fun <T> PillToggle(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier, description: String = "") {
    val c = Vf.colors
    Row(
        modifier.clip(VfRadiusPill).background(c.sunken).border(VfSize.hairline, c.border, VfRadiusPill).padding(3.dp)
            .semantics { if (description.isNotEmpty()) contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((v, label) in options) {
            val on = v == selected
            Box(
                Modifier.defaultMinSize(minWidth = 56.dp, minHeight = if (Vf.compact) 40.dp else 30.dp).clip(VfRadiusPill)
                    .background(if (on) c.accent else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(v) }.padding(horizontal = VfSpace.m),
                contentAlignment = Alignment.Center,
            ) { Text(label, style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = if (on) c.onAccent else c.textMuted, maxLines = 1) }
        }
    }
}

private val VfRadiusPill = RoundedCornerShape(percent = 50)

/**
 * Bar chart with tap-to-select: the selected bar is the solid accent and its value shows above the chart;
 * the rest use a shade. [goal] draws a faint target line.
 */
@Composable
fun BarSeries(
    values: List<Double?>,
    labels: List<String>,
    modifier: Modifier = Modifier,
    highlightIndex: Int? = null,
    goal: Double? = null,
    height: Dp = 140.dp,
    format: (Double) -> String = { ChartMath.group(it.toLong()) },
    description: String = "Bar chart",
) {
    val c = Vf.colors
    var picked by remember(values.size) { mutableStateOf<Int?>(null) }
    val sel = picked ?: highlightIndex ?: values.indices.lastOrNull { values[it] != null }
    val heights = ChartMath.barHeights(values, goal)
    Column(modifier.fillMaxWidth()) {
        val sv = sel?.let { values.getOrNull(it) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(sv?.let(format) ?: "—", style = Vf.type.headline, color = c.text)
            Spacer(Modifier.width(VfSpace.s))
            Text(sel?.let { labels.getOrNull(it) } ?: "", style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(bottom = 4.dp))
        }
        Gap(VfSpace.s)
        Canvas(
            Modifier.fillMaxWidth().height(height)
                .semantics { contentDescription = description + ": " + values.mapIndexed { i, v -> "${labels.getOrNull(i) ?: i} ${v?.let(format) ?: "none"}" }.joinToString(", ") }
                .pointerInput(values.size) { detectTapGestures { o -> picked = ChartMath.hitIndex(o.x, size.width.toFloat(), values.size) } },
        ) {
            val n = values.size.coerceAtLeast(1)
            val slot = size.width / n
            val bw = (slot * if (n > 14) 0.62f else 0.5f).coerceAtMost(36.dp.toPx())
            val r = CornerRadius(bw / 2, bw / 2)
            heights.forEachIndexed { i, h ->
                val x = i * slot + (slot - bw) / 2
                drawRoundRect(c.sunken, Offset(x, 0f), Size(bw, size.height), r)
                if (h > 0f) {
                    val bh = (h * size.height).coerceAtLeast(bw)
                    drawRoundRect(if (i == sel) c.accent else c.accentFaint, Offset(x, size.height - bh), Size(bw, bh), r)
                }
            }
            if (goal != null && goal > 0) {
                val max = maxOf(values.maxOfOrNull { it ?: 0.0 } ?: 0.0, goal)
                val y = size.height - (goal / max).toFloat() * size.height
                drawLine(c.textFaint, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
            }
        }
        Gap(VfSpace.xs)
        val every = ChartMath.labelEvery(labels.size)
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { i, l ->
                Text(if (i % every == 0 || i == labels.lastIndex && every == 1) l else "", style = Vf.type.caption, color = if (i == sel) c.text else c.textFaint,
                    modifier = Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Small trend line; nulls are gaps, the last point gets a dot. */
@Composable
fun Sparkline(values: List<Double?>, modifier: Modifier = Modifier, color: Color = Vf.colors.accent, description: String = "") {
    Canvas(modifier.semantics { if (description.isNotEmpty()) contentDescription = description }) {
        val pts = values.mapIndexedNotNull { i, v -> v?.let { i to it } }
        if (pts.isEmpty()) return@Canvas
        val lo = pts.minOf { it.second }
        val hi = pts.maxOf { it.second }
        val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        val step = size.width / (values.size - 1).coerceAtLeast(1)
        val pad = 3.dp.toPx()
        val o = pts.map { (i, v) -> Offset(i * step, size.height - pad - ((v - lo) / span).toFloat() * (size.height - 2 * pad)) }
        if (o.size == 1) {
            drawCircle(color, pad, o[0])
            return@Canvas
        }
        val path = Path().apply { o.forEachIndexed { k, p -> if (k == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) } }
        drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(color, pad, o.last())
    }
}

/** A big rounded dashboard card (22 dp corners). */
@Composable
fun DashCardBox(modifier: Modifier = Modifier, attention: Boolean = false, onClick: (() -> Unit)? = null, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val c = Vf.colors
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier.clip(shape).background(c.surface).border(VfSize.hairline, if (attention) c.warning.copy(alpha = 0.5f) else c.border, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(VfSpace.xl),
        content = content,
    )
}

/** Card title row: overline title + optional trailing "View all" style link. */
@Composable
fun DashCardTitle(title: String, link: String? = null, onLink: (() -> Unit)? = null) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(bottom = VfSpace.m), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (link != null && onLink != null) {
            Text(link, style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
                modifier = Modifier.clip(VfRadiusPill).clickable(role = Role.Button, onClick = onLink).padding(horizontal = VfSpace.s, vertical = VfSpace.xs))
        }
    }
}
