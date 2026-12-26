package com.vaultflow.shared.ui

import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.brain.install.PhoneModelText
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.vaultflow.shared.ui.theme.LocalVfNowMs
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.ChatBubble
import com.vaultflow.shared.ui.kit.DiffBlock
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Skeleton
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.tone
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Ask as a plain chat: the owner's asks and Saathi's replies (with done / waiting chips and Undo),
 * approval cards with a before/after diff, and a composer pinned at the bottom. Only [AskThread]
 * items appear in the conversation; internal records (assistant updates) live in Settings → Labs.
 * The right rail is the Assistant card (status + Stop / Restart, details folded). Emits intents only.
 */
@Composable
fun AskTab(state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val inboxQueue = LocalVfInboxQueue.current
    val approvalsHeader = tr(S.INBOX_APPROVALS)
    val thread = AskThread.items(state)
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(VfSpace.m),
                contentPadding = PaddingValues(bottom = VfSpace.xxl),
            ) {
                state.message?.let { m -> item(key = "msg") { AskMessageBanner(m, state, onIntent) } }
                if (AskThread.isEmpty(state)) item(key = "empty") { AskEmpty(onIntent) }
                items(thread, key = { it.key }) { t ->
                    when (t) {
                        is AskThreadItem.Past -> PastTurn(t.run, onIntent)
                        is AskThreadItem.Relay -> RelayTurn(t.relay)
                        is AskThreadItem.Latest -> CompanionTurn(t.result, onIntent)
                    }
                }
                if (state.running) item(key = "thinking") { Thinking() }
                state.question?.let { q -> item(key = "question") { AskQuestionCard(q, state.questionAnswer, state.running, onIntent) } } // Slice 8d
                if (state.approvals.isNotEmpty() && inboxQueue) {
                    // Phone: approvals live in the Inbox queue; Ask links there (same cards, same intents).
                    item(key = "appr-link") { ApprovalsInInboxRow(state.approvals.size) }
                } else if (state.approvals.isNotEmpty()) {
                    item(key = "appr-h") { SectionHeader(approvalsHeader, count = state.approvals.size) }
                    items(state.approvals, key = { "appr-" + it.actionId }) { card -> ApprovalCard(card, state, onIntent) }
                }
            }
            Composer(state, onIntent)
        }
        // Phone: the assistant status rail is secondary; it lives on Desk only.
        if (!Vf.compact) Column(Modifier.width(VfSize.inspector).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
            state.brain?.let { AssistantCard(it, onIntent) }
            VfCard {
                Text(tr(S.ASK_HOW_TITLE), style = Vf.type.bodyStrong, color = Vf.colors.text)
                Text(
                    tr(S.ASK_HOW_BODY),
                    style = Vf.type.bodySmall,
                    color = Vf.colors.textMuted,
                    modifier = Modifier.padding(top = VfSpace.xs),
                )
            }
        }
    }
}

/** Example prompts shown before the first ask. Tapping one fills the box; it never sends. */
internal val ASK_EXAMPLES = listOf(S.ASK_EX_EVENING, S.ASK_EX_WATER, S.ASK_EX_LEFT)

@Composable
private fun AskEmpty(onIntent: (VaultFlowIntent) -> Unit) {
    val examples = ASK_EXAMPLES.map { tr(it) }
    EmptyState(EmptyArt.CHAT, tr(S.ASK_EMPTY_TITLE), tr(S.ASK_EMPTY_BODY)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (e in examples) VfChip(e, icon = VfIcons.Sparkle, outlined = true, onClick = { onIntent(AskIntent.InputChanged(e)) })
        }
    }
}

/** The owner's own question as a right-aligned bubble. */
@Composable
private fun QuestionBubble(text: String, meta: String) {
    ChatBubble(text = text, fromCompanion = false, meta = meta)
}

/** One earlier exchange: the question, then the reply with its chips and Undo (when it still applies). */
@Composable
private fun PastTurn(run: AskRunUi, onIntent: (VaultFlowIntent) -> Unit) {
    val nowMs = LocalVfNowMs.current
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        run.question?.let { QuestionBubble(it, tr(S.ASK_YOU) + " \u00B7 " + HumanFormat.due(run.at, nowMs)) }
        ChatBubble(
            text = run.reply ?: if (run.outcome.contains("fail") || run.outcome.contains("unavailable")) AskMessages.NOTHING_CHANGED else tr(S.ASK_DONE_REPLY),
            fromCompanion = true,
            meta = tr(S.ASK_SAATHI),
            footer = {
                OutcomeChips(run.steps, run.canUndo, onUndo = { onIntent(AskIntent.UndoSaga(run.runId)) })
            },
        )
    }
}

