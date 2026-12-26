package com.vaultflow.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.skills.SkillEngine
import com.vaultflow.shared.skills.SkillGuide
import com.vaultflow.shared.skills.SkillResult
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.skills.SkillSignal
import com.vaultflow.shared.skills.SkillSource
import com.vaultflow.shared.skills.SkillStep
import com.vaultflow.shared.skills.SkillSuggestion
import com.vaultflow.shared.skills.SkillTrend
import com.vaultflow.shared.skills.SkillsView
import com.vaultflow.shared.skills.TargetKind
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.DashCardBox
import com.vaultflow.shared.ui.kit.DashCardTitle
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.StatTileData
import com.vaultflow.shared.ui.kit.StatTileRow
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfProgressBar
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.sqrt

data class SkillsUiState(
    val loading: Boolean = true,
    val view: SkillsView = SkillsView(),
    /** Result of the last owner action (shown in the owner's language); [messageArg] fills `{0}`. */
    val message: S? = null,
    val messageArg: String = "",
    val failed: Boolean = false,
    val guide: String? = null,
    /** Event ids of the last owner action (Undo). */
    val lastEventIds: List<String> = emptyList(),
    /** Clock of the view (relative "last practised" labels). */
    val nowMs: Long = 0L,
)

/** Everything the Skills screen can ask for (owner intents). The controller implements them; previews pass no-ops. */
interface SkillsActions {
    fun addSkill(name: String, area: String, level: Int) {}
    fun setLevel(id: String, level: Int) {}
    fun remove(id: String) {}
    fun logPractice(id: String, minutes: Int) {}
    fun setKeywords(id: String, words: String) {}
    fun addSuggested(key: String) {}
    fun hideSuggestion(key: String, name: String) {}
    fun setCustomTarget(name: String) {}
    fun pickPreset(p: SkillTargetProfile) {}
    fun propose() {}
    fun accept(id: String) {}
    fun reject(id: String) {}
    fun undoLast() {}
    fun phraseGuide() {}
    fun dismissMessage() {}
}

/**
 * Skills screen controller (shared by Desk and the phone Life tab). Every action is an owner (USER) action that goes
 * through [SkillService] → `EventStore.append()`; the view is re-computed after each one (skill.* fold + the
 * SkillSignals engine over the read models). [onChanged] lets the platform refresh the main UI (accepted plan
 * blocks become tasks).
 */
