package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.rules.RuleActions
import com.vaultflow.shared.rules.RuleDevices
import com.vaultflow.shared.rules.RuleDryRun
import com.vaultflow.shared.rules.RuleEditResult
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RuleSignal
import com.vaultflow.shared.rules.RuleTemplates
import com.vaultflow.shared.rules.RuleView
import com.vaultflow.shared.rules.RuleWords
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.rules.UserRuleCompiler
import com.vaultflow.shared.rules.UserRuleService
import com.vaultflow.shared.rules.RuleValidator
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.SkeletonRows
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfProgressBar
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The builder's working copy ([editingId] null = a new rule). */
data class RuleDraft(val spec: RuleSpec, val editingId: String? = null, val error: String? = null, val test: RuleDryRun? = null)

data class RulesUiState(
    val loading: Boolean = true,
    val rules: List<RuleView> = emptyList(),
    val cards: List<RuleNudge> = emptyList(),
    val nudgesToday: Int = 0,
    val maxPerDay: Int = 3,
    /** "phone" or "desk": where this screen runs (new rules default to it). */
    val device: String = RuleDevices.PHONE,
    val draft: RuleDraft? = null,
    /** Rule id → its last "Test" result (nothing written). */
    val tests: Map<String, RuleDryRun> = emptyMap(),
    val message: S? = null,
    val lastEventIds: List<String> = emptyList(),
    /** Wall clock of the last load (relative "today 6:00 PM" labels). */
    val nowMs: Long = 0L,
)

/**
 * Rules screen controller (Desk + phone). Owner edits → [UserRuleService] → `rule.*` events (USER, undoable);
 * shipped rules keep the device-local "stop suggesting" switch. Test = [RulesEngine.dryRun] (reads only).
 */
