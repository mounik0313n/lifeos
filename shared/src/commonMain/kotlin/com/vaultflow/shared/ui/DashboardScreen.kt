package com.vaultflow.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.life.DashboardModel
import com.vaultflow.shared.life.DashboardFeed
import com.vaultflow.shared.life.DashboardTile
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.patterns.PatternsService
import com.vaultflow.shared.patterns.PatternsUi
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.LocalVfCompact
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dashboard destination (Wave 2), shared by Desk (sidebar) and phone ("More"). Every card opens its area:
 * [lifeId] = the Life destination id; work opens the Plan tab. Read models only; refresh every 2 min (thermal).
 */
fun dashboardDestination(
    id: String,
    group: String?,
    lifeId: String,
    feeds: () -> List<DashboardFeed> = { emptyList() },
    hub: () -> LifeHub?,
): ExtraDestination = ExtraDestination(
    nav = NavItem(id, "Dashboard", VfIcons.Activity, group = group),
    title = "Dashboard",
    subtitle = "Last 7 days across work, health, meds, skills, food and screen time",
) { DashboardHost(hub, lifeId, feeds) }

@Composable
fun DashboardHost(hub: () -> LifeHub?, lifeId: String, feeds: () -> List<DashboardFeed> = { emptyList() }) {
    var model by remember { mutableStateOf<DashboardModel?>(null) }
    var tiles by remember { mutableStateOf<List<DashboardTile>>(emptyList()) }
    var patterns by remember { mutableStateOf<PatternsUi?>(null) }
    var patternMsg by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableStateOf(0) }
    val lang = LocalUiLang.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(version, lang) {
        while (true) {
            val h = hub()
            if (h != null) {
                val r = withContext(Dispatchers.Default) { runCatching { h.dashboard.insights() } }
                r.onSuccess { model = it; loadError = null }
                    .onFailure { e -> loadError = "${e::class.simpleName}: ${e.message?.take(160)}"; println("VF_UI dashboard_load_failed ${e::class.simpleName}: ${e.message?.take(160)}") }
            }
            if (h != null) patterns = withContext(Dispatchers.Default) { runCatching { h.patterns.ui(lang) }.getOrNull() } ?: patterns
            if (h != null) tiles = withContext(Dispatchers.Default) { feeds().flatMap { f -> runCatching { f.tiles(h.now()) }.getOrDefault(emptyList()) } }
            delay(if (model == null) 2_000L else 120_000L)
        }
    }
    fun act(ok: S, block: suspend (LifeHub) -> LifeResult) {
        val h = hub() ?: return
        scope.launch {
            patternMsg = withContext(Dispatchers.Default) { runCatching { PatternsService.message(block(h), ok, lang) }.getOrNull() }
            version++
        }
    }
    val patternActions = PatternActions(
        accept = { id -> act(if (id == "deep_peak") S.PAT_SLOT_ADDED else S.PAT_ADDED) { it.patterns.accept(id, lang) } },
        hide = { id -> act(S.PAT_HIDDEN) { it.patterns.hide(id) } },
    )
    DashboardScreen(model, lifeId, tiles = tiles, patterns = patterns, patternActions = patternActions, patternMessage = patternMsg, loadError = loadError)
}

