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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyLine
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

/** Vault filter chips (UI-local; they narrow the real results / recent list by kind and status). */
internal enum class VaultFilter(val label: com.vaultflow.shared.ui.i18n.S) {
    ALL(com.vaultflow.shared.ui.i18n.S.VAULT_ALL),
    TASKS(com.vaultflow.shared.ui.i18n.S.VAULT_TASKS),
    NOTES(com.vaultflow.shared.ui.i18n.S.VAULT_NOTES),
    EVENTS(com.vaultflow.shared.ui.i18n.S.VAULT_EVENTS),
    DONE(com.vaultflow.shared.ui.i18n.S.VAULT_DONE),
    ;

    fun matches(i: ItemUiModel): Boolean = when (this) {
        ALL -> true
        TASKS -> i.status != "done" && i.kind !in NOTE_KINDS && i.kind !in EVENT_KINDS
        NOTES -> i.kind in NOTE_KINDS
        EVENTS -> i.kind in EVENT_KINDS
        DONE -> i.status == "done"
    }

    companion object {
        val NOTE_KINDS = setOf("note", "idea", "journal")
        val EVENT_KINDS = setOf("event", "meeting", "calendar")

        /** Chips worth showing for [rows]: All, then each filter that has at least one row. */
        fun available(rows: List<ItemUiModel>): List<Pair<VaultFilter, Int>> =
            listOf(ALL to rows.size) + entries.drop(1).map { f -> f to rows.count(f::matches) }.filter { it.second > 0 }
    }
}

/** Type icon for a vault row (task, note, reminder, event, person, project). */
internal fun vaultIcon(i: ItemUiModel): androidx.compose.ui.graphics.vector.ImageVector = when {
    i.status == "done" -> VfIcons.Check
    i.kind in VaultFilter.NOTE_KINDS -> VfIcons.Note
    i.kind in VaultFilter.EVENT_KINDS -> VfIcons.Plan
    i.kind == "reminder" || i.hasReminder -> VfIcons.Bell
    i.kind == "person" -> VfIcons.User
    i.kind == "project" -> VfIcons.Folder
    else -> VfIcons.Target
}

/**
 * Vault (Slice 9a; visual revamp 2026-12-26): search first. One big search field, filter chips with counts,
 * result cards with a type icon, the snippet, project / area and one plain "why it matched" chip; recent items when
 * the box is empty. Tapping a card opens the shared [TaskItemCard] editor in place. ClarifyCards stay on Desk.
 */
@Composable
fun VaultTab(vault: VaultUiState, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    val inboxQueue = LocalVfInboxQueue.current
    val questions = com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.INBOX_QUESTIONS)
    var filter by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(VaultFilter.ALL) }
    Column(Modifier.readableWidth().fillMaxSize()) {
        VfTextField(
            value = vault.query,
            onValueChange = { onIntent(VaultIntent.QueryChanged(it)) },
            placeholder = com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.VAULT_PLACEHOLDER),
            leadingIcon = VfIcons.Search,
            large = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val rows = if (vault.query.isBlank()) vault.recent else vault.results
        val chips = VaultFilter.available(rows.map { it.item })
        val active = if (chips.any { it.first == filter }) filter else VaultFilter.ALL
        if (rows.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(top = VfSpace.m),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(VfSpace.s),
            ) {
                for ((f, n) in chips) {
                    VfChip("${com.vaultflow.shared.ui.i18n.tr(f.label)} $n", selected = f == active, onClick = { filter = f })
                }
                Spacer(Modifier.weight(1f))
                if (vault.semanticOn && !Vf.compact) VfChip("Finds similar words too", tone = Tone.ACCENT, icon = VfIcons.Search)
            }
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
            val shown = rows.filter { active.matches(it.item) }
            if (shown.isNotEmpty()) {
                item(key = "rows-h") {
                    SectionHeader(com.vaultflow.shared.ui.i18n.tr(if (vault.query.isBlank()) com.vaultflow.shared.ui.i18n.S.VAULT_RECENT else com.vaultflow.shared.ui.i18n.S.VAULT_RESULTS), count = shown.size)
                }
            }
            if (vault.searching && vault.results.isEmpty()) {
                item(key = "searching") { SkeletonRows(3) }
            } else if (vault.query.isNotBlank() && rows.isEmpty()) {
                item(key = "none") { EmptyLine(com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.VAULT_NONE), Modifier.padding(top = VfSpace.m), icon = VfIcons.Search) }
            } else if (vault.query.isBlank() && rows.isEmpty() && !clarifyHere) {
                item(key = "blank") { EmptyLine(com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.VAULT_EMPTY), Modifier.padding(top = VfSpace.m), icon = VfIcons.Vault) }
            }
            items(shown, key = { "r-" + it.item.id }) { r -> VaultResultCard(r, projects, onIntent) }
        }
    }
}

