package com.vaultflow.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.skills.SkillEngine
import com.vaultflow.shared.skills.SkillGuide
import com.vaultflow.shared.skills.SkillResult
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.skills.SkillsView
import com.vaultflow.shared.store.DbState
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
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.VfProgressBar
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

data class SkillsUiState(
    val loading: Boolean = true,
    val view: SkillsView = SkillsView(),
    val message: String? = null,
    val guide: String? = null,
    /** Event ids of the last owner action (Undo). */
    val lastEventIds: List<String> = emptyList(),
)

/**
 * Skills screen controller (shared by Desk and the phone "More" menu). Every action is an owner (USER) action that
 * goes through [SkillService] → `EventStore.append()`; the view is re-folded after each one. [onChanged] lets the
 * platform refresh the main UI (accepted plan blocks become tasks).
 */
class SkillsController(
    private val scope: CoroutineScope,
    private val ready: suspend () -> DbState.Ready,
    private val clockNowMs: () -> Long,
    private val phraser: LlmExecutor? = null,
    private val onChanged: () -> Unit = {},
) {
    private val _state = MutableStateFlow(SkillsUiState())
    val state: StateFlow<SkillsUiState> = _state.asStateFlow()
    private val mutex = Mutex()
    private var service: SkillService? = null

    private suspend fun svc(): SkillService = service ?: ready().let { SkillService(it.database, it.eventStore, clockNowMs) }.also { service = it }

    fun refresh() = run(null) { null }

    fun addSkill(name: String, area: String, level: Int) = run("Added") { it.addSkill(name, area, level) }
    fun setLevel(id: String, level: Int) = run(null) { it.setLevel(id, level) }
    fun remove(id: String) = run("Removed") { it.removeSkill(id) }
    fun logPractice(id: String, minutes: Int) = run("Logged $minutes min") { it.logPractice(id, minutes) }
    fun pickPreset(p: SkillTargetProfile) = run("Target: ${p.name}") { it.setTarget(p) }
    fun propose() = run("Draft ready: review and accept") { it.proposeWeek() }
    fun accept(id: String) = run("Accepted: practice tasks added to your list") { it.acceptDraft(id) }
    fun reject(id: String) = run("Draft rejected") { it.rejectDraft(id) }

    fun undoLast() {
        val ids = _state.value.lastEventIds
        if (ids.isEmpty()) return
        scope.launch {
            mutex.withLock {
                val n = svc().undo(ids)
                _state.value = _state.value.copy(view = svc().view(), lastEventIds = emptyList(), message = if (n > 0) "Undone" else "Nothing to undo")
            }
            onChanged()
        }
    }

    fun phraseGuide() {
        scope.launch {
            val facts = SkillGuide.facts(_state.value.view)
            _state.value = _state.value.copy(guide = SkillGuide.phrase(phraser, facts))
        }
    }

    fun dismissMessage() {
        _state.value = _state.value.copy(message = null)
    }

    private fun run(okMessage: String?, action: suspend (SkillService) -> SkillResult?) {
        scope.launch {
            var changed = false
            mutex.withLock {
                val s = runCatching { svc() }.getOrElse {
                    _state.value = _state.value.copy(loading = false, message = "Vault not open")
                    return@withLock
                }
                val r = runCatching { action(s) }.getOrElse { SkillResult.Invalid("failed") }
                val view = s.view()
                _state.value = when (r) {
                    null -> _state.value.copy(loading = false, view = view)
                    is SkillResult.Done -> { changed = true; _state.value.copy(loading = false, view = view, message = okMessage, lastEventIds = r.eventIds) }
                    is SkillResult.Invalid -> _state.value.copy(loading = false, view = view, message = "Not done: ${r.code}")
                }
            }
            if (changed) onChanged()
        }
    }
}

const val SKILLS_DESTINATION_ID = "skills"