/** Minimal dark-glass cards with plain Canvas charts (no chart library). */
@Composable
fun DashboardScreen(
    model: DashboardModel?,
    lifeId: String,
    modifier: Modifier = Modifier,
    tiles: List<DashboardTile> = emptyList(),
    patterns: PatternsUi? = null,
    patternActions: PatternActions = PatternActions(),
    patternMessage: String? = null,
    loadError: String? = null,
) {
    val c = Vf.colors
    val go = LocalVfNavigate.current
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = VfSpace.m)) {
        if (model == null) {
            Text(if (loadError != null) "Couldn't load the dashboard ($loadError). Retrying every few seconds." else "Loading…", style = Vf.type.body, color = if (loadError != null) c.warning else c.textMuted)
            return@Column
        }
        if (patterns != null) {
            PatternsSection(patterns, patternActions, patternMessage)
            Gap(VfSpace.m)
        }
        // Shades of the one accent plus greys (SOLID theme): no rainbow of area colours.
        val areaColors = listOf(c.accent, c.accentStrong, c.textMuted, c.textFaint, c.borderStrong)
        val base: List<@Composable (Modifier) -> Unit> = listOf(
            { m -> WeekCard(model, areaColors, m) { go(lifeId) } },
            { m -> HealthCard(model, m) { go(lifeId) } },
            { m -> ScreenCard(model, m) { go(lifeId) } },
            { m -> MedsCard(model, m) { go(lifeId) } },
            { m -> FocusCard(model, m) { go(VaultFlowTab.PLAN.name) } },
            { m -> SkillsCard(model, m) { go(lifeId) } },
            { m -> FoodCard(model, m) { go(lifeId) } },
            { m -> SlotsCard(model, m) { go(lifeId) } },
        )
        val extra: List<@Composable (Modifier) -> Unit> = tiles.map<DashboardTile, @Composable (Modifier) -> Unit> { t -> { m -> TileCard(t, m) { go(t.openId ?: lifeId) } } }
        val cards = base + extra
        val columns = if (LocalVfCompact.current) 1 else 2
        for (row in cards.chunked(columns)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                for (card in row) card(Modifier.weight(1f))
                if (row.size < columns) Box(Modifier.weight(1f))
            }
            Gap(VfSpace.m)
        }
        Text("Food values are offline estimates. Nothing here leaves your devices.", style = Vf.type.caption, color = c.textMuted)
    }
}

@Composable
private fun DashCard(title: String, value: String, modifier: Modifier, onClick: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    val c = Vf.colors
    VfCard(modifier.clickable(onClick = onClick)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Vf.type.label, color = c.textMuted, modifier = Modifier.weight(1f))
            Text(value, style = Vf.type.bodyStrong, color = c.text)
        }
        Gap(VfSpace.s)
        body()
    }
}

@Composable
private fun Empty(text: String) = Text(text, style = Vf.type.caption, color = Vf.colors.textMuted)

@Composable
private fun DayAxis(labels: List<String>) {
    Row(Modifier.fillMaxWidth()) {
        for (l in labels) Text(l, style = Vf.type.caption, color = Vf.colors.textFaint, modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
    }
}

@Composable
private fun WeekCard(m: DashboardModel, colors: List<Color>, modifier: Modifier, onClick: () -> Unit) {
    val total = m.areaWeek.sumOf { it.total }
    DashCard("Time by area · 7 days", "${total / 60}h ${total % 60}m", modifier, onClick) {
        if (total == 0) {
            Empty("No tracked time yet. Desk WorkSensor, workout / skill logs and phone usage fill this.")
            return@DashCard
        }
        val stacks = m.areaWeek.map { listOf(it.work, it.fitness, it.skills, it.social, it.other) }
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            val max = stacks.maxOf { it.sum() }.coerceAtLeast(1)
            val slot = size.width / stacks.size
            val bw = slot * 0.56f
            stacks.forEachIndexed { i, parts ->
                var y = size.height
                parts.forEachIndexed { k, v ->
                    if (v <= 0) return@forEachIndexed
                    val h = v.toFloat() / max * size.height
                    drawRoundRect(colors[k], Offset(i * slot + (slot - bw) / 2, y - h), Size(bw, h), CornerRadius(3f, 3f))
                    y -= h
                }
            }
        }
        DayAxis(m.dayLabels)
        Gap(VfSpace.xs)
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            listOf("Work", "Fitness", "Skills", "Social", "Other").forEachIndexed { k, name ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(8.dp)) { drawCircle(colors[k]) }
                    Text(" $name", style = Vf.type.caption, color = Vf.colors.textMuted)
                }
            }
        }
    }
}

@Composable
private fun HealthCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    val lastSleep = m.sleepMin.lastOrNull { it != null }
    DashCard("Sleep · steps · resting HR", lastSleep?.let { "${it / 60}h${(it % 60).toString().padStart(2, '0')}" } ?: "—", modifier, onClick) {
        if (m.sleepMin.all { it == null } && m.steps.all { it == null } && m.restingHr.all { it == null }) {
            Empty("No Health Connect data yet. Grant it in Settings → Connectors on the phone.")
            return@DashCard
        }
        TrendRow("Sleep", m.sleepMin, c.accent) { "${it / 60}h${(it % 60).toString().padStart(2, '0')}" }
        TrendRow("Steps", m.steps, c.accent) { it.toString() }
        TrendRow("Rest HR", m.restingHr, c.accent) { "$it bpm" }
    }
}