class SkillsController(
    private val scope: CoroutineScope,
    private val ready: suspend () -> DbState.Ready,
    private val clockNowMs: () -> Long,
    private val phraser: LlmExecutor? = null,
    private val onChanged: () -> Unit = {},
) : SkillsActions {
    private val _state = MutableStateFlow(SkillsUiState())
    val state: StateFlow<SkillsUiState> = _state.asStateFlow()
    private val mutex = Mutex()
    private var service: SkillService? = null

    private suspend fun svc(): SkillService = service ?: ready().let { SkillService(it.database, it.eventStore, clockNowMs) }.also { service = it }

    fun refresh() = run(null) { null }

    override fun addSkill(name: String, area: String, level: Int) = run(S.SK_MSG_ADDED, name.trim()) { it.addSkill(name, area, level) }
    override fun setLevel(id: String, level: Int) = run(null) { it.setLevel(id, level) }
    override fun remove(id: String) = run(S.SK_MSG_REMOVED) { it.removeSkill(id) }
    override fun logPractice(id: String, minutes: Int) = run(S.SK_MSG_LOGGED, minutes.toString()) { it.logPractice(id, minutes) }
    override fun setKeywords(id: String, words: String) = run(S.SK_MSG_SAVED) { it.setKeywords(id, words.split(',', ';')) }
    override fun addSuggested(key: String) = run(S.SK_MSG_ADDED, _state.value.view.suggestions.firstOrNull { it.key == key }?.name.orEmpty()) { it.addSuggested(key) }
    override fun hideSuggestion(key: String, name: String) = run(S.SK_MSG_HIDDEN, name) { it.hideSuggestion(key, name) }
    override fun setCustomTarget(name: String) = run(S.SK_MSG_TARGET) { it.setCustomTarget(name) }
    override fun pickPreset(p: SkillTargetProfile) = run(S.SK_MSG_TARGET) { it.setTarget(p) }
    override fun propose() = run(S.SK_MSG_DRAFT) { it.proposeWeek() }
    override fun accept(id: String) = run(S.SK_MSG_ACCEPTED) { it.acceptDraft(id) }
    override fun reject(id: String) = run(S.SK_MSG_REJECTED) { it.rejectDraft(id) }

    override fun undoLast() {
        val ids = _state.value.lastEventIds
        if (ids.isEmpty()) return
        scope.launch {
            mutex.withLock {
                val n = svc().undo(ids)
                _state.value = _state.value.copy(
                    view = svc().view(), nowMs = clockNowMs(), lastEventIds = emptyList(),
                    message = if (n > 0) S.SK_MSG_UNDONE else S.SK_MSG_NOT_DONE, messageArg = "", failed = n == 0,
                )
            }
            onChanged()
        }
    }

    override fun phraseGuide() {
        scope.launch {
            val facts = SkillGuide.facts(_state.value.view)
            _state.value = _state.value.copy(guide = SkillGuide.phrase(phraser, facts))
        }
    }

    override fun dismissMessage() {
        _state.value = _state.value.copy(message = null, messageArg = "", failed = false)
    }

    private fun run(okMessage: S?, arg: String = "", action: suspend (SkillService) -> SkillResult?) {
        scope.launch {
            var changed = false
            mutex.withLock {
                val s = runCatching { svc() }.getOrElse {
                    _state.value = _state.value.copy(loading = false, message = S.SK_MSG_NO_VAULT, failed = true)
                    return@withLock
                }
                val r = runCatching { action(s) }.getOrElse { SkillResult.Invalid("failed") }
                val now = clockNowMs()
                val view = s.view(now)
                _state.value = when (r) {
                    null -> _state.value.copy(loading = false, view = view, nowMs = now)
                    is SkillResult.Done -> {
                        changed = true
                        _state.value.copy(loading = false, view = view, nowMs = now, message = okMessage, messageArg = arg, failed = false, lastEventIds = r.eventIds)
                    }
                    is SkillResult.Invalid -> _state.value.copy(loading = false, view = view, nowMs = now, message = S.SK_MSG_NOT_DONE, messageArg = r.code, failed = true)
                }
            }
            if (changed) onChanged()
        }
    }
}

const val SKILLS_DESTINATION_ID = "skills"

/** The Skills destination for [VaultFlowApp]'s extra destinations (Desk sidebar / Life hub, phone Life tab). */
fun skillsDestination(controller: SkillsController, group: String? = "Library"): ExtraDestination = ExtraDestination(
    nav = NavItem(SKILLS_DESTINATION_ID, "Skills", VfIcons.Target, group = group),
    title = "Skills",
    subtitle = S.SK_SUBTITLE.en,
) { SkillsScreen(controller) }

/** A fixed-state Skills destination (selftest renders with synthetic data; no DB, every action a no-op). */
fun skillsPreviewDestination(ui: SkillsUiState, id: String = SKILLS_DESTINATION_ID, group: String? = "Library"): ExtraDestination = ExtraDestination(
    nav = NavItem(id, "Skills", VfIcons.Target, group = group),
    title = "Skills",
    subtitle = S.SK_SUBTITLE.en,
) { SkillsContent(ui, object : SkillsActions {}) }

@Composable
fun SkillsScreen(controller: SkillsController) {
    val ui by controller.state.collectAsState()
    LaunchedEffect(controller) { controller.refresh() }
    SkillsContent(ui, controller)
}

// ------------------------------------------------------------------------------------------------------------
// Stateless content
// ------------------------------------------------------------------------------------------------------------