/** "Set a reminder · done", "Edit a task · waiting for your OK" as small chips, plus Undo where it exists. */
@Composable
private fun OutcomeChips(steps: List<AskStepUi>, canUndo: Boolean, onUndo: () -> Unit) {
    val shown = steps.filter { stepTone(it.outcome) != Tone.NEUTRAL }
    if (shown.isEmpty() && !canUndo) return
    Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        for (s in shown) StepLine(s)
        if (canUndo) Row { VfButton(tr(S.ASK_UNDO), onUndo, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true) }
    }
}

@Composable
private fun Composer(state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val canSend = !state.running && state.input.isNotBlank()
    // Composer: a flat raised field (no glow).
    Box(Modifier.fillMaxWidth().padding(top = VfSpace.m, bottom = VfSpace.l)) {
        VfTextField(
            value = state.input,
            onValueChange = { onIntent(AskIntent.InputChanged(it)) },
            placeholder = tr(S.ASK_PLACEHOLDER),
            leadingIcon = VfIcons.Sparkle,
            large = true,
            onSubmit = { if (canSend) onIntent(AskIntent.Submit) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (!state.running) com.vaultflow.shared.ui.kit.KeyHint("Enter")
            VfButton(if (state.running) tr(S.ASK_THINKING) else tr(S.ASK_SEND), { onIntent(AskIntent.Submit) }, kind = ButtonKind.PRIMARY, enabled = canSend, compact = true)
        }
    }
}

@Composable
private fun Thinking() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(VfSize.avatar).clip(VfRadius.pill).background(Vf.colors.accentSoft), contentAlignment = Alignment.Center) {
            Icon(VfIcons.Sparkle, tr(S.ASK_THINKING), tint = Vf.colors.accent, modifier = Modifier.size(VfSize.iconS))
        }
        Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
        Column(Modifier.width(VfSize.inspector), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Skeleton(height = 10.dp)
            Skeleton(width = VfSize.inspector / 2, height = 10.dp)
        }
    }
}

@Composable
private fun CompanionTurn(last: AskResultUi, onIntent: (VaultFlowIntent) -> Unit) {
    val text = last.reply ?: AskMessages.forFailure(last.failure) ?: tr(S.ASK_DONE_REPLY)
    var details by remember(last.runId) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        last.question?.let { QuestionBubble(it, tr(S.ASK_YOU)) }
        ChatBubble(
            text = text,
            fromCompanion = true,
            meta = tr(S.ASK_SAATHI) + " \u00B7 " + HumanFormat.outcome(last.outcome),
            footer = {
                Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                    AskFacts(last.facts) // Slice 8d
                    if (last.draftIds.isNotEmpty()) Text(tr(S.ASK_DRAFT_READY), style = Vf.type.bodySmall, color = Vf.colors.accent)
                    for (s in last.steps.filter { stepTone(it.outcome) != Tone.NEUTRAL }) StepLine(s)
                    Row(Modifier.padding(top = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                        if (last.canUndo) VfButton(tr(S.ASK_UNDO), { onIntent(AskIntent.UndoSaga(last.runId)) }, icon = VfIcons.Undo, compact = true)
                        Spacer(Modifier.weight(1f))
                        if (last.steps.isNotEmpty()) DetailsToggle(details) { details = !details }
                    }
                    if (details) TechTrace(last.steps, listOfNotNull(seconds(last.latencyMs)))
                }
            },
        )
    }
}

/** Ask relay: the owner's ask, then the laptop's status-true answer (display-only text). */
@Composable
private fun RelayTurn(r: AskRelayUi) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        QuestionBubble(r.text, if (r.fromThisDevice) tr(S.ASK_YOU) else tr(S.ASK_YOU_PHONE))
        ChatBubble(
            text = r.answerText,
            fromCompanion = true,
            meta = tr(S.ASK_SAATHI) + " \u00B7 " + if (r.status == "pending") tr(S.ASK_ON_LAPTOP) else tr(S.ASK_ANSWERED_LAPTOP),
        )
    }
}

private fun seconds(ms: Long): String = if (ms < 1000) "$ms ms" else "${ms / 1000}.${(ms % 1000) / 100} s"

private fun stepTone(outcome: String): Tone = when {
    outcome.startsWith("auto") -> Tone.SUCCESS
    outcome.startsWith("queued") -> Tone.WARNING
    outcome.startsWith("denied") || outcome.startsWith("rejected") || outcome.contains("failed") -> Tone.DANGER
    else -> Tone.NEUTRAL
}

