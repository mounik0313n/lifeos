package com.vaultflow.shared.guide

import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.ui.GuideIntent
import com.vaultflow.shared.ui.LeftoverChoice
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * GUIDE on the calm Now (owner, 2026-12-26): Now shows at most one banner ([GuideMessageBanner]) and ONE primary card
 * ([GuidePrimaryCard]: action + why + one-tap buttons + "I'm stuck"). Everything else (alternatives, the work-life
 * line, the overload card, the Close-the-day card, routine cards and toggles) is [GuideTodaySection] on the Today page.
 * Pure rendering of [GuideUiState] → [GuideIntent]s; no logic change.
 */
@Composable
internal fun GuideMessageBanner(g: GuideUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val msg = g.message ?: return
    Banner(msg, tone = Tone.INFO) {
        if (g.undoSagaId != null) VfButton(tr(S.C_UNDO), { onIntent(GuideIntent.Undo) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Undo)
        VfButton(tr(S.C_OK), { onIntent(GuideIntent.DismissMessage) }, kind = ButtonKind.GHOST, compact = true)
    }
}

@Composable
internal fun GuidePrimaryCard(g: GuideUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val p = g.primary ?: return
    VfCard(raised = true) {
        Text(tr(S.NOW_DO_THIS), style = Vf.type.overline, color = c.accent)
        Spacer(Modifier.height(VfSpace.s))
        Text(p.label, style = Vf.type.headline, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (p.why.isNotBlank()) Text(p.why, style = Vf.type.body, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xs))
        ButtonsRow(p, primary = true, onIntent)
        VfButton(if (g.stuckOpen) tr(S.G_HIDE_STUCK) else tr(S.G_STUCK), { onIntent(GuideIntent.ToggleStuck) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Sparkle, modifier = Modifier.padding(top = VfSpace.s))
        if (g.stuckOpen && g.stuck.isNotEmpty()) {
            Column(Modifier.padding(top = VfSpace.s)) {
                Text(tr(S.G_NEXT_HOUR), style = Vf.type.overline, color = c.textMuted)
                g.stuck.forEachIndexed { i, st ->
                    Text("${i + 1}. ${st.text}" + if (st.minutes > 0) " · ${st.minutes}m" else "", style = Vf.type.body, color = c.text)
                }
                val split = p.itemId.takeIf { p.kind == GuideKind.TASK || p.kind == GuideKind.BLOCK }
                if (split != null) VfButton(tr(S.G_SPLIT), { onIntent(GuideIntent.SplitTask(split)) }, kind = ButtonKind.AI, compact = true, icon = VfIcons.Plus)
            }
        }
    }
}

/** Today page: the guide's secondary pieces. [alternatives] are only offered while there is a primary action. */
@Composable
internal fun GuideTodaySection(g: GuideUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        val alternatives = if (g.primary != null) g.alternatives else emptyList()
        if (alternatives.isNotEmpty() || g.workLife != null) {
            VfCard {
                // Device pass 2026-12-26: on a phone the button sat beside the text and cut it to "OR  Put the phone do…".
                for (a in alternatives) {
                    val button: @Composable () -> Unit = {
                        a.buttons.firstOrNull()?.let { b -> VfButton(guideLabel(b), { onIntent(GuideIntent.Act(a, b)) }, kind = ButtonKind.GHOST, compact = true) }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr(S.G_OR), style = Vf.type.caption, color = c.textFaint)
                            Text(a.label, style = Vf.type.bodyStrong, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (a.why.isNotBlank()) Text(a.why, style = Vf.type.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (Vf.compact) button()
                        }
                        if (!Vf.compact) button()
                    }
                }
                g.workLife?.let { VfChip(it.headline, tone = Tone.INFO, icon = VfIcons.Activity, modifier = if (alternatives.isEmpty()) Modifier else Modifier.padding(top = VfSpace.s)) }
            }
        }
        g.overload?.let { o -> OverloadCard(o, g, onIntent) }
        g.closeDay?.let { cd -> CloseDayCard(cd, g.tomorrowDay, onIntent) }
        for (card in g.cards) {
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(card.title, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                    VfButton(tr(S.C_DISMISS), { onIntent(GuideIntent.DismissCard(card.id)) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.Close)
                }
                Text(card.body, style = Vf.type.body, color = c.textMuted)
            }
        }
        RoutineToggles(g.settings, onIntent)
    }
}

@Composable
private fun ButtonsRow(a: GuideAction, primary: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    // Phone: primary + at most 2 secondary buttons (1 at large text), the rest behind "⋯"; Desk: all inline.
    val (inline, overflow) = splitGuideButtons(a.buttons, Vf.compact, guideSecondarySlots(LocalDensity.current.fontScale))
    // Wraps on narrow phones (320 dp) instead of clipping the last button.
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(top = VfSpace.m),
        horizontalArrangement = Arrangement.spacedBy(VfSpace.s),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
    ) {
        inline.forEachIndexed { i, b ->
            VfButton(guideLabel(b), { onIntent(GuideIntent.Act(a, b)) }, kind = if (primary && i == 0) ButtonKind.PRIMARY else ButtonKind.SECONDARY, compact = i > 0, icon = if (i == 0) VfIcons.Check else null)
        }
        if (overflow.isNotEmpty()) {
            var open by remember { mutableStateOf(false) }
            val moreLabel = tr(S.C_MORE_ACTIONS)
            Box {
                VfButton("⋯", { open = true }, kind = ButtonKind.GHOST, compact = true, modifier = Modifier.semantics { contentDescription = moreLabel })
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for (b in overflow) {
                        DropdownMenuItem(text = { Text(guideLabel(b), style = Vf.type.body) }, onClick = {
                            open = false
                            onIntent(GuideIntent.Act(a, b))
                        })
                    }
                }
            }
        }
    }
}