/** The Skills destination for [VaultFlowApp]'s extra destinations (Desk sidebar, phone "More"). */
fun skillsDestination(controller: SkillsController, group: String? = "Library"): ExtraDestination = ExtraDestination(
    nav = NavItem(SKILLS_DESTINATION_ID, "Skills", VfIcons.Target, group = group),
    title = "Skills",
    subtitle = "What you're learning, how far you are from your target, and this week's practice",
) { SkillsScreen(controller) }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SkillsScreen(controller: SkillsController) {
    val ui by controller.state.collectAsState()
    LaunchedEffect(controller) { controller.refresh() }
    val v = ui.view
    val c = Vf.colors
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
        ui.message?.let { msg ->
            Banner(msg, tone = if (msg.startsWith("Not done")) Tone.WARNING else Tone.INFO) {
                if (ui.lastEventIds.isNotEmpty()) VfButton("Undo", { controller.undoLast() }, kind = ButtonKind.GHOST, compact = true)
                VfButton("OK", { controller.dismissMessage() }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        // ---- target + readiness ----
        SectionHeader("Your target", caption = if (v.target == null) "Pick one to see what to practise" else null)
        VfCard {
            v.target?.let { t ->
                VfProgressBar(
                    v.readinessPct / 100f,
                    title = t.name,
                    value = "${v.readinessPct}% ready",
                    description = "${t.name}: ${v.readinessPct}% ready, ${v.readiness4wAgoPct}% four weeks ago",
                )
                Text("${v.readiness4wAgoPct}% four weeks ago", style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs, bottom = VfSpace.s))
            }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (p in SkillEngine.PRESETS) VfChip(p.name, selected = v.target?.name == p.name, outlined = v.target?.name != p.name, onClick = { controller.pickPreset(p) })
            }
        }
        // ---- next 3 actions ----
        SectionHeader("Next steps")
        VfCard {
            if (v.nextActions.isEmpty()) Text(if (v.target == null) "Pick a target above, then plan your week." else "Plan your week to get practice slots.", style = Vf.type.bodySmall, color = c.textMuted)
            v.nextActions.forEachIndexed { i, a ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                Text("${i + 1}. $a", style = Vf.type.body, color = c.text)
            }
            Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton("Plan my week", { controller.propose() }, kind = ButtonKind.PRIMARY, compact = true, enabled = v.target != null && v.draft == null)
                VfButton("Coach me", { controller.phraseGuide() }, kind = ButtonKind.GHOST, compact = true)
            }
            ui.guide?.let { Text(it, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.s)) }
        }
        // ---- draft plan ----
        v.draft?.let { d ->
            SectionHeader("Practice plan draft", count = d.blocks.size, caption = "Nothing is added until you accept")
            VfCard {
                for (b in d.blocks) {
                    val hh = (b.startMin / 60).toString().padStart(2, '0')
                    val mm = (b.startMin % 60).toString().padStart(2, '0')
                    Text("${b.day} $hh:$mm · ${b.minutes} min · ${b.skill}: ${b.action}", style = Vf.type.bodySmall, color = c.text)
                }
                Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfButton("Accept", { controller.accept(d.id) }, kind = ButtonKind.PRIMARY, compact = true)
                    VfButton("Reject", { controller.reject(d.id) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
        // ---- gaps chart ----
        if (v.gaps.isNotEmpty()) {
            SectionHeader("Gaps to your target", count = v.gaps.count { it.gap > 0 })
            VfCard { SkillBars(v.gaps.map { Triple(it.skill, it.current, it.target) }) }
        }
        // ---- progress ----
        SectionHeader("Practice per week", caption = "Last 8 weeks")
        VfCard {
            if (v.weekly.sumOf { it.minutes } == 0) Text("No practice logged yet. Tap +30 min on a skill after you practise.", style = Vf.type.bodySmall, color = c.textMuted)
            else WeekBars(v.weekly.map { it.minutes })
        }
        // ---- skills list ----
        SectionHeader("My skills", count = v.skills.size)
        VfCard {
            if (v.skills.isEmpty()) EmptyState(EmptyArt.TARGET, "No skills yet", "Add one below and rate yourself from 0 (new) to 5 (expert).")
            v.skills.forEachIndexed { i, s ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                val ev = v.evidence[s.id]
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                        Text(s.name, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                        for (l in 0..5) VfChip(l.toString(), selected = s.level == l, onClick = { controller.setLevel(s.id, l) })
                    }
                    Text(
                        listOfNotNull(
                            s.area.takeIf { it.isNotBlank() },
                            ev?.let { "${it.totalMinutes} min total" },
                            ev?.repos?.takeIf { it.isNotEmpty() }?.let { "projects: " + it.joinToString(", ") },
                            ev?.goals?.takeIf { it.isNotEmpty() }?.let { "goals: " + it.joinToString(", ") },
                            ev?.lastPracticeAt?.let { "last practised " + HumanFormat.dayLabel(it) },
                        ).joinToString(" · "),
                        style = Vf.type.caption,
                        color = c.textFaint,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                        VfButton("+30 min", { controller.logPractice(s.id, 30) }, kind = ButtonKind.GHOST, compact = true)
                        VfButton("+60 min", { controller.logPractice(s.id, 60) }, kind = ButtonKind.GHOST, compact = true)
                        VfButton("Remove", { controller.remove(s.id) }, kind = ButtonKind.GHOST, compact = true)
                    }
                }
            }
            AddSkillForm { n, a, l -> controller.addSkill(n, a, l) }
        }
    }
}

@Composable
private fun AddSkillForm(onAdd: (String, String, Int) -> Unit) {
    var name by remember { mutableStateOf("") }
    var area by remember { mutableStateOf("") }
    var level by remember { mutableStateOf(1) }
    Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        VfTextField(name, { name = it }, "Skill (e.g. Jetpack Compose)")
        VfTextField(area, { area = it }, "Area (optional, e.g. android)")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            Text("Level", style = Vf.type.caption, color = Vf.colors.textMuted)
            for (l in 0..5) VfChip(l.toString(), selected = level == l, onClick = { level = l })
            VfButton("Add skill", {
                if (name.isNotBlank()) {
                    onAdd(name, area, level)
                    name = ""
                    area = ""
                }
            }, kind = ButtonKind.PRIMARY, compact = true, enabled = name.isNotBlank())
        }
    }
}