@Composable
private fun TrendRow(label: String, values: List<Int?>, color: Color, fmt: (Int) -> String) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.width(64.dp))
        Canvas(Modifier.weight(1f).height(22.dp)) {
            val pts = values.mapIndexedNotNull { i, v -> v?.let { i to it } }
            if (pts.isEmpty()) return@Canvas
            val lo = pts.minOf { it.second }
            val hi = pts.maxOf { it.second }
            val span = (hi - lo).coerceAtLeast(1)
            val step = size.width / (values.size - 1).coerceAtLeast(1)
            val o = pts.map { (i, v) -> Offset(i * step, size.height - 2f - (v - lo).toFloat() / span * (size.height - 4f)) }
            for (k in 0 until o.size - 1) drawLine(color, o[k], o[k + 1], strokeWidth = 2f)
            drawCircle(color, 3f, o.last())
        }
        Text(values.lastOrNull { it != null }?.let(fmt) ?: "—", style = Vf.type.bodySmall, color = c.text, modifier = Modifier.width(72.dp).padding(start = VfSpace.s))
    }
}

@Composable
private fun ScreenCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    val total = m.screenToday.sumOf { it.minutes }
    DashCard("Screen time today", "$total min", modifier, onClick) {
        if (m.screenToday.isEmpty()) {
            Empty("No usage data yet. Usage access on the phone, WorkSensor on Desk.")
            return@DashCard
        }
        val max = m.screenToday.maxOf { maxOf(it.minutes, it.limit ?: 0) }.coerceAtLeast(1)
        for (s in m.screenToday.take(6)) {
            val over = s.limit != null && s.minutes >= s.limit
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(s.category, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.width(72.dp))
                HBar(s.minutes.toFloat() / max, s.limit?.let { it.toFloat() / max }, if (over) c.warning else c.accent, Modifier.weight(1f))
                Text("${s.minutes}" + (s.limit?.let { "/$it" } ?: ""), style = Vf.type.bodySmall, color = if (over) c.warning else c.text,
                    modifier = Modifier.width(64.dp).padding(start = VfSpace.s))
            }
        }
    }
}

@Composable
private fun HBar(fraction: Float, marker: Float?, color: Color, modifier: Modifier) {
    val track = Vf.colors.border
    val mark = Vf.colors.text
    Canvas(modifier.height(10.dp)) {
        drawRoundRect(track, size = size, cornerRadius = CornerRadius(5f, 5f))
        drawRoundRect(color, size = Size(size.width * fraction.coerceIn(0f, 1f), size.height), cornerRadius = CornerRadius(5f, 5f))
        marker?.let { f -> val x = size.width * f.coerceIn(0f, 1f); drawLine(mark, Offset(x, -2f), Offset(x, size.height + 2f), strokeWidth = 2f) }
    }
}

@Composable
private fun Bars(values: List<Int?>, color: Color, target: Int?, modifier: Modifier = Modifier, maxOverride: Int? = null) {
    val faint = Vf.colors.textFaint
    Canvas(modifier.fillMaxWidth().height(64.dp)) {
        val max = (maxOverride ?: maxOf(values.maxOf { it ?: 0 }, target ?: 0)).coerceAtLeast(1)
        val slot = size.width / values.size
        val bw = slot * 0.56f
        values.forEachIndexed { i, v ->
            if (v == null || v <= 0) return@forEachIndexed
            val h = v.toFloat() / max * size.height
            drawRoundRect(color, Offset(i * slot + (slot - bw) / 2, size.height - h), Size(bw, h), CornerRadius(3f, 3f))
        }
        target?.let {
            val y = size.height - it.toFloat() / max * size.height
            drawLine(faint, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        }
    }
}

@Composable
private fun MedsCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    DashCard("Medication adherence", m.medPctWeek?.let { "$it%" } ?: "—", modifier, onClick) {
        if (m.medPctWeek == null) {
            Empty("No doses due this week. Add medications on the Life screen.")
            return@DashCard
        }
        Bars(m.medDaily, if (m.medPctWeek >= 80) Vf.colors.accent else Vf.colors.warning, 100, maxOverride = 100)
        DayAxis(m.dayLabels)
    }
}