/** Secondary buttons shown inline on a phone Guide card: 2, or 1 when the system font is 1.2× or larger. */
internal fun guideSecondarySlots(fontScale: Float): Int = if (fontScale >= 1.2f) 1 else 2

/**
 * Splits a Guide card's buttons into the inline row and the "⋯" menu. Desk ([compact] = false): all inline.
 * Phone: the primary + [maxSecondary] secondary buttons inline, the rest in the menu (order kept).
 */
internal fun <T> splitGuideButtons(buttons: List<T>, compact: Boolean, maxSecondary: Int = 2): Pair<List<T>, List<T>> {
    val keep = 1 + maxSecondary.coerceAtLeast(0)
    return if (!compact || buttons.size <= keep) buttons to emptyList() else buttons.take(keep) to buttons.drop(keep)
}

@Composable
private fun OverloadCard(o: OverloadReport, g: GuideUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfCard {
        Text(o.headline.uppercase(), style = Vf.type.overline, color = c.warning)
        Text(o.summary, style = Vf.type.bodyStrong, color = c.text)
        for (iss in o.issues) Text("• " + iss.text, style = Vf.type.caption, color = c.textMuted)
        o.fixText?.let { Text("Proposed fix: $it", style = Vf.type.body, color = c.text, modifier = Modifier.padding(top = VfSpace.xs)) }
        Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            val run = g.fixRunId
            if (g.fixPending > 0 && run != null) {
                VfButton("Accept fix (${g.fixPending})", { onIntent(GuideIntent.AcceptFix(run)) }, kind = ButtonKind.PRIMARY, compact = true, icon = VfIcons.Check)
                VfButton("Review in Ask", { onIntent(GuideIntent.Act(GuideAction("approvals", GuideKind.APPROVALS, "", "", 0), GuideButton.OPEN_APPROVALS)) }, kind = ButtonKind.GHOST, compact = true)
            } else if (o.fixText != null) {
                VfButton("Propose fix (draft)", { onIntent(GuideIntent.ProposeFix) }, kind = ButtonKind.SECONDARY, compact = true, icon = VfIcons.Plan)
            }
        }
    }
}