class RulesController(
    private val scope: CoroutineScope,
    private val ready: suspend () -> DbState.Ready,
    private val engine: suspend () -> RulesEngine?,
    private val clockNowMs: () -> Long,
    private val device: String,
    private val onChanged: () -> Unit = {},
) {
    private val _state = MutableStateFlow(RulesUiState(device = device))
    val state: StateFlow<RulesUiState> = _state.asStateFlow()
    private val mutex = Mutex()
    private var service: UserRuleService? = null

    private suspend fun svc(): UserRuleService = service ?: ready().let { UserRuleService(it.database, it.eventStore, clockNowMs) }.also { service = it }

    fun refresh() = launch { reload() }

    private suspend fun reload() {
        val e = runCatching { engine() }.getOrNull()
        val now = clockNowMs()
        val views = e?.let { runCatching { it.views(now) }.getOrNull() } ?: runCatching {
            svc().list().map { u -> RuleView(u.id, u.spec.title, false, null, 0, isUser = true, enabled = u.enabled, spec = u.spec, runsHere = u.spec.runsOn == device) }
        }.getOrDefault(emptyList())
        _state.value = _state.value.copy(
            loading = false,
            rules = views,
            cards = e?.let { runCatching { it.cards(now) }.getOrNull() }.orEmpty(),
            nudgesToday = e?.let { runCatching { it.nudgesToday(now) }.getOrNull() } ?: 0,
            nowMs = now,
        )
    }

    fun setMaxPerDay(max: Int) {
        _state.value = _state.value.copy(maxPerDay = max)
    }

    fun newRule(templateId: String? = null) {
        val spec = templateId?.let { RuleTemplates.of(it)?.spec?.invoke(device) }
            ?: RuleSpec(title = "", whenKind = UserRuleCompiler.WHEN_TIME, atMin = 18 * 60, action = RuleActions.REMIND, text = "", runsOn = device)
        _state.value = _state.value.copy(draft = RuleDraft(spec), message = null)
    }

    fun edit(ruleId: String) {
        val v = _state.value.rules.firstOrNull { it.id == ruleId }?.spec ?: return
        _state.value = _state.value.copy(draft = RuleDraft(v, editingId = ruleId), message = null)
    }

    fun updateDraft(spec: RuleSpec) {
        val d = _state.value.draft ?: return
        // A laptop-only signal always runs on the laptop.
        val fixed = if (RuleSignal.of(spec.whenKind)?.device == RuleDevices.DESK) spec.copy(runsOn = RuleDevices.DESK) else spec
        _state.value = _state.value.copy(draft = d.copy(spec = fixed, error = null, test = null))
    }

    fun cancelDraft() {
        _state.value = _state.value.copy(draft = null)
    }

    fun testDraft() = launch {
        val d = _state.value.draft ?: return@launch
        val err = RuleValidator.check(UserRuleService.normalize(d.spec))
        if (err != null) {
            _state.value = _state.value.copy(draft = d.copy(error = err))
            return@launch
        }
        val r = runCatching { engine()?.dryRunSpec(d.spec, clockNowMs()) }.getOrNull()
        _state.value = _state.value.copy(draft = _state.value.draft?.copy(test = r))
    }

    fun saveDraft() = launch {
        val d = _state.value.draft ?: return@launch
        val r = runCatching { if (d.editingId == null) svc().create(d.spec) else svc().update(d.editingId, d.spec) }.getOrElse { RuleEditResult.Invalid("not_saved") }
        when (r) {
            is RuleEditResult.Done -> {
                _state.value = _state.value.copy(draft = null, message = if (d.editingId == null) S.RULE_SAVED else S.RULE_UPDATED, lastEventIds = r.eventIds)
                reload()
                onChanged()
            }
            is RuleEditResult.Invalid -> if (r.code == "unchanged") {
                _state.value = _state.value.copy(draft = null)
            } else {
                _state.value = _state.value.copy(draft = d.copy(error = r.code))
            }
        }
    }

    fun setEnabled(view: RuleView, on: Boolean) = launch {
        if (view.isUser) {
            val r = runCatching { svc().setEnabled(view.id, on) }.getOrNull()
            if (r is RuleEditResult.Done) _state.value = _state.value.copy(lastEventIds = r.eventIds, message = null)
        } else {
            runCatching { engine()?.let { if (on) it.unmute(view.id) else it.mute(view.id, clockNowMs()) } }
        }
        reload()
        onChanged()
    }

    fun delete(ruleId: String) = launch {
        val r = runCatching { svc().delete(ruleId) }.getOrNull()
        if (r is RuleEditResult.Done) _state.value = _state.value.copy(message = S.RULE_DELETED_MSG, lastEventIds = r.eventIds, tests = _state.value.tests - ruleId)
        reload()
        onChanged()
    }

    fun test(ruleId: String) = launch {
        val r = runCatching { engine()?.dryRun(ruleId, clockNowMs()) }.getOrNull() ?: return@launch
        _state.value = _state.value.copy(tests = _state.value.tests + (ruleId to r))
    }

    fun undoLast() = launch {
        val ids = _state.value.lastEventIds
        if (ids.isEmpty()) return@launch
        runCatching { svc().undo(ids) }
        _state.value = _state.value.copy(lastEventIds = emptyList(), message = null)
        reload()
        onChanged()
    }

    fun dismissMessage() {
        _state.value = _state.value.copy(message = null)
    }

    fun dismissCard(nudgeId: String) = launch {
        runCatching { engine()?.dismissCard(nudgeId, clockNowMs()) }
        reload()
    }

    fun stopSuggesting(ruleId: String) = launch {
        runCatching { engine()?.mute(ruleId, clockNowMs()) }
        reload()
    }

    private fun launch(block: suspend () -> Unit) {
        scope.launch { mutex.withLock { block() } }
    }
}

const val RULES_DESTINATION_ID = "rules"

