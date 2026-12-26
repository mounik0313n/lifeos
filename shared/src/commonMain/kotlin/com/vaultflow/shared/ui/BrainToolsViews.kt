package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Slice 8d: list_day / get_stats results under the reply. Untrusted lines are marked "(from a note)". */
@Composable
internal fun AskFacts(facts: List<AskFactUi>) {
    val c = Vf.colors
    for (f in facts) {
        Column(
            Modifier.fillMaxWidth().padding(top = VfSpace.s).clip(VfRadius.m).background(c.sunken).padding(VfSpace.m),
            verticalArrangement = Arrangement.spacedBy(VfSpace.xxs),
        ) {
            Text(f.summary, style = Vf.type.bodyStrong, color = c.text)
            for (l in f.lines.take(MAX_LINES)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("• ${l.text}", style = Vf.type.bodySmall, color = c.text, modifier = Modifier.weight(1f, fill = false))
                    if (!l.trusted) {
                        Spacer(Modifier.width(VfSpace.xs))
                        VfChip("from a note/notification", tone = Tone.WARNING, icon = VfIcons.Shield)
                    }
                }
            }
            if (f.lines.size > MAX_LINES) Text("… ${f.lines.size - MAX_LINES} more", style = Vf.type.caption, color = c.textFaint)
        }
    }
}

/** Slice 8d: `ask_user` question card. The answer starts a new request. */
@Composable
internal fun AskQuestionCard(q: AskQuestionUi, answer: String, running: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfSurface(Modifier.fillMaxWidth(), raised = true, borderColor = c.accent.copy(alpha = 0.35f)) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.l), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(VfIcons.Sparkle, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
                Spacer(Modifier.width(VfSpace.s))
                Text(q.question, style = Vf.type.bodyStrong, color = c.text)
            }
            if (q.options.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    for (o in q.options) VfButton(o, { onIntent(BrainToolsIntent.AnswerQuestion(o)) }, enabled = !running, compact = true)
                }
            }
            VfTextField(
                value = answer,
                onValueChange = { onIntent(BrainToolsIntent.QuestionAnswerChanged(it)) },
                placeholder = "Your answer",
                onSubmit = { if (!running && answer.isNotBlank()) onIntent(BrainToolsIntent.AnswerQuestion()) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                VfButton("Skip", { onIntent(BrainToolsIntent.DismissQuestion) }, kind = ButtonKind.GHOST, compact = true)
                VfButton("Answer", { onIntent(BrainToolsIntent.AnswerQuestion()) }, kind = ButtonKind.AI, enabled = !running && answer.isNotBlank(), compact = true)
            }
        }
    }
}

/**
 * "Tomorrow" / "Tomorrow · Morning": the scope is shown only when it narrows the day (audit 2026-12-26: the card
 * read "Tomorrow · tomorrow" / "Today · day").
 */
internal fun planDraftHeading(dayLabel: String, scope: String): String {
    val sc = scope.trim()
    val redundant = sc.isEmpty() || sc.equals("day", ignoreCase = true) || sc.equals("today", ignoreCase = true) ||
        sc.equals("tomorrow", ignoreCase = true) || sc.equals(dayLabel, ignoreCase = true)
    val day = dayLabel.replaceFirstChar { it.uppercase() }
    return if (redundant) day else "$day · ${sc.replaceFirstChar { it.uppercase() }}"
}

/** Slice 8d: a `propose_plan` draft in the Plan tab. Nothing changes until Accept. */
@Composable
internal fun PlanDraftCard(d: PlanDraftUi, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfSurface(Modifier.fillMaxWidth(), raised = true, borderColor = c.accent.copy(alpha = 0.35f)) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.l), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                VfChip("Draft", tone = Tone.AI, icon = VfIcons.Sparkle)
                Spacer(Modifier.width(VfSpace.s))
                Text(planDraftHeading(HumanFormat.friendlyDay(d.day, LocalVfNowMs.current), d.scope), style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                listOfNotNull(
                    "${d.blocks.size} block${if (d.blocks.size == 1) "" else "s"}",
                    d.supersededCount.takeIf { it > 0 }?.let { "replaces $it" },
                    d.notTodayCount.takeIf { it > 0 }?.let { "$it don't fit" },
                ).joinToString(" · "),
                style = Vf.type.caption,
                color = c.textFaint,
            )
            Spacer(Modifier.height(VfSpace.xs))
            for (b in d.blocks) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${IstFormatter.formatTime(b.startAt)}–${IstFormatter.formatTime(b.endAt)}",
                        style = Vf.type.time,
                        color = c.textMuted,
                        modifier = Modifier.width(VfSpace.huge + VfSpace.xxl),
                    )
                    Box(Modifier.width(VfSize.accentBar).height(VfSpace.l).clip(VfRadius.pill).background(c.accent))
                    Spacer(Modifier.width(VfSpace.s))
                    Text(b.title.ifBlank { b.kind }, style = Vf.type.bodySmall, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton("Accept", { onIntent(BrainToolsIntent.AcceptDraft(d.id)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check)
                VfButton("Reject", { onIntent(BrainToolsIntent.RejectDraft(d.id)) }, kind = ButtonKind.GHOST, icon = VfIcons.Close)
            }
        }
    }
}

private const val MAX_LINES = 12