@Composable
private fun CloseDayCard(cd: GuideService.CloseDay, tomorrowDay: String, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    var picking by remember { mutableStateOf<String?>(null) }
    VfCard {
        Text(tr(S.G_CLOSE_DAY_OVERLINE), style = Vf.type.overline, color = c.accent)
        Text("${cd.doneToday} done today. ${GuideRoutines.windDown(cd.doneToday)}", style = Vf.type.body, color = c.text)
        for (t in cd.leftovers) {
            Text(t.label, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.s))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                VfChip(tr(S.G_TOMORROW), onClick = { onIntent(GuideIntent.Leftover(t.id, LeftoverChoice.TOMORROW)) })
                VfChip(tr(S.G_PICK_DAY), selected = picking == t.id, onClick = { picking = if (picking == t.id) null else t.id })
                VfChip(tr(S.G_SOMEDAY), onClick = { onIntent(GuideIntent.Leftover(t.id, LeftoverChoice.SOMEDAY)) })
                VfChip(tr(S.G_DONE), tone = Tone.ACCENT, onClick = { onIntent(GuideIntent.Leftover(t.id, LeftoverChoice.DONE)) })
                VfChip(tr(S.G_DROP), outlined = true, onClick = { onIntent(GuideIntent.Leftover(t.id, LeftoverChoice.DROP)) })
            }
            if (picking == t.id) {
                val base = runCatching { LocalDate.parse(tomorrowDay) }.getOrNull()
                if (base != null) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                        for (d in 1..6) {
                            val day = base.plus(DatePeriod(days = d))
                            VfChip("${day.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${day.day}", onClick = {
                                picking = null
                                onIntent(GuideIntent.Leftover(t.id, LeftoverChoice.PICK_DAY, day.toString()))
                            })
                        }
                    }
                }
            }
        }
        if (cd.tomorrowTop.isNotEmpty()) {
            Text("TOMORROW'S TOP 3", style = Vf.type.overline, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.m))
            cd.tomorrowTop.forEachIndexed { i, t -> Text("${i + 1}. ${t.label}" + if (t.id in cd.pinned) "  (pinned)" else "", style = Vf.type.body, color = c.text) }
            val allPinned = cd.tomorrowTop.all { it.id in cd.pinned }
            if (!allPinned) {
                VfButton("Pin these for tomorrow", { onIntent(GuideIntent.PinTomorrow(cd.tomorrowTop.map { it.id })) }, kind = ButtonKind.SECONDARY, compact = true, icon = VfIcons.Flag)
            }
        }
    }
}

@Composable
private fun RoutineToggles(s: GuideSettings, onIntent: (VaultFlowIntent) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Guide:", style = Vf.type.caption, color = Vf.colors.textFaint)
        Spacer(Modifier.width(VfSpace.xs))
        for (r in GuideRoutine.entries) {
            val on = s.enabled(r)
            VfChip(r.id.replaceFirstChar { it.uppercase() }, selected = on, onClick = { onIntent(GuideIntent.SetRoutine(r, !on)) })
        }
        VfChip("Protect evening", selected = s.protectEvening, onClick = { onIntent(GuideIntent.SetProtectEvening(!s.protectEvening)) })
    }
}

/** A one-tap guide button in the current UI language (the enum's English label is the fallback). */
@Composable
internal fun guideLabel(b: GuideButton): String = tr(
    when (b) {
        GuideButton.START -> S.G_START
        GuideButton.DONE -> S.G_DONE
        GuideButton.SNOOZE -> S.G_SNOOZE
        GuideButton.MOVE_TOMORROW -> S.G_MOVE_TOMORROW
        GuideButton.BREAK -> S.G_BREAK
        GuideButton.TAKEN -> S.G_TAKEN
        GuideButton.OPEN_APPROVALS -> S.G_OPEN_APPROVALS
        GuideButton.OPEN_PLAN -> S.G_OPEN_PLAN
        GuideButton.WORK_ANYWAY -> S.G_WORK_ANYWAY
        GuideButton.CLOSE_OUT -> S.G_CLOSE_OUT
    },
)