/** One result: type icon tile, title, snippet, project / area / why chips and when; tap = the item editor. */
@Composable
private fun VaultResultCard(r: VaultResultUiModel, projects: List<ProjectUiModel>, onIntent: (VaultFlowIntent) -> Unit) {
    var open by androidx.compose.runtime.remember(r.item.id) { androidx.compose.runtime.mutableStateOf(false) }
    if (open) {
        Column(Modifier.fillMaxWidth()) {
            TaskItemCard(r.item, projects, onIntent, subtitle = r.item.body.takeIf { it.isNotBlank() && it != r.item.title }, extraMeta = { SourceChips(r) })
            VfButton("Close", { open = false }, kind = ButtonKind.GHOST, compact = true, modifier = Modifier.align(Alignment.End))
        }
        return
    }
    val c = Vf.colors
    val i = r.item
    val done = i.status == "done"
    val now = com.vaultflow.shared.ui.theme.LocalVfNowMs.current
    val lang = com.vaultflow.shared.ui.i18n.LocalUiLang.current
    VfSurface(Modifier.fillMaxWidth().androidxClickable { open = true }) {
        Row(Modifier.fillMaxWidth().padding(VfSpace.m), verticalAlignment = Alignment.Top) {
            androidx.compose.foundation.layout.Box(
                Modifier.size(36.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(11.dp)).background(if (done) c.sunken else c.accentSoft),
                contentAlignment = Alignment.Center,
            ) { androidx.compose.material3.Icon(vaultIcon(i), null, tint = if (done) c.textMuted else c.accent, modifier = Modifier.size(com.vaultflow.shared.ui.theme.VfSize.iconM)) }
            Spacer(Modifier.width(VfSpace.m))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        i.title, style = Vf.type.bodyStrong, color = if (done) c.textMuted else c.text, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    val whenMs = i.dueAt ?: i.updatedAt
                    if (whenMs > 0) {
                        Spacer(Modifier.width(VfSpace.s))
                        Text(
                            if (now != null) HumanFormat.relativeDay(whenMs, now, lang) else HumanFormat.dayLabel(whenMs, lang),
                            style = Vf.type.caption, color = if (i.dueAt != null && !done) c.text else c.textFaint, maxLines = 1,
                        )
                    }
                }
                val snippet = i.body.takeIf { it.isNotBlank() && it != i.title }
                if (snippet != null) Text(snippet, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xxs))
                val project = r.projectTitle ?: projects.firstOrNull { it.id == i.projectId }?.title
                val area = r.area ?: i.area
                if (project != null || !area.isNullOrBlank() || r.linkedVia != null || "semantic" in r.reasons || "linked" in r.reasons || !r.trusted) {
                    Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                        if (project != null) VfChip(project, icon = VfIcons.Folder)
                        if (!area.isNullOrBlank()) VfChip(area.lowercase(), outlined = true)
                        if (!r.trusted) VfChip("From outside", tone = Tone.WARNING)
                        SourceChips(r)
                    }
                }
            }
        }
    }
}

@Composable
private fun Modifier.androidxClickable(onClick: () -> Unit): Modifier =
    this.clip(com.vaultflow.shared.ui.theme.VfRadius.l).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)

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
