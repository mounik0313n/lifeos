package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.activity.ActivityActor
import com.vaultflow.shared.activity.ActivityFilter
import com.vaultflow.shared.activity.ActivityRow
import com.vaultflow.shared.activity.ActivityService
import com.vaultflow.shared.activity.ActivityView
import com.vaultflow.shared.activity.HealthLine
import com.vaultflow.shared.activity.HealthState
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.SkeletonRows
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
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

data class ActivityUiState(
    val loading: Boolean = true,
    val view: ActivityView = ActivityView(),
    val filter: ActivityFilter = ActivityFilter.ALL,
    val query: String = "",
    val days: Int = 7,
    val lang: UiLang = UiLang.EN,
    val message: S? = null,
)

/** Activity log controller (Desk + phone): read-only view of [ActivityService]; Undo goes through `Command.Undo`. */
class ActivityController(
    private val scope: CoroutineScope,
    private val service: suspend () -> ActivityService?,
    private val onChanged: () -> Unit = {},
) {
    private val _state = MutableStateFlow(ActivityUiState())
    val state: StateFlow<ActivityUiState> = _state.asStateFlow()
    private val mutex = Mutex()

    fun refresh(lang: UiLang = _state.value.lang) {
        _state.value = _state.value.copy(lang = lang)
        launch { reload() }
    }

    private suspend fun reload() {
        val s = _state.value
        val v = runCatching { service()?.view(s.lang, s.filter, s.query, s.days) }.getOrNull()
        _state.value = _state.value.copy(loading = false, view = v ?: s.view)
    }

    fun setFilter(f: ActivityFilter) {
        _state.value = _state.value.copy(filter = f)
        launch { reload() }
    }

    fun setQuery(q: String) {
        _state.value = _state.value.copy(query = q.take(80))
        launch { reload() }
    }

    fun showMore() {
        _state.value = _state.value.copy(days = (_state.value.days * 2).coerceAtMost(30))
        launch { reload() }
    }

    fun undo(row: ActivityRow) = launch {
        if (row.undoIds.isEmpty()) return@launch
        val n = runCatching { service()?.undo(row.undoIds) }.getOrNull() ?: 0
        _state.value = _state.value.copy(message = if (n > 0) S.ACT_UNDONE else S.RULE_ERR_OTHER)
        reload()
        if (n > 0) onChanged()
    }

    fun dismissMessage() {
        _state.value = _state.value.copy(message = null)
    }

    private fun launch(block: suspend () -> Unit) {
        scope.launch { mutex.withLock { block() } }
    }
}

const val ACTIVITY_DESTINATION_ID = "activity"