/** True when there is nothing at all yet: no skills, no evidence, no target. */
private fun SkillsView.isBlank(): Boolean = skills.isEmpty() && signals.isEmpty() && suggestions.isEmpty() && target == null

@Composable
fun SkillsContent(ui: SkillsUiState, a: SkillsActions) {
    val v = ui.view
    var selected by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
        ui.message?.let { msg ->
            Banner(tr(msg, ui.messageArg).let { if (ui.failed && ui.messageArg.isNotBlank() && msg == S.SK_MSG_NOT_DONE) "$it (${ui.messageArg})" else it }, tone = if (ui.failed) Tone.WARNING else Tone.INFO) {
                if (ui.lastEventIds.isNotEmpty() && !ui.failed) VfButton(tr(S.C_UNDO), { a.undoLast() }, kind = ButtonKind.GHOST, compact = true)
                VfButton("OK", { a.dismissMessage() }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        if (ui.loading) return@Column // first fold still running: no flash of zeros
        if (v.isBlank()) {
            EmptySkills(a)
            return@Column
        }
        Bento(v)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 900.dp
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    Column(Modifier.weight(1.25f), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                        SkillMapCard(v, ui.nowMs, selected) { selected = if (selected == it) null else it }
                        if (v.suggestions.isNotEmpty()) SuggestionsCard(v.suggestions, a)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                        TargetCard(v, ui.guide, a)
                        NextStepsCard(v.steps)
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    SkillMapCard(v, ui.nowMs, selected) { selected = if (selected == it) null else it }
                    if (v.suggestions.isNotEmpty()) SuggestionsCard(v.suggestions, a)
                    NextStepsCard(v.steps)
                    TargetCard(v, ui.guide, a)
                }
            }
        }
        v.draft?.let { DraftCard(it, a) }
        MySkillsCard(v, ui.nowMs, selected, onSelect = { selected = if (selected == it) null else it }, a)
    }
}

// ---------- formatting ----------

@Composable
private fun dur(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0 -> tr(S.SK_DUR_M, m)
        m == 0 || h >= 10 -> tr(S.SK_DUR_H, h)
        else -> tr(S.SK_DUR_HM, h, m)
    }
}

/** Hours with one decimal for the bento ("4.5"), minutes below an hour. */
private fun hoursValue(minutes: Int): Pair<String, Boolean> =
    if (minutes < 60) minutes.toString() to false
    else ((minutes / 6) / 10.0).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } to true

@Composable
private fun why(s: SkillSuggestion): String {
    val parts = mutableListOf<String>()
    val m = s.minutes30d
    if (m > 0) parts += when (s.topSource) {
        SkillSource.WORK -> s.context?.let { tr(S.SK_WHY_WORK, dur(m), it) } ?: tr(S.SK_WHY_WORK_PLAIN, dur(m))
        SkillSource.TASK -> tr(S.SK_WHY_TASKS, dur(m))
        SkillSource.HABIT -> tr(S.SK_WHY_HABIT, dur(m))
        SkillSource.LOG, SkillSource.PRACTICE, null -> tr(S.SK_WHY_LOGGED, dur(m))
    }
    if (s.mentions > 0) parts += tr(S.SK_WHY_GOALS, s.mentions)
    return parts.joinToString(" · ")
}

@Composable
private fun stepText(s: SkillStep): String = when (s.kind) {
    SkillStep.Kind.REVIEW_DRAFT -> tr(S.SK_STEP_REVIEW, s.a)
    SkillStep.Kind.PRACTICE -> tr(S.SK_STEP_PRACTICE, s.skill, s.a)
    SkillStep.Kind.PRACTICE_STALE -> tr(S.SK_STEP_STALE, s.skill, s.a)
    SkillStep.Kind.ADD_TARGET_SKILL -> tr(S.SK_STEP_ADD_TARGET, s.skill, s.a)
    SkillStep.Kind.ADD_SUGGESTED -> tr(S.SK_STEP_ADD_SUGGESTED, s.skill, dur(s.a))
    SkillStep.Kind.SET_TARGET -> tr(S.SK_STEP_SET_TARGET)
    SkillStep.Kind.PLAN_WEEK -> tr(S.SK_STEP_PLAN)
    SkillStep.Kind.FIRST_SKILL -> tr(S.SK_STEP_FIRST)
    SkillStep.Kind.ALL_MET -> tr(S.SK_STEP_ALL_MET)
}