@Composable
private fun FocusCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val total = m.areaWeek.sumOf { it.work }
    DashCard("Focus by project · 7 days", "${total / 60}h ${total % 60}m", modifier, onClick) {
        if (m.focusByProject.isEmpty()) {
            Empty("No focused time yet. Desk WorkSensor tracks repos and apps.")
            return@DashCard
        }
        MinuteBars(m.focusByProject, Vf.colors.accent)
    }
}

@Composable
private fun MinuteBars(rows: List<Pair<String, Int>>, color: Color) {
    val c = Vf.colors
    val max = rows.maxOf { it.second }.coerceAtLeast(1)
    for ((name, min) in rows) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name.take(18), style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.width(112.dp))
            HBar(min.toFloat() / max, null, color, Modifier.weight(1f))
            Text("$min m", style = Vf.type.bodySmall, color = c.text, modifier = Modifier.width(56.dp).padding(start = VfSpace.s))
        }
    }
}

@Composable
private fun SkillsCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val total = m.areaWeek.sumOf { it.skills }
    DashCard("Skills · 7 days", "$total min", modifier, onClick) {
        if (m.skillsWeek.isEmpty() && m.streaks.isEmpty()) {
            Empty("Log practice like \"Kotlin 30 min\" or \"DSA chadivanu 20 min\".")
            return@DashCard
        }
        if (m.skillsWeek.isNotEmpty()) MinuteBars(m.skillsWeek, Vf.colors.accent)
        if (m.streaks.isNotEmpty()) {
            Gap(VfSpace.xs)
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for ((t, n) in m.streaks) VfChip("$t · $n days", tone = Tone.ACCENT)
            }
        }
    }
}

@Composable
private fun FoodCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    val today = m.kcalWeek.lastOrNull() ?: 0
    DashCard("Food (estimate)", "$today" + (m.kcalTarget?.let { "/$it" } ?: "") + " kcal", modifier, onClick) {
        if (m.kcalWeek.all { it == 0 } && m.waterToday == 0) {
            Empty("Log meals like \"lunch 2 roti dal\" or \"2 glasses water\" in the capture box.")
            return@DashCard
        }
        Bars(m.kcalWeek, c.accent, m.kcalTarget)
        DayAxis(m.dayLabels)
        Gap(VfSpace.xs)
        Text(
            "Protein today ${m.proteinWeek.lastOrNull() ?: 0}" + (m.proteinTarget?.let { "/$it" } ?: "") + " g · Water ${m.waterToday}" +
                (m.waterTarget?.let { "/$it" } ?: "") + " glasses",
            style = Vf.type.bodySmall, color = c.textMuted,
        )
    }
}

@Composable
private fun SlotsCard(m: DashboardModel, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    DashCard("Ideal week", if (m.slotsDueWeek == 0) "—" else "${m.slotsKeptWeek}/${m.slotsDueWeek} kept", modifier, onClick) {
        if (m.slotsDueWeek == 0) {
            Empty("Add slots on the Life screen, e.g. \"gym mon wed fri 07:00-08:00\". The planner keeps them for you.")
            return@DashCard
        }
        HBar(m.slotsKeptWeek.toFloat() / m.slotsDueWeek, null, c.accent, Modifier.fillMaxWidth())
        if (m.slotsMissedToday.isNotEmpty()) {
            Gap(VfSpace.xs)
            Text("Missed today: " + m.slotsMissedToday.joinToString(), style = Vf.type.bodySmall, color = c.warning)
        }
    }
}

/** A card contributed by another lane through [DashboardFeed] (health profile, money, guide). */
@Composable
private fun TileCard(t: DashboardTile, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    DashCard(t.title, t.value, modifier, onClick) {
        for (l in t.lines.take(4)) Text(l, style = Vf.type.bodySmall, color = if (t.attention) c.warning else c.textMuted)
    }
}