/** The Rules destination (Desk More hub keeps its own id; the phone uses [RULES_DESTINATION_ID] under More). */
fun rulesDestination(controller: RulesController, id: String = RULES_DESTINATION_ID, group: String? = null): ExtraDestination = ExtraDestination(
    nav = NavItem(id, "Rules", VfIcons.Flag, group = group),
    title = "Rules",
    subtitle = "When something happens, Saathi reminds you or suggests a step",
) {
    LaunchedEffect(controller) { controller.refresh() }
    val ui by controller.state.collectAsState()
    RulesScreen(ui, controller)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RulesScreen(ui: RulesUiState, controller: RulesController?) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    val now = ui.nowMs
    Column(Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
        ui.message?.let { m ->
            Banner(tr(m), tone = Tone.INFO) {
                if (ui.lastEventIds.isNotEmpty()) VfButton(tr(S.C_UNDO), { controller?.undoLast() }, kind = ButtonKind.GHOST, compact = true)
                VfButton(tr(S.C_OK), { controller?.dismissMessage() }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        // Budget: today's suggestions as a bar.
        VfCard(Modifier.padding(top = VfSpace.s)) {
            val max = ui.maxPerDay.coerceAtLeast(1)
            VfProgressBar((ui.nudgesToday.toFloat() / max).coerceIn(0f, 1f), title = tr(S.RULE_BUDGET), value = tr(S.RULE_BUDGET_VAL, ui.nudgesToday, ui.maxPerDay))
            Text(tr(S.RULE_BUDGET_NOTE, ui.maxPerDay), style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.s))
        }
        // Builder (open) or quick starts.
        val draft = ui.draft
        if (draft != null) {
            SectionHeader(if (draft.editingId == null) tr(S.RULE_NEW) else tr(S.RULE_EDIT))
            RuleBuilder(draft, ui.device, lang, controller)
        } else {
            SectionHeader(tr(S.RULE_TEMPLATES), action = { VfButton(tr(S.RULE_NEW), { controller?.newRule() }, kind = ButtonKind.PRIMARY, icon = VfIcons.Plus, compact = true) })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                for (t in RuleTemplates.ALL) VfChip(RuleWords.templateLabel(t.id, lang), outlined = true, icon = VfIcons.Plus, onClick = { controller?.newRule(t.id) })
            }
        }
        // Owner rules.
        val mine = ui.rules.filter { it.isUser }
        SectionHeader(tr(S.RULE_MINE), count = mine.size.takeIf { it > 0 })
        when {
            ui.loading -> SkeletonRows(2)
            mine.isEmpty() -> VfCard { EmptyState(EmptyArt.TARGET, tr(S.RULE_EMPTY_T), tr(S.RULE_EMPTY_B)) }
            else -> Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                for (r in mine) RuleCard(r, ui.tests[r.id], lang, now, controller)
            }
        }
        // Today's suggestions (cards from rules).
        if (ui.cards.isNotEmpty()) {
            SectionHeader(tr(S.RULE_TODAY), count = ui.cards.size)
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                for (n in ui.cards) VfCard {
                    Text(n.title, style = Vf.type.bodyStrong, color = c.text)
                    if (n.text.isNotBlank()) Text(n.text, style = Vf.type.bodySmall, color = c.textMuted)
                    Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        VfButton(tr(S.C_DISMISS), { controller?.dismissCard(n.nudgeId) }, kind = ButtonKind.SECONDARY, compact = true)
                        VfButton(tr(S.RULE_STOP), { controller?.stopSuggesting(n.ruleId) }, kind = ButtonKind.GHOST, compact = true)
                    }
                }
            }
        }
        // Shipped rules: the device-local On / Off ("stop suggesting this").
        val builtIn = ui.rules.filter { !it.isUser }
        if (builtIn.isNotEmpty()) {
            SectionHeader(tr(S.RULE_BUILT_IN), count = builtIn.size)
            VfCard {
                builtIn.forEachIndexed { i, r ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.title, style = Vf.type.body, color = c.text)
                            Text(firedLine(r, lang, now), style = Vf.type.caption, color = c.textFaint)
                        }
                        Segmented(listOf(true to tr(S.RULE_ON), false to tr(S.RULE_OFF)), !r.muted, { controller?.setEnabled(r, it) }, description = r.title)
                    }
                }
            }
        }
    }
}