@Composable
private fun trendText(t: SkillTrend): String? = when (t) {
    SkillTrend.UP -> "↑ " + tr(S.SK_TREND_UP)
    SkillTrend.DOWN -> "↓ " + tr(S.SK_TREND_DOWN)
    SkillTrend.NEW -> tr(S.SK_TREND_NEW)
    SkillTrend.FLAT -> tr(S.SK_TREND_FLAT)
    SkillTrend.NONE -> null
}

/** Recency → 0.18..1 (today = 1, 30+ days or never = 0.18). */
private fun recency(lastAt: Long?, nowMs: Long): Float {
    if (lastAt == null || nowMs <= 0L) return 0.18f
    val days = ((nowMs - lastAt).coerceAtLeast(0L) / 86_400_000L).toFloat()
    return (1f - days / 30f).coerceIn(0.18f, 1f)
}

// ---------- sections ----------

@Composable
private fun EmptySkills(a: SkillsActions) {
    DashCardBox(Modifier.fillMaxWidth()) {
        EmptyState(EmptyArt.TARGET, tr(S.SK_EMPTY_TITLE), tr(S.SK_EMPTY_BODY))
        val how = listOf(VfIcons.Check to tr(S.SK_HOW_TASKS), VfIcons.Edit to tr(S.SK_HOW_LOGS), VfIcons.Command to tr(S.SK_HOW_WORK))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 560.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) { for ((i, t) in how) HowTile(i, t, Modifier.weight(1f)) }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) { for ((i, t) in how) HowTile(i, t, Modifier.fillMaxWidth()) }
            }
        }
        Gap(VfSpace.xl)
        AddSkillForm(a)
        Gap(VfSpace.l)
        CustomTargetForm(null, a)
    }
}