/** One plain-language line per step: "Set a reminder · done". Technical detail lives in [TechTrace]. */
@Composable
private fun StepLine(s: AskStepUi) {
    val c = Vf.colors
    val tone = stepTone(s.outcome)
    val t = c.tone(tone)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            when (tone) {
                Tone.SUCCESS -> VfIcons.Check
                Tone.WARNING -> VfIcons.Clock
                Tone.DANGER -> VfIcons.Warning
                else -> VfIcons.Search
            },
            contentDescription = null,
            tint = if (tone == Tone.NEUTRAL) c.textFaint else t.fg,
            modifier = Modifier.size(VfSize.iconS),
        )
        Spacer(Modifier.width(VfSpace.s))
        Text(HumanFormat.tool(s.tool), style = Vf.type.bodySmall, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(" \u00B7 ${HumanFormat.outcome(s.outcome)}", style = Vf.type.bodySmall, color = if (tone == Tone.NEUTRAL) c.textMuted else t.fg, modifier = Modifier.weight(1f), maxLines = 1)
        HumanFormat.source(s.sources)?.let { VfChip(it, tone = Tone.WARNING, icon = VfIcons.Shield) }
    }
}

@Composable
private fun DetailsToggle(open: Boolean, onToggle: () -> Unit) {
    VfButton(if (open) tr(S.ASK_HIDE_DETAILS) else tr(S.ASK_DETAILS), onToggle, kind = ButtonKind.GHOST, icon = if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, compact = true)
}

/** Developer trace (step ids, tool names, argument shapes, provenance, risk): only behind "Details". */
@Composable
private fun TechTrace(steps: List<AskStepUi>, extra: List<String> = emptyList()) {
    val c = Vf.colors
    Column(Modifier.fillMaxWidth().clip(VfRadius.m).background(c.sunken).padding(VfSpace.s)) {
        for (s in steps) {
            Text(
                listOfNotNull(
                    "${s.stepId} ${s.tool}",
                    s.outcome,
                    s.risk.lowercase(),
                    s.argShape.takeIf { it.isNotBlank() },
                    s.sources.takeIf { it.isNotEmpty() }?.joinToString(","),
                    s.note.takeIf { it.isNotBlank() },
                ).joinToString(" \u00B7 "),
                style = Vf.type.mono,
                color = c.textMuted,
            )
        }
        for (e in extra) Text(e, style = Vf.type.mono, color = c.textFaint)
    }
}
private fun riskTone(risk: String): Tone = when (risk) {
    "LOW", "READ", "CREATE" -> Tone.SUCCESS
    "MEDIUM", "MUTATE" -> Tone.WARNING
    else -> Tone.DANGER
}

/** Ask's feedback line (approved · Undo, model install, errors); also shown on the phone Inbox queue. */
@Composable
internal fun AskMessageBanner(m: String, state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Banner(m, tone = Tone.INFO) {
        // Phone §3.1: the Brain rail is hidden below 600 dp, so the install action lives in the banner.
        if (PhoneModelText.offersInstall(m)) {
            VfButton(PhoneModelText.INSTALL_ACTION, { onIntent(AskIntent.BrainStart) }, kind = ButtonKind.AI, compact = true)
        }
        state.lastApprovalSagaId?.let { saga ->
            VfButton(tr(S.ASK_UNDO_APPROVAL), { onIntent(AskIntent.UndoSaga(saga)) }, icon = VfIcons.Undo, compact = true)
        }
        VfButton(tr(S.C_OK), { onIntent(AskIntent.DismissMessage) }, kind = ButtonKind.GHOST, compact = true)
    }
}

@Composable
private fun ApprovalsInInboxRow(n: Int) {
    val navigate = LocalVfNavigate.current
    Banner(tr(S.ASK_IN_INBOX, n), tone = Tone.INFO, icon = VfIcons.Inbox) {
        VfButton(tr(S.INBOX_OPEN), { navigate(VaultFlowTab.INBOX.name) }, kind = ButtonKind.PRIMARY, compact = true)
    }
}

