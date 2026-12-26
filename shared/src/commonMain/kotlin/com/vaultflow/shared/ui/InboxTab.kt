package com.vaultflow.shared.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Inbox sections (owner 2026-12-26 declutter): Today (overdue first) · Upcoming · Someday · Done (collapsed). */
enum class InboxSection { TODAY, UPCOMING, SOMEDAY, DONE }

/**
 * Inbox ("What's waiting for me?"): one compact "Needs you · N" strip (approvals + quick questions, expands inline),
 * then one card per section with divided rows: circle check · title · short time. High priority = a small lime dot;
 * overdue = the time in warning. Tap a row for its notes and the editor.
 */
@Composable
internal fun InboxTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val nowMs = LocalVfNowMs.current
    val sections = inboxSections(state.inboxItems, nowMs)
    val needs = state.ask.approvals.size + state.vault.clarify.size
    var showDone by remember { mutableStateOf(false) }
    val queue = LocalVfInboxQueue.current
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
        contentPadding = PaddingValues(bottom = VfSpace.huge + VfSpace.huge),
    ) {
        state.goals.message?.let { msg ->
            item(key = "msg") {
                Banner(msg, tone = Tone.DANGER) { VfButton(tr(S.C_OK), { onIntent(GoalsIntent.DismissGoalsMessage) }, kind = ButtonKind.GHOST, compact = true) }
            }
        }
        if (queue) state.ask.message?.let { m -> item(key = "ask-msg") { AskMessageBanner(m, state.ask, onIntent) } }
        if (needs > 0) item(key = "needs-you") { NeedsYouStrip(state, needs, onIntent) }
        if (state.inboxItems.isEmpty() && needs == 0) {
            item(key = "empty") { EmptyState(EmptyArt.INBOX, tr(S.INBOX_EMPTY_TITLE), tr(S.INBOX_EMPTY_BODY)) }
        }
        for ((section, rows) in sections) {
            val collapsed = section == InboxSection.DONE && !showDone
            item(key = "h-$section") {
                SectionLine(inboxSectionLabel(section), rows.size, if (section == InboxSection.DONE) (if (showDone) tr(S.C_HIDE) else tr(S.C_SHOW)) else null) { showDone = !showDone }
            }
            if (!collapsed) item(key = "card-$section") {
                VfCard(Modifier.animateContentSize(VfMotion.expand), padding = VfSpace.xs) {
                    rows.forEachIndexed { i, item ->
                        if (i > 0) VfDivider(Modifier.padding(horizontal = VfSpace.m))
                        InboxRow(item, state.goals.projects, nowMs, onIntent)
                    }
                }
            }
        }
    }
}

/** Quiet section header: "TODAY  3" (+ an optional Show / Hide link). */
@Composable
private fun SectionLine(title: String, count: Int, action: String?, onAction: () -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(top = VfSpace.m, start = VfSpace.xs, end = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Text(title.uppercase(), style = Vf.type.overline, color = c.textMuted)
        Spacer(Modifier.width(VfSpace.s))
        Text("$count", style = Vf.type.overline, color = c.textFaint, modifier = Modifier.weight(1f))
        if (action != null) Text(
            action,
            style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold),
            color = c.accent,
            modifier = Modifier.clip(VfRadius.pill).clickable(role = Role.Button, onClick = onAction).padding(horizontal = VfSpace.s, vertical = VfSpace.xs),
        )
    }
}

/**
 * One Inbox row: check · (lime dot = high priority) title · short time. Tap = the existing task card in place
 * (notes, labels, Edit → the task editor); "Hide" folds it back to the row.
 */