/** One "how skills appear" hint: icon chip + two lines of text on a sunken 20 dp tile. */
@Composable
private fun HowTile(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, modifier: Modifier) {
    val c = Vf.colors
    Row(
        modifier.clip(RoundedCornerShape(20.dp)).background(c.sunken).padding(VfSpace.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VfSpace.m),
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(c.accentSoft), contentAlignment = Alignment.Center) {
            androidx.compose.material3.Icon(icon, null, tint = c.accent, modifier = Modifier.size(18.dp))
        }
        Text(text, style = Vf.type.bodySmall, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Bento(v: SkillsView) {
    val (wk, isHours) = hoursValue(v.minutes7d)
    val unit = tr(if (isHours) S.SK_UNIT_H else S.SK_UNIT_MIN)
    val tiles = buildList {
        add(StatTileData("week", VfIcons.Clock, wk, unit, tr(S.SK_TILE_WEEK)))
        add(StatTileData("active", VfIcons.Sparkle, v.activeSkills.toString(), null, tr(S.SK_TILE_ACTIVE)))
        add(StatTileData("streak", VfIcons.Flag, v.streakDays.toString(), null, tr(S.SK_TILE_STREAK)))
        if (v.target != null) add(StatTileData("target", VfIcons.Target, "${v.readinessPct}%", null, tr(S.SK_TILE_TARGET)))
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 600.dp) {
            StatTileRow(tiles, minTile = 150.dp)
        } else {
            // Phone: one bento card, numbers in a 2 × 2 grid (four tall tiles would fill the whole screen).
            DashCardBox(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    for (pair in tiles.chunked(2)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                            for (t in pair) CompactStat(t, Modifier.weight(1f))
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactStat(t: StatTileData, modifier: Modifier) {
    val c = Vf.colors
    Column(modifier.semantics { contentDescription = "${t.label}: ${t.value}${t.unit?.let { " $it" } ?: ""}" }) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(t.value, style = Vf.type.headline.copy(fontWeight = FontWeight.Bold), color = c.text, maxLines = 1)
            t.unit?.let { Text(" $it", style = Vf.type.bodySmall, color = c.textMuted, maxLines = 1, modifier = Modifier.padding(bottom = 2.dp)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Icon(t.icon, null, tint = c.accent, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(VfSpace.xs))
            Text(t.label, style = Vf.type.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The skill map: one bubble per skill, area ∝ minutes in 30 days, lime intensity = how recently it was practised.
 * Suggested skills are dashed outlines (not yours until you add them). Tap a bubble to open its row below.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillMapCard(v: SkillsView, nowMs: Long, selected: String?, onSelect: (String) -> Unit) {
    val c = Vf.colors
    val tracked = v.signals.filter { it.tracked }
    val suggested = v.signals.filter { s -> !s.tracked && v.suggestions.any { it.key == s.key } }
    val all = (tracked + suggested)
    val max = all.maxOfOrNull { it.minutes30d }?.coerceAtLeast(60) ?: 60
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_MAP))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val biggest: Dp = if (maxWidth < 420.dp) 112.dp else 140.dp
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(VfSpace.s, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(VfSpace.s),
            ) {
                for (s in all.take(14)) {
                    val d = 60.dp + (biggest - 60.dp) * sqrt(s.minutes30d.toFloat() / max)
                    Bubble(s, d, recency(s.lastAt, nowMs), suggested = !s.tracked, selected = s.skillId != null && s.skillId == selected, modifier = Modifier.align(Alignment.CenterVertically)) {
                        s.skillId?.let(onSelect)
                    }
                }
            }
        }
        Gap(VfSpace.s)
        Text(tr(S.SK_MAP_LEGEND), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
    }
}

@Composable
private fun Bubble(s: SkillSignal, d: Dp, intensity: Float, suggested: Boolean, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    val fill = if (suggested) c.sunken else c.accent.copy(alpha = intensity)
    val strong = !suggested && intensity >= 0.6f
    val fg = if (strong) c.onAccent else c.text
    Box(
        modifier.size(d).clip(CircleShape).background(fill)
            .then(if (selected) Modifier.border(2.dp, c.text, CircleShape) else Modifier)
            .then(if (s.tracked) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics { contentDescription = "${s.name}: ${s.minutes30d} min in 30 days" },
        contentAlignment = Alignment.Center,
    ) {
        if (suggested) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(c.accent, radius = size.minDimension / 2 - 1.5f, style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = VfSpace.s)) {
            Text(
                s.name, style = (if (d >= 96.dp) Vf.type.bodyStrong else Vf.type.caption).copy(fontWeight = FontWeight.SemiBold),
                color = if (suggested) c.textMuted else fg, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
            if (s.minutes30d > 0) Text(dur(s.minutes30d), style = Vf.type.caption, color = if (suggested) c.textFaint else if (strong) c.onAccent.copy(alpha = 0.75f) else c.textMuted, maxLines = 1)
        }
    }
}

@Composable
private fun SuggestionsCard(list: List<SkillSuggestion>, a: SkillsActions) {
    val c = Vf.colors
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_SUGGESTED))
        Text(tr(S.SK_SUGGESTED_CAP), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(bottom = VfSpace.s))
        list.forEachIndexed { i, s ->
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(c.accent.copy(alpha = (0.3f + s.confidence.toFloat() * 0.7f).coerceAtMost(1f))))
                Column(Modifier.weight(1f)) {
                    Text(s.name, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(why(s), style = Vf.type.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                VfButton(tr(S.SK_ADD), { a.addSuggested(s.key) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Plus, compact = true)
                VfButton(tr(S.SK_HIDE), { a.hideSuggestion(s.key, s.name) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

@Composable
private fun NextStepsCard(steps: List<SkillStep>) {
    val c = Vf.colors
    if (steps.isEmpty()) return
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_NEXT))
        steps.forEachIndexed { i, s ->
            Row(Modifier.padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(26.dp).clip(CircleShape).background(if (i == 0) c.accent else c.sunken), contentAlignment = Alignment.Center) {
                    Text("${i + 1}", style = Vf.type.label.copy(fontWeight = FontWeight.Bold), color = if (i == 0) c.onAccent else c.textMuted)
                }
                Spacer(Modifier.width(VfSpace.m))
                Text(stepText(s), style = Vf.type.body, color = c.text, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun TargetCard(v: SkillsView, guide: String?, a: SkillsActions) {
    val c = Vf.colors
    val dyn = v.dynamicTarget
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_TARGET))
        if (dyn == null) {
            Text(tr(S.SK_TARGET_NONE), style = Vf.type.bodySmall, color = c.textMuted)
        } else {
            val name = when (dyn.kind) {
                TargetKind.CUSTOM -> dyn.profile.name
                TargetKind.GOALS -> tr(S.SK_TARGET_GOALS)
                TargetKind.NEXT_LEVEL -> tr(S.SK_TARGET_NEXT)
            }
            Text(name, style = Vf.type.headline, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val src = when (dyn.kind) {
                TargetKind.CUSTOM -> tr(S.SK_TARGET_OWN)
                else -> dyn.fromGoals.firstOrNull()?.let { tr(S.SK_TARGET_FROM, it) }
            }
            src?.let { Text(it, style = Vf.type.caption, color = c.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            Gap(VfSpace.m)
            VfProgressBar(v.readinessPct / 100f, title = tr(S.SK_TARGET_BUDGET, dur(dyn.profile.weeklyMinutes)), value = tr(S.SK_TARGET_READY, v.readinessPct), height = 10.dp)
            if (v.gaps.isNotEmpty()) {
                Gap(VfSpace.m)
                LevelBars(v.gaps.take(6).map { Triple(it.skill, it.current, it.target) })
            }
            Gap(VfSpace.m)
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton(tr(S.SK_PLAN_WEEK), { a.propose() }, kind = ButtonKind.PRIMARY, compact = true, enabled = v.draft == null && v.gaps.any { it.gap > 0 })
                VfButton(tr(S.SK_COACH), { a.phraseGuide() }, kind = ButtonKind.GHOST, compact = true)
            }
            guide?.let { Text(it, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.s)) }
        }
        Gap(VfSpace.m)
        VfDivider()
        Gap(VfSpace.m)
        CustomTargetForm(v.customTarget, a)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomTargetForm(custom: SkillTargetProfile?, a: SkillsActions) {
    val c = Vf.colors
    var text by remember(custom?.name) { mutableStateOf(custom?.name.orEmpty()) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        VfTextField(text, { text = it }, tr(S.SK_TARGET_TYPE), modifier = Modifier.weight(1f), onSubmit = { if (text.isNotBlank()) a.setCustomTarget(text) })
        VfButton(tr(S.SK_TARGET_SET), { a.setCustomTarget(text) }, kind = ButtonKind.SECONDARY, compact = true, enabled = text.isNotBlank() && text.trim() != custom?.name)
    }
    Gap(VfSpace.s)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(tr(S.SK_TARGET_IDEAS), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(end = VfSpace.xs))
        for (p in SkillEngine.PRESETS) VfChip(p.name, outlined = true, onClick = { text = p.name })
        if (custom != null) VfChip(tr(S.SK_TARGET_CLEAR), icon = VfIcons.Undo, outlined = true, onClick = { a.setCustomTarget("") })
    }
}

@Composable
private fun DraftCard(d: com.vaultflow.shared.skills.SkillPlanDraft, a: SkillsActions) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_DRAFT))
        Text(tr(S.SK_DRAFT_CAP), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(bottom = VfSpace.s))
        for (b in d.blocks) {
            val hh = (b.startMin / 60).toString().padStart(2, '0')
            val mm = (b.startMin % 60).toString().padStart(2, '0')
            val dayLabel = runCatching { kotlinx.datetime.LocalDate.parse(b.day) }.getOrNull()?.let {
                com.vaultflow.shared.ui.i18n.VfStrings.weekdaysShort(lang)[it.dayOfWeek.ordinal] + " " + it.day
            } ?: b.day
            Row(Modifier.padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Text("$dayLabel  $hh:$mm", style = Vf.type.label, color = c.textMuted, modifier = Modifier.width(96.dp), maxLines = 1)
                Text(b.skill, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tr(S.SK_DUR_M, b.minutes), style = Vf.type.caption, color = c.textFaint)
            }
        }
        Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.SK_ACCEPT), { a.accept(d.id) }, kind = ButtonKind.PRIMARY, compact = true, icon = VfIcons.Check)
            VfButton(tr(S.SK_REJECT), { a.reject(d.id) }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}

@Composable
private fun MySkillsCard(v: SkillsView, nowMs: Long, selected: String?, onSelect: (String) -> Unit, a: SkillsActions) {
    val c = Vf.colors
    DashCardBox(Modifier.fillMaxWidth()) {
        DashCardTitle(tr(S.SK_MY_SKILLS) + if (v.skills.isNotEmpty()) "  ${v.skills.size}" else "")
        val rows = v.skills.sortedWith(compareByDescending<com.vaultflow.shared.skills.SkillRow> { v.signalFor(it.id)?.minutes30d ?: 0 }.thenBy { it.name.lowercase() })
        rows.forEachIndexed { i, s ->
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
            SkillRowView(s, v.signalFor(s.id), nowMs, open = selected == s.id, onClick = { onSelect(s.id) }, a = a)
        }
        if (rows.isNotEmpty()) Gap(VfSpace.m)
        AddSkillForm(a)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillRowView(s: com.vaultflow.shared.skills.SkillRow, sig: SkillSignal?, nowMs: Long, open: Boolean, onClick: () -> Unit, a: SkillsActions) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    val level = maxOf(s.level, sig?.evidenceLevel ?: 0)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick).padding(vertical = VfSpace.xs)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < 460.dp
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                Column(Modifier.weight(1f)) {
                    Text(s.name, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val last = sig?.lastAt?.let { tr(S.SK_LAST, HumanFormat.relativeDay(it, nowMs, lang)) } ?: tr(S.SK_NEVER)
                    Text(listOfNotNull(last, sig?.let { trendText(it.trend) }).joinToString(" · "), style = Vf.type.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (narrow) {
                        Gap(VfSpace.xs)
                        WeekSpark(sig?.weeks ?: List(8) { 0 }, Modifier.width(120.dp).height(22.dp))
                    }
                }
                if (!narrow) WeekSpark(sig?.weeks ?: List(8) { 0 }, Modifier.width(132.dp).height(26.dp))
                Column(horizontalAlignment = Alignment.End) {
                    LevelDots(level)
                    Text(dur(sig?.minutes30d ?: 0), style = Vf.type.caption, color = c.textFaint, maxLines = 1)
                }
            }
        }
        if (open) {
            Gap(VfSpace.s)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                Text(tr(S.SK_LEVEL, ""), style = Vf.type.caption, color = c.textMuted)
                for (l in 0..5) VfChip(l.toString(), selected = s.level == l, onClick = { a.setLevel(s.id, l) })
                VfButton(tr(S.SK_PLUS_MIN, 30), { a.logPractice(s.id, 30) }, kind = ButtonKind.SECONDARY, compact = true)
                VfButton(tr(S.SK_PLUS_MIN, 60), { a.logPractice(s.id, 60) }, kind = ButtonKind.SECONDARY, compact = true)
                VfButton(tr(S.SK_REMOVE), { a.remove(s.id) }, kind = ButtonKind.GHOST, compact = true)
            }
            var words by remember(s.id, s.keywords) { mutableStateOf(s.keywords.joinToString(", ")) }
            Gap(VfSpace.s)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfTextField(words, { words = it }, tr(S.SK_WORDS), modifier = Modifier.weight(1f), label = tr(S.SK_WORDS))
                VfButton(tr(S.SK_SAVE), { a.setKeywords(s.id, words) }, kind = ButtonKind.SECONDARY, compact = true, enabled = words != s.keywords.joinToString(", "))
            }
        }
    }
}

/** 0..5 as five small dots (filled = reached). */
@Composable
private fun LevelDots(level: Int) {
    val c = Vf.colors
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.semantics { contentDescription = "Level $level of 5" }) {
        for (i in 1..5) Box(Modifier.size(8.dp).clip(CircleShape).background(if (i <= level) c.accent else c.sunken))
    }
}

/** 8 weekly bars, oldest first; the newest bar is the solid accent. */
@Composable
private fun WeekSpark(weeks: List<Int>, modifier: Modifier) {
    val c = Vf.colors
    val max = (weeks.maxOrNull() ?: 0).coerceAtLeast(30)
    Canvas(modifier.semantics { contentDescription = "Last 8 weeks: " + weeks.joinToString(", ") { "$it min" } }) {
        if (weeks.isEmpty()) return@Canvas
        val slot = size.width / weeks.size
        val bw = slot * 0.62f
        val r = CornerRadius(bw / 2, bw / 2)
        weeks.forEachIndexed { i, m ->
            val x = i * slot + (slot - bw) / 2
            val h = if (m <= 0) bw else (size.height * m / max).coerceAtLeast(bw)
            val col = when {
                m <= 0 -> c.sunken
                i == weeks.lastIndex -> c.accent
                else -> c.accent.copy(alpha = 0.35f + 0.5f * i / weeks.size)
            }
            drawRoundRect(col, Offset(x, size.height - h), Size(bw, h), r)
        }
    }
}

/** Horizontal bars: current level (accent) over target level (soft), 0..5 scale, target tick. */
@Composable
private fun LevelBars(rows: List<Triple<String, Int, Int>>) {
    val c = Vf.colors
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        for ((name, cur, tgt) in rows) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = Vf.type.bodySmall, color = c.text, modifier = Modifier.widthIn(min = 96.dp, max = 160.dp).width(140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Canvas(Modifier.weight(1f).height(10.dp)) {
                    val unit = size.width / 5f
                    val r = CornerRadius(size.height / 2, size.height / 2)
                    drawRoundRect(c.sunken, size = Size(size.width, size.height), cornerRadius = r)
                    drawRoundRect(c.accentSoft, size = Size(unit * tgt, size.height), cornerRadius = r)
                    if (cur > 0) drawRoundRect(c.accent, size = Size(unit * cur.coerceAtMost(5), size.height), cornerRadius = r)
                    drawLine(c.text, Offset(unit * tgt, -2f), Offset(unit * tgt, size.height + 2f), strokeWidth = 2f)
                }
                Text("$cur/$tgt", style = Vf.type.caption, color = c.textMuted, modifier = Modifier.width(40.dp), textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
private fun AddSkillForm(a: SkillsActions) {
    var name by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        VfTextField(name, { name = it }, tr(S.SK_ADD_NAME), modifier = Modifier.weight(1f), leadingIcon = VfIcons.Plus, onSubmit = {
            if (name.isNotBlank()) { a.addSkill(name, "", 1); name = "" }
        })
        VfButton(tr(S.SK_ADD_SKILL), {
            if (name.isNotBlank()) { a.addSkill(name, "", 1); name = "" }
        }, kind = ButtonKind.PRIMARY, compact = true, enabled = name.isNotBlank())
    }
}
