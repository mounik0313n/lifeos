package com.vaultflow.shared.ui

import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSpace

/** Inbox: captured items grouped (Overdue · Today · Scheduled · No date · Done). Hover a row for Edit. */
@Composable
internal fun InboxTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val nowMs = LocalVfNowMs.current
    val groups = inboxGroups(state.inboxItems, nowMs)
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
        // Phone: one queue for everything that needs you: approvals (from Ask) and clarify questions (from Vault) first.
        if (queue) {
            state.ask.message?.let { m -> item(key = "ask-msg") { AskMessageBanner(m, state.ask, onIntent) } }
            if (state.ask.approvals.isNotEmpty()) {
                item(key = "appr-h") { SectionHeader(tr(S.INBOX_APPROVALS), count = state.ask.approvals.size) }
                items(state.ask.approvals, key = { "appr-" + it.actionId }) { card -> ApprovalCard(card, state.ask, onIntent) }
            }
            if (state.vault.clarify.isNotEmpty()) {
                item(key = "clarify-h") { SectionHeader(tr(S.INBOX_QUESTIONS), count = state.vault.clarify.size) }
                items(state.vault.clarify, key = { "clarify-" + it.id }) { cl -> ClarifyCardView(cl, onIntent) }
            }
        }
        val nothingWaits = !queue || (state.ask.approvals.isEmpty() && state.vault.clarify.isEmpty())
        if (state.inboxItems.isEmpty() && nothingWaits) {
            item(key = "empty") { EmptyState(EmptyArt.INBOX, tr(S.INBOX_EMPTY_TITLE), tr(S.INBOX_EMPTY_BODY)) }
        }
        for ((label, rows) in groups) {
            item(key = "h-$label") { SectionHeader(inboxGroupLabel(label), count = rows.size) }
            items(rows, key = { it.id }) { item ->
                Box(Modifier.animateItem(fadeInSpec = VfMotion.base(), placementSpec = VfMotion.listPlacement, fadeOutSpec = VfMotion.fast())) {
                    TaskItemCard(item, state.goals.projects, onIntent, subtitle = item.body.takeIf { it.isNotBlank() && it != item.title })
                }
            }
        }
    }
}

/** Pure grouping for the Inbox (display only). */
internal fun inboxGroups(items: List<ItemUiModel>, nowMs: Long?): List<Pair<String, List<ItemUiModel>>> {
    val done = items.filter { it.status == "done" }
    val open = items.filter { it.status != "done" }
    val overdue = if (nowMs == null) emptyList() else open.filter { it.dueAt != null && it.dueAt < nowMs }
    val today = if (nowMs == null) emptyList() else open.filter { it.dueAt != null && it.dueAt >= nowMs && IstFormatter.isSameLocalDay(it.dueAt, nowMs) }
    val scheduled = open.filter { it.dueAt != null && it !in overdue && it !in today }
    val noDate = open.filter { it.dueAt == null }
    return listOf(
        "Overdue" to overdue,
        "Today" to today,
        "Scheduled" to scheduled.sortedBy { it.dueAt },
        "No date" to noDate,
        "Done" to done,
    ).filter { it.second.isNotEmpty() }
}

/** The (English) [inboxGroups] label in the current UI language. */
@Composable
private fun inboxGroupLabel(label: String): String = when (label) {
    "Overdue" -> tr(S.INBOX_OVERDUE)
    "Today" -> tr(S.INBOX_TODAY)
    "Scheduled" -> tr(S.INBOX_SCHEDULED)
    "No date" -> tr(S.INBOX_NO_DATE)
    "Done" -> tr(S.INBOX_DONE)
    else -> label
}