/** "Fired 3× this week · last today 6:00 PM" / "Hasn't fired yet". */
fun firedLine(r: RuleView, lang: UiLang, nowMs: Long): String {
    val last = r.lastFiredAt ?: return com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_NEVER, lang)
    val week = com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_FIRED_WEEK, lang, r.firesThisWeek)
    return "$week · ${com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_LAST, lang, HumanFormat.friendlyInline(last, nowMs, lang))}"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(r: RuleView, test: RuleDryRun?, lang: UiLang, now: Long, controller: RulesController?) {
    val c = Vf.colors
    val spec = r.spec ?: return
    VfCard {
        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(if (r.enabled) c.accentSoft else c.sunken), contentAlignment = Alignment.Center) {
                Icon(if (RuleSignal.of(spec.whenKind) == null) VfIcons.Clock else VfIcons.Flag, null, tint = if (r.enabled) c.accent else c.textFaint, modifier = Modifier.size(VfSize.iconM))
            }
            Column(Modifier.weight(1f).padding(horizontal = VfSpace.m)) {
                Text(r.title, style = Vf.type.bodyStrong, color = if (r.enabled) c.text else c.textMuted)
                Text(RuleWords.summary(spec, lang), style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xxs))
                val status = buildList {
                    add(firedLine(r, lang, now))
                    if (!r.runsHere) add(com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_OTHER_DEVICE, lang, RuleWords.deviceLabel(spec.runsOn, lang).let { if (lang == UiLang.EN) it.lowercase() else it }))
                }.joinToString(" · ")
                Text(status, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
            }
            Segmented(listOf(true to tr(S.RULE_ON), false to tr(S.RULE_OFF)), r.enabled, { controller?.setEnabled(r, it) }, description = r.title)
        }
        test?.let { DryRunBox(it, lang) }
        FlowRow(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.RULE_TEST), { controller?.test(r.id) }, kind = ButtonKind.SECONDARY, icon = VfIcons.Play, compact = true)
            VfButton(tr(S.RULE_EDIT), { controller?.edit(r.id) }, kind = ButtonKind.GHOST, icon = VfIcons.Edit, compact = true)
            VfButton(tr(S.RULE_DELETE), { controller?.delete(r.id) }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}

