package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.SkeletonRows
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Slice 9a Vault tab: hybrid search (keyword + semantic + linked) with result snippets and one plain
 * "why it matched" chip, recent items when the box is empty, and Reflex ClarifyCards (one question, 2–3 options).
 * Opening a result uses the shared [TaskItemCard] editor.
 */
@Composable
fun VaultTab(vault: VaultUiState, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    val inboxQueue = LocalVfInboxQueue.current
    val questions = com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.INBOX_QUESTIONS)
    Column(Modifier.readableWidth().fillMaxSize()) {
        VfTextField(
            value = vault.query,
            onValueChange = { onIntent(VaultIntent.QueryChanged(it)) },
            placeholder = "Search your vault — tasks, notes, people, projects",
            leadingIcon = VfIcons.Search,
            large = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = VfSpace.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs),
        ) {
            VfChip(if (vault.semanticOn) "Finds similar words too" else "Exact words", tone = if (vault.semanticOn) Tone.ACCENT else Tone.NEUTRAL, icon = VfIcons.Search)
            Spacer(Modifier.weight(1f))
        }
        vault.message?.let { msg ->
            Banner(msg, tone = Tone.INFO, modifier = Modifier.padding(top = VfSpace.s)) {
                VfButton("OK", { onIntent(VaultIntent.DismissVaultMessage) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(top = VfSpace.s),
            verticalArrangement = Arrangement.spacedBy(VfSpace.s),
            contentPadding = PaddingValues(bottom = VfSpace.huge + VfSpace.huge),
        ) {
            // Phone: clarify questions live in the Inbox queue (same cards, same intents).
            val clarifyHere = vault.query.isBlank() && vault.clarify.isNotEmpty() && !inboxQueue
            if (clarifyHere) {
                item(key = "clarify-h") { SectionHeader(questions, count = vault.clarify.size) }
                items(vault.clarify, key = { "clarify-" + it.id }) { cl -> ClarifyCardView(cl, onIntent) }
            }
            val rows = if (vault.query.isBlank()) vault.recent else vault.results
            if (rows.isNotEmpty()) {
                item(key = "rows-h") { SectionHeader(if (vault.query.isBlank()) "Recent" else "Results", count = rows.size) }
            }
            if (vault.searching && vault.results.isEmpty()) {
                item(key = "searching") { SkeletonRows(3) }
            } else if (vault.query.isNotBlank() && rows.isEmpty()) {
                item(key = "none") { EmptyState(EmptyArt.SEARCH, VaultMessages.NO_RESULTS, "Try fewer words, or a person or project name.") }
            } else if (vault.query.isBlank() && rows.isEmpty() && !clarifyHere) {
                item(key = "blank") { EmptyState(EmptyArt.SEARCH, "Search everything you've captured", "Tasks, notes, people and projects. Search runs on this device only.") }
            }
            items(rows, key = { "r-" + it.item.id }) { r ->
                TaskItemCard(
                    r.item,
                    projects,
                    onIntent,
                    subtitle = r.item.body.takeIf { it.isNotBlank() && it != r.item.title },
                    extraMeta = { SourceChips(r) },
                )
            }
        }
    }
}

@Composable
private fun SourceChips(r: VaultResultUiModel) {
    // One plain "why it matched" chip (audit 2026-12-26: no "keyword" / "semantic" / "linked" jargon).
    val why = when {
        r.linkedVia != null -> "Linked to ${r.linkedVia}"
        "keyword" in r.reasons -> null // the words are in the title: nothing to explain
        "semantic" in r.reasons -> "Similar"
        "linked" in r.reasons -> "Linked"
        else -> null
    }
    if (why != null) VfChip(why, outlined = true, icon = if (r.linkedVia != null || "linked" in r.reasons) VfIcons.Link else VfIcons.Search)
}

@Composable
internal fun ClarifyCardView(cl: ClarifyUiModel, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfSurface(Modifier.fillMaxWidth(), borderColor = c.accent.copy(alpha = 0.3f)) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.l)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                VfChip("Quick question", tone = Tone.ACCENT)
                Spacer(Modifier.width(VfSpace.s))
                Text(cl.question, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
            }
            Text(cl.itemTitle, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
            Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
                for (o in cl.options) VfButton(o, { onIntent(VaultIntent.AnswerClarify(cl.id, o)) }, compact = true)
                VfButton("Skip", { onIntent(VaultIntent.DismissClarify(cl.id)) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}