@Composable
private fun InboxRow(item: ItemUiModel, projects: List<ProjectUiModel>, nowMs: Long?, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val lang = LocalUiLang.current
    val gate = LocalSensitiveOpenGate.current // H1: sensitive items re-auth before they open
    var open by remember(item.id) { mutableStateOf(false) }
    val done = item.status == "done"
    if (open) {
        Column(Modifier.fillMaxWidth().animateContentSize(VfMotion.expand)) {
            TaskItemCard(item, projects, onIntent, subtitle = item.body.takeIf { it.isNotBlank() && it != item.title })
            Text(
                tr(S.C_HIDE),
                style = Vf.type.label.copy(fontWeight = FontWeight.SemiBold),
                color = c.accent,
                modifier = Modifier.align(Alignment.End).clip(VfRadius.pill).clickable(role = Role.Button) { open = false }
                    .padding(horizontal = VfSpace.m, vertical = VfSpace.xs),
            )
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = VfSize.rowMin).clip(VfRadius.l)
            .clickable(enabled = !item.isPending, role = Role.Button) { gate.requestOpen(item.sensitivity) { open = true } }
            .padding(horizontal = VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VfCheck(
            checked = done,
            enabled = !item.isPending,
            onToggle = { onIntent(GoalsIntent.SetTaskDone(item.id, !done)) },
            description = if (done) "Reopen ${item.title}" else "Mark ${item.title} done",
        )
        Spacer(Modifier.width(VfSpace.xs))
        if (item.priority >= 3 && !done) {
            Box(Modifier.size(VfSize.dot).clip(VfRadius.pill).background(c.accent))
            Spacer(Modifier.width(VfSpace.s))
        }
        Text(
            item.title,
            style = Vf.type.body.copy(textDecoration = if (done) TextDecoration.LineThrough else null),
            color = if (done) c.textFaint else c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // Safety flags stay visible (never hidden behind a tap): content from outside, queued, sensitive.
        safetyFlag(item)?.let { (text, tone) -> VfChip(text, tone = tone, icon = if (tone == Tone.WARNING) VfIcons.Shield else VfIcons.Lock, modifier = Modifier.padding(start = VfSpace.s)) }
        item.dueAt?.let { due ->
            val overdue = HumanFormat.isOverdue(due, nowMs) && !done
            Text(
                HumanFormat.shortWhen(due, nowMs, lang),
                style = Vf.type.time,
                color = if (overdue) c.warning else c.textMuted,
                maxLines = 1,
                modifier = Modifier.padding(start = VfSpace.m, end = VfSpace.xs),
            )
        }
    }
}

/** The one row flag kept on the Inbox row: outside content / queued / sensitive (safety, not decoration). */
private fun safetyFlag(item: ItemUiModel): Pair<String, Tone>? = when {
    item.caps.any { it != CapSource.USER } -> "From outside" to Tone.WARNING
    item.isPending -> "Queued" to Tone.WARNING
    item.sensitivity != "normal" -> item.sensitivity.replaceFirstChar { it.uppercase() } to Tone.NEUTRAL
    else -> null
}

/** "Needs you · 2": approvals + quick questions in one compact strip that expands inline (same cards, same intents). */
@Composable
private fun NeedsYouStrip(state: VaultFlowUiState, count: Int, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    var open by remember { mutableStateOf(false) }
    VfCard(Modifier.animateContentSize(VfMotion.expand), padding = VfSpace.xs) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = VfSize.rowMin).clip(VfRadius.l).clickable(role = Role.Button) { open = !open }.padding(horizontal = VfSpace.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(VfSize.dot + VfSpace.xxs).clip(VfRadius.pill).background(c.accent))
            Spacer(Modifier.width(VfSpace.m))
            Text(tr(S.INBOX_NEEDS_YOU, count), style = Vf.type.bodyStrong, color = c.text, maxLines = 1)
            Text(
                needsYouPreview(state),
                style = Vf.type.bodySmall,
                color = c.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f).padding(start = VfSpace.l, end = VfSpace.s),
            )
            Icon(if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconS))
        }
        if (open) Column(Modifier.fillMaxWidth().padding(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (card in state.ask.approvals) ApprovalCard(card, state.ask, onIntent)
            for (cl in state.vault.clarify) ClarifyCardView(cl, onIntent)
        }
    }
}

private fun needsYouPreview(state: VaultFlowUiState): String =
    (state.ask.approvals.map { HumanFormat.tool(it.tool) } + state.vault.clarify.map { it.question }).joinToString(" · ")

/** Pure grouping for the Inbox (display only): Today = overdue (oldest first) then due today; Upcoming; Someday; Done. */
internal fun inboxSections(items: List<ItemUiModel>, nowMs: Long?): List<Pair<InboxSection, List<ItemUiModel>>> {
    val done = items.filter { it.status == "done" }
    val open = items.filter { it.status != "done" }
    val dated = open.filter { it.dueAt != null }.sortedBy { it.dueAt }
    val today = if (nowMs == null) emptyList() else dated.filter { it.dueAt!! < nowMs || IstFormatter.isSameLocalDay(it.dueAt, nowMs) }
    val overdue = if (nowMs == null) emptyList() else today.filter { it.dueAt!! < nowMs }
    val upcoming = dated.filter { it !in today }
    return listOf(
        InboxSection.TODAY to (overdue + (today - overdue.toSet())),
        InboxSection.UPCOMING to upcoming,
        InboxSection.SOMEDAY to open.filter { it.dueAt == null },
        InboxSection.DONE to done,
    ).filter { it.second.isNotEmpty() }
}

@Composable
private fun inboxSectionLabel(s: InboxSection): String = when (s) {
    InboxSection.TODAY -> tr(S.INBOX_TODAY)
    InboxSection.UPCOMING -> tr(S.INBOX_UPCOMING)
    InboxSection.SOMEDAY -> tr(S.INBOX_SOMEDAY)
    InboxSection.DONE -> tr(S.INBOX_DONE)
}