@Composable
internal fun ApprovalCard(card: ApprovalCardUi, state: AskUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val t = c.tone(riskTone(card.risk))
    val nowMs = LocalVfNowMs.current
    val busy = card.actionId in state.deciding || runKey(card.runId) in state.deciding // audit #6
    VfSurface(Modifier.fillMaxWidth().animateContentSize(VfMotion.expand), raised = true, borderColor = t.fg.copy(alpha = 0.35f)) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.l)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(VfIcons.Shield, null, tint = t.fg, modifier = Modifier.size(VfSize.iconM))
                Spacer(Modifier.width(VfSpace.s))
                Text(HumanFormat.tool(card.tool), style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                VfChip(HumanFormat.risk(card.risk), tone = riskTone(card.risk))
                // Phone: expiry moves to the caption line (max two chips; title keeps its width).
                if (!Vf.compact) {
                    Spacer(Modifier.width(VfSpace.xs))
                    VfChip("Expires ${HumanFormat.due(card.expiresAt, LocalVfNowMs.current)}", icon = VfIcons.Clock)
                }
            }
            if (Vf.compact) Text("Expires ${HumanFormat.due(card.expiresAt, LocalVfNowMs.current)}", style = Vf.type.caption, color = c.textFaint)
            Text(
                listOfNotNull(card.why.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }, HumanFormat.source(card.sources), HumanFormat.riskDetail(card.risk)).joinToString(" · ")
                    .ifEmpty { "You asked for this change" },
                style = Vf.type.caption,
                color = c.textMuted,
                modifier = Modifier.padding(top = VfSpace.xs, bottom = VfSpace.m),
            )
            DiffBlock(card.before.map { HumanFormat.diffLine(it, nowMs) }, card.after.map { HumanFormat.diffLine(it, nowMs) })
            card.previewError?.let {
                Banner("Cannot apply as-is: $it", tone = Tone.DANGER, modifier = Modifier.padding(top = VfSpace.s))
            }
            if (state.editingActionId == card.actionId) {
                Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    for ((k, v) in state.editDraft) {
                        VfTextField(value = v, onValueChange = { onIntent(AskIntent.EditArg(k, it)) }, placeholder = "", label = k, modifier = Modifier.fillMaxWidth())
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        VfButton(tr(S.ASK_SAVE_APPROVE), { onIntent(AskIntent.SaveEdit) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, enabled = !busy)
                        VfButton(tr(S.C_CANCEL), { onIntent(AskIntent.CancelEdit) }, kind = ButtonKind.GHOST)
                    }
                }
            } else {
                Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfButton(tr(S.ASK_APPROVE), { onIntent(AskIntent.Approve(card.actionId)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, enabled = card.previewError == null && !busy)
                    VfButton(tr(S.ASK_EDIT), { onIntent(AskIntent.StartEdit(card.actionId)) }, icon = VfIcons.Edit, enabled = !busy)
                    VfButton(tr(S.ASK_REJECT), { onIntent(AskIntent.Reject(card.actionId)) }, kind = ButtonKind.GHOST, icon = VfIcons.Close, enabled = !busy)
                    if (state.approvals.count { it.runId == card.runId } > 1) {
                        Spacer(Modifier.weight(1f))
                        VfButton(tr(S.ASK_APPROVE_ALL), { onIntent(AskIntent.ApproveRun(card.runId)) }, kind = ButtonKind.GHOST, enabled = !busy)
                    }
                }
            }
        }
    }
}

/** Plain status word for the assistant: Ready / Starting / Off. */
internal fun assistantStatusWord(server: ServerStatus): S = when (server) {
    ServerStatus.READY -> S.ASK_READY
    ServerStatus.STARTING -> S.ASK_STARTING
    else -> S.ASK_OFF
}

/** Right rail on Desk: one status line + Stop / Restart; model name and timings only under "Details". */
@Composable
private fun AssistantCard(b: BrainStatus, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val ready = b.server == ServerStatus.READY
    val starting = b.server == ServerStatus.STARTING
    var details by remember { mutableStateOf(false) }
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(VfSize.dot + VfSpace.xxs).clip(VfRadius.pill).background(if (ready) c.success else if (starting) c.warning else c.textFaint))
            Spacer(Modifier.width(VfSpace.s))
            Text(tr(S.ASK_PANEL), style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
            VfChip(tr(assistantStatusWord(b.server)), tone = if (ready) Tone.SUCCESS else Tone.NEUTRAL)
        }
        // Phone with an unpinned manifest: no Start / Restart (nothing can be installed yet); Details says why.
        if (PhoneModelText.showsBrainControls(b.detail)) Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            if (ready || starting) {
                VfButton(tr(S.ASK_STOP), { onIntent(AskIntent.BrainStop) }, compact = true)
                VfButton(tr(S.ASK_RESTART), { onIntent(AskIntent.BrainRestart) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
            } else {
                VfButton(tr(S.ASK_START), { onIntent(AskIntent.BrainStart) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Play, compact = true)
            }
        }
        Row(Modifier.padding(top = VfSpace.xs)) { DetailsToggle(details) { details = !details } }
        if (details) {
            val stats = listOfNotNull(
                b.modelId.ifBlank { null },
                "file ${b.model.name.lowercase()}",
                "attached".takeIf { b.attached },
                b.lastLatencyMs?.let { "last $it ms" },
                b.lastTokensPerSecond?.let { "${(it * 10).toInt() / 10.0} tok/s" },
                b.detail,
            )
            Column(Modifier.fillMaxWidth().clip(VfRadius.m).background(c.sunken).padding(VfSpace.s)) {
                for (l in stats) Text(l, style = Vf.type.mono, color = c.textMuted)
            }
            if (PhoneModelText.showsBrainControls(b.detail)) {
                VfButton("Check file", { onIntent(AskIntent.BrainRefresh) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true, modifier = Modifier.padding(top = VfSpace.xs))
            }
        }
    }
}