fun activityDestination(controller: ActivityController, group: String? = null): ExtraDestination = ExtraDestination(
    nav = NavItem(ACTIVITY_DESTINATION_ID, "Activity", VfIcons.Activity, group = group),
    title = "Activity",
    subtitle = "What happened, day by day",
) {
    val lang = LocalUiLang.current
    LaunchedEffect(controller, lang) { controller.refresh(lang) }
    val ui by controller.state.collectAsState()
    ActivityScreen(ui, controller)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivityScreen(ui: ActivityUiState, controller: ActivityController?) {
    val c = Vf.colors
    Column(Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
        ui.message?.let { m ->
            com.vaultflow.shared.ui.kit.Banner(tr(m), tone = Tone.INFO) { VfButton(tr(S.C_OK), { controller?.dismissMessage() }, kind = ButtonKind.GHOST, compact = true) }
        }
        // System health: three bento tiles (OK / needs a look / not yet).
        SectionHeader(tr(S.ACT_HEALTH))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < 560.dp
            if (narrow) {
                // Phones: one compact card, a row per check.
                VfCard(padding = VfSpace.m) {
                    ui.view.health.forEachIndexed { i, h ->
                        if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                        HealthRow(h)
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) { for (h in ui.view.health) HealthTile(h, Modifier.weight(1f)) }
            }
        }
        // Search + filters.
        VfTextField(ui.query, { controller?.setQuery(it) }, placeholder = tr(S.ACT_SEARCH), leadingIcon = VfIcons.Search, modifier = Modifier.padding(top = VfSpace.l))
        FlowRow(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            for (f in ActivityFilter.entries) {
                val n = ui.view.counts[f] ?: 0
                VfChip(if (n > 0) "${tr(f.label)} $n" else tr(f.label), selected = ui.filter == f, outlined = ui.filter != f, onClick = { controller?.setFilter(f) })
            }
        }
        when {
            ui.loading -> SkeletonRows(4)
            ui.view.days.isEmpty() -> VfCard(Modifier.padding(top = VfSpace.l)) {
                if (ui.query.isNotBlank() || ui.filter != ActivityFilter.ALL) EmptyState(EmptyArt.SEARCH, tr(S.ACT_NO_MATCH), tr(S.ACT_EMPTY_B))
                else EmptyState(EmptyArt.CHECK, tr(S.ACT_EMPTY_T), tr(S.ACT_EMPTY_B))
            }
            else -> for (d in ui.view.days) {
                SectionHeader(d.label, count = d.rows.size)
                VfCard(padding = VfSpace.m) {
                    d.rows.forEachIndexed { i, r ->
                        if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                        ActivityRowView(r, controller)
                    }
                }
            }
        }
        if (!ui.loading && ui.days < 30 && ui.view.days.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(top = VfSpace.m), contentAlignment = Alignment.Center) {
                VfButton(tr(S.ACT_SHOW_MORE), { controller?.showMore() }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

@Composable
private fun HealthTile(h: HealthLine, modifier: Modifier) {
    val c = Vf.colors
    val (fg, bg, word) = healthColours(h)
    VfCard(modifier, padding = VfSpace.l) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(fg))
            Text(h.title, style = Vf.type.label, color = c.textMuted, modifier = Modifier.padding(start = VfSpace.s).weight(1f))
            Box(Modifier.clip(com.vaultflow.shared.ui.theme.VfRadius.pill).background(bg).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs)) {
                Text(word, style = Vf.type.caption, color = fg)
            }
        }
        Text(h.detail, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.padding(top = VfSpace.s))
    }
}

@Composable
private fun healthColours(h: HealthLine): Triple<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color, String> {
    val c = Vf.colors
    return when (h.state) {
        HealthState.OK -> Triple(c.success, c.successSoft, tr(S.ACT_OK))
        HealthState.ATTENTION -> Triple(c.warning, c.warningSoft, tr(S.ACT_ATTN))
        HealthState.NONE -> Triple(c.textFaint, c.sunken, "—")
    }
}

@Composable
private fun HealthRow(h: HealthLine) {
    val c = Vf.colors
    val (fg, bg, word) = healthColours(h)
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(fg))
        Column(Modifier.weight(1f).padding(horizontal = VfSpace.m)) {
            Text(h.title, style = Vf.type.caption, color = c.textMuted)
            Text(h.detail, style = Vf.type.bodyStrong, color = c.text)
        }
        Box(Modifier.clip(com.vaultflow.shared.ui.theme.VfRadius.pill).background(bg).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs)) {
            Text(word, style = Vf.type.caption, color = fg)
        }
    }
}

private fun actorIcon(a: ActivityActor): ImageVector = when (a) {
    ActivityActor.YOU -> VfIcons.Edit
    ActivityActor.SAATHI -> VfIcons.Sparkle
    ActivityActor.RULE -> VfIcons.Flag
    ActivityActor.OTHER_DEVICE -> VfIcons.Link
    ActivityActor.SYSTEM -> VfIcons.Shield
}

@Composable
private fun ActivityRowView(r: ActivityRow, controller: ActivityController?) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        val accentActor = r.actor == ActivityActor.YOU
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(
                when {
                    r.attention -> c.warningSoft
                    accentActor -> c.accentSoft
                    else -> c.sunken
                },
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(actorIcon(r.actor), contentDescription = r.who, tint = if (r.attention) c.warning else if (accentActor) c.accent else c.textMuted, modifier = Modifier.size(VfSize.iconS))
        }
        Column(Modifier.weight(1f).padding(horizontal = VfSpace.m)) {
            Text(r.text, style = Vf.type.body, color = if (r.undone) c.textMuted else c.text)
            r.detail?.let { Text(it, style = Vf.type.bodySmall, color = c.textMuted) }
            Text("${r.who} · ${IstFormatter.formatTime(r.at)}", style = Vf.type.caption, color = c.textFaint)
        }
        when {
            r.undone -> VfChip(tr(S.ACT_UNDONE), tone = Tone.NEUTRAL)
            r.undoIds.isNotEmpty() -> VfButton(tr(S.C_UNDO), { controller?.undo(r) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
        }
    }
}