@Composable
private fun DryRunBox(t: RuleDryRun, lang: UiLang) {
    val c = Vf.colors
    val tone = if (t.wouldAct) Tone.SUCCESS else Tone.NEUTRAL
    val what = buildString {
        append(RuleWords.actionLabel(t.action, lang))
        if (t.text.isNotBlank()) append(": “").append(t.text).append("”")
    }
    val headline = if (t.wouldAct) com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_DRY_YES, lang, what)
    else com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_DRY_NO, lang) + ", " +
        com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_DRY_BECAUSE, lang, t.blockers.joinToString(", ") { RuleWords.blockerLabel(it, lang) })
    Banner(headline, Modifier.padding(top = VfSpace.s), tone = if (tone == Tone.SUCCESS) Tone.SUCCESS else Tone.INFO, icon = VfIcons.Play)
    if (t.facts.isNotEmpty()) {
        Column(Modifier.padding(top = VfSpace.xs, start = VfSpace.xs)) {
            for ((k, v) in t.facts) Text("${RuleWords.factLabel(k, lang)}: ${v ?: com.vaultflow.shared.ui.i18n.VfStrings.get(S.RULE_DRY_NODATA, lang)}", style = Vf.type.caption, color = c.textMuted)
            Text(tr(S.RULE_DRY_SAFE), style = Vf.type.caption, color = c.textFaint)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleBuilder(d: RuleDraft, device: String, lang: UiLang, controller: RulesController?) {
    val c = Vf.colors
    val s = d.spec
    val sig = RuleSignal.of(s.whenKind)
    VfCard(raised = true) {
        VfTextField(s.title, { controller?.updateDraft(s.copy(title = it.take(60))) }, placeholder = tr(S.RULE_NAME), label = tr(S.RULE_NAME))
        // WHEN
        BuilderLabel(tr(S.RULE_WHEN))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (k in RuleWords.WHEN_KINDS) {
                val ks = RuleSignal.of(k)
                VfChip(RuleWords.whenLabel(k, lang), selected = s.whenKind == k, outlined = s.whenKind != k, onClick = {
                    controller?.updateDraft(s.copy(whenKind = k, threshold = ks?.defaultThreshold ?: 0))
                })
            }
        }
        if (sig == null) {
            Row(Modifier.padding(top = VfSpace.s), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Stepper(RuleWords.hhmm(s.atMin), onMinus = { controller?.updateDraft(s.copy(atMin = (s.atMin - 15 + 1440) % 1440)) }, onPlus = { controller?.updateDraft(s.copy(atMin = (s.atMin + 15) % 1440)) }, label = tr(S.RULE_AT))
            }
            BuilderLabel(tr(S.RULE_AND))
            Segmented(RuleWords.DAY_PRESETS.map { it.first to tr(it.second) }, RuleWords.DAY_PRESETS.firstOrNull { it.first == s.days }?.first, { controller?.updateDraft(s.copy(days = it)) })
        } else {
            val step = RuleWords.thresholdStep(sig)
            Row(Modifier.padding(top = VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
                Stepper(
                    RuleWords.thresholdLabel(sig, s.threshold, lang),
                    onMinus = { controller?.updateDraft(s.copy(threshold = (s.threshold - step).coerceIn(sig.min, sig.max))) },
                    onPlus = { controller?.updateDraft(s.copy(threshold = (s.threshold + step).coerceIn(sig.min, sig.max))) },
                    label = tr(S.RULE_THRESHOLD),
                )
            }
            BuilderLabel(tr(S.RULE_AND))
            val win = RuleWords.WINDOW_PRESETS.firstOrNull { it.first == s.fromMin && it.second == s.toMin }
            Segmented(RuleWords.WINDOW_PRESETS.map { (it.first to it.second) to tr(it.third) }, win?.let { it.first to it.second }, { (f, t) -> controller?.updateDraft(s.copy(fromMin = f, toMin = t)) })
        }
        // THEN
        BuilderLabel(tr(S.RULE_THEN))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (a in RuleActions.ALL) VfChip(RuleWords.actionLabel(a, lang), selected = s.action == a, outlined = s.action != a, onClick = { controller?.updateDraft(s.copy(action = a)) })
        }
        VfTextField(s.text, { controller?.updateDraft(s.copy(text = it.take(120))) }, placeholder = RuleWords.textLabel(s.action, lang), label = RuleWords.textLabel(s.action, lang), modifier = Modifier.padding(top = VfSpace.s))
        // AT MOST + RUNS ON
        FlowRow(Modifier.padding(top = VfSpace.xs), horizontalArrangement = Arrangement.spacedBy(VfSpace.xl), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            Column {
                BuilderLabel(tr(S.RULE_HOW_OFTEN))
                Segmented(RuleWords.COOLDOWNS.map { it.first to tr(it.second) }, s.cooldownMin, { controller?.updateDraft(s.copy(cooldownMin = it)) })
            }
            Column {
                BuilderLabel(tr(S.RULE_WHERE))
                val fixed = sig?.device == RuleDevices.DESK
                Segmented(
                    (if (fixed) listOf(RuleDevices.DESK) else listOf(RuleDevices.PHONE, RuleDevices.DESK)).map { it to RuleWords.deviceLabel(it, lang) },
                    s.runsOn, { controller?.updateDraft(s.copy(runsOn = it)) },
                )
            }
        }
        // Plain-words preview + test + save.
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        Text(RuleWords.summary(s, lang), style = Vf.type.body, color = c.text)
        d.error?.let { Banner(RuleWords.errorLabel(it, lang), Modifier.padding(top = VfSpace.s), tone = Tone.WARNING) }
        d.test?.let { DryRunBox(it, lang) }
        Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(tr(S.RULE_SAVE), { controller?.saveDraft() }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, compact = true)
            VfButton(tr(S.RULE_TEST), { controller?.testDraft() }, kind = ButtonKind.SECONDARY, icon = VfIcons.Play, compact = true)
            VfButton(tr(S.C_CANCEL), { controller?.cancelDraft() }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}

@Composable
private fun BuilderLabel(text: String) {
    Text(text.uppercase(), style = Vf.type.overline, color = Vf.colors.textMuted, modifier = Modifier.padding(top = VfSpace.m, bottom = VfSpace.xs))
}

/** − value + (big bold number in the middle). */
@Composable
private fun Stepper(value: String, onMinus: () -> Unit, onPlus: () -> Unit, label: String) {
    val c = Vf.colors
    Row(
        Modifier.clip(com.vaultflow.shared.ui.theme.VfRadius.m).background(c.sunken).padding(VfSpace.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VfButton("−", onMinus, kind = ButtonKind.GHOST, compact = true)
        Text(value, style = Vf.type.title, color = c.text, modifier = Modifier.widthIn(min = 96.dp).padding(horizontal = VfSpace.s))
        VfButton("+", onPlus, kind = ButtonKind.GHOST, compact = true)
    }
    Text(label, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(start = VfSpace.s))
}