/** Horizontal bars: current level (accent) over target level (track), 0..5 scale. Drawn with Canvas. */
@Composable
private fun SkillBars(rows: List<Triple<String, Int, Int>>) {
    val c = Vf.colors
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        for ((name, cur, tgt) in rows) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = Vf.type.bodySmall, color = c.text, modifier = Modifier.width(170.dp), maxLines = 1)
                Canvas(Modifier.weight(1f).height(12.dp)) {
                    val unit = size.width / 5f
                    val r = CornerRadius(size.height / 2, size.height / 2)
                    drawRoundRect(c.border, size = Size(size.width, size.height), cornerRadius = r)
                    drawRoundRect(c.accentSoft, size = Size(unit * tgt, size.height), cornerRadius = r)
                    drawRoundRect(if (cur >= tgt) c.success else c.accent, size = Size(unit * cur.coerceAtMost(5), size.height), cornerRadius = r)
                    drawLine(c.text, Offset(unit * tgt, 0f), Offset(unit * tgt, size.height), strokeWidth = 2f)
                }
                Text(" $cur/$tgt", style = Vf.type.caption, color = c.textMuted, modifier = Modifier.width(44.dp))
            }
        }
    }
}

@Composable
private fun WeekBars(minutes: List<Int>) {
    val c = Vf.colors
    val max = (minutes.maxOrNull() ?: 0).coerceAtLeast(60)
    Canvas(Modifier.fillMaxWidth().height(64.dp)) {
        if (minutes.isEmpty()) return@Canvas
        val slot = size.width / minutes.size
        minutes.forEachIndexed { i, m ->
            val h = size.height * m / max
            drawRoundRect(c.accent, topLeft = Offset(i * slot + slot * 0.15f, size.height - h), size = Size(slot * 0.7f, h), cornerRadius = CornerRadius(4f, 4f))
        }
    }
    Text("${minutes.lastOrNull() ?: 0} min this week · ${minutes.sum()} min in 8 weeks", style = Vf.type.caption, color = c.textMuted)
}
