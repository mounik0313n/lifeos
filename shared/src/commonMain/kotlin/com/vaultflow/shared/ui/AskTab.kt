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
 * Ask / Agent Console (Slice 8c) as a chat: companion reply bubbles with a compact plan trace,
 * approval cards with a before/after diff, history, and a composer pinned at the bottom.
 * The right rail shows brain status. Emits intents only.
 */
@Composable
fun AskTab(state: AskUiState, onIntent: (VaultFlowIntent) -> Unit, updates: BrainUpdatesUiState? = null) {
    val inboxQueue = LocalVfInboxQueue.current
    val approvalsHeader = tr(S.INBOX_APPROVALS)
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(VfSpace.m),
                contentPadding = PaddingValues(bottom = VfSpace.xxl),
            ) {
                state.message?.let { m -> item(key = "msg") { AskMessageBanner(m, state, onIntent) } }
                val last = state.last
                if (last == null && state.approvals.isEmpty() && state.history.isEmpty() && state.relay.isEmpty() && !state.running) {
                    item(key = "empty") {
                        EmptyState(EmptyArt.CHAT, "Ask your companion", "Plans run on this device. Anything that changes your data waits for your approval.")
                    }
                }
                // Ask relay (proposed): asks answered by the laptop over sync, oldest first, like a chat thread.
                items(state.relay.asReversed(), key = { "relay-" + it.askId }) { r -> RelayTurn(r) }
                if (last != null) item(key = "last") { CompanionTurn(last, onIntent) }
                if (state.running) item(key = "thinking") { Thinking() }
                state.question?.let { q -> item(key = "question") { AskQuestionCard(q, state.questionAnswer, state.running, onIntent) } } // Slice 8d
                if (state.approvals.isNotEmpty() && inboxQueue) {
                    // Phone: approvals live in the Inbox queue; Ask links there (same cards, same intents).
                    item(key = "appr-link") { ApprovalsInInboxRow(state.approvals.size) }
                } else if (state.approvals.isNotEmpty()) {
                    item(key = "appr-h") { SectionHeader(approvalsHeader, count = state.approvals.size) }
                    items(state.approvals, key = { "appr-" + it.actionId }) { card -> ApprovalCard(card, state, onIntent) }
                }
                if (state.history.isNotEmpty()) {
                    item(key = "hist-h") { SectionHeader("Earlier runs", count = state.history.size) }
                    items(state.history, key = { "run-" + it.runId }) { run -> RunRow(run, state.expandedRunId == run.runId, onIntent) }
                }
                // Slice 9c: Brain / Updates (active versions, candidates + eval report, approve / reject, gates, rollback).
                updates?.let { u -> item(key = "updates") { BrainUpdatesSection(u, onIntent) } }
            }
            Composer(state, onIntent)
        }
        // Phone: the brain status rail is secondary; it lives in Settings / Desk only.
        if (!Vf.compact) Column(Modifier.width(VfSize.inspector).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
            state.brain?.let { BrainCard(it, onIntent) }
            VfCard {
                Text("How Ask works", style = Vf.type.bodyStrong, color = Vf.colors.text)
                Text(
                    "The planner sees only what you wrote. Notifications, OCR and notes go through a quarantined reader. Creates are auto-committed and undoable; edits and deletes always ask.",
                    style = Vf.type.bodySmall,
                    color = Vf.colors.textMuted,
                    modifier = Modifier.padding(top = VfSpace.xs),
                )
            }
        }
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
            VfButton(if (state.running) "Thinking…" else "Ask", { onIntent(AskIntent.Submit) }, kind = ButtonKind.PRIMARY, enabled = canSend, compact = true)
        }
    }
}

@Composable
private fun Thinking() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(VfSize.avatar).clip(VfRadius.pill).background(Vf.colors.accentSoft), contentAlignment = Alignment.Center) {
            Icon(VfIcons.Sparkle, "Thinking", tint = Vf.colors.accent, modifier = Modifier.size(VfSize.iconS))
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
    val text = last.reply ?: AskMessages.forFailure(last.failure) ?: "Done. Here is what I did."
    var details by remember(last.runId) { mutableStateOf(false) }
    ChatBubble(
        text = text,
        fromCompanion = true,
        meta = "Companion \u00B7 ${HumanFormat.outcome(last.outcome)} \u00B7 ${seconds(last.latencyMs)}",
        footer = {
            Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                AskFacts(last.facts) // Slice 8d
                if (last.draftIds.isNotEmpty()) Text("Draft plan ready: accept it in the Plan tab.", style = Vf.type.bodySmall, color = Vf.colors.accent)
                for (s in last.steps) StepLine(s)
                Row(Modifier.padding(top = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                    if (last.canUndo) VfButton("Undo this run", { onIntent(AskIntent.UndoSaga(last.runId)) }, icon = VfIcons.Undo, compact = true)
                    Spacer(Modifier.weight(1f))
                    DetailsToggle(details) { details = !details }
                }
                if (details) TechTrace(last.steps, listOfNotNull(last.failure?.let { "failure $it" }, "outcome ${last.outcome}", "run ${last.runId}"))
            }
        },
    )
}

/** Ask relay: the owner's ask, then the laptop's status-true answer (display-only text). */
@Composable
private fun RelayTurn(r: AskRelayUi) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        ChatBubble(text = r.text, fromCompanion = false, meta = if (r.fromThisDevice) "You" else "You, from your phone")
        ChatBubble(
            text = r.answerText,
            fromCompanion = true,
            meta = "Companion \u00B7 " + if (r.status == "pending") "on your laptop" else "answered on your laptop",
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
    VfButton(if (open) "Hide details" else "Details", onToggle, kind = ButtonKind.GHOST, icon = if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, compact = true)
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

@Composable
private fun RunRow(run: AskRunUi, expanded: Boolean, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfSurface(Modifier.fillMaxWidth().animateContentSize(VfMotion.expand)) {
        Column(Modifier.fillMaxWidth().clickable { onIntent(AskIntent.ToggleRun(run.runId)) }.padding(horizontal = VfSpace.l, vertical = VfSpace.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (expanded) VfIcons.ChevronDown else VfIcons.ChevronRight, null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconS))
                Spacer(Modifier.width(VfSpace.s))
                Text(HumanFormat.due(run.at, LocalVfNowMs.current), style = Vf.type.time, color = c.textMuted)
                Spacer(Modifier.width(VfSpace.m))
                Text(
                    run.steps.joinToString(", ") { HumanFormat.tool(it.tool) }.ifEmpty { "No actions" },
                    style = Vf.type.bodySmall,
                    color = c.text,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(VfSpace.s))
                VfChip(HumanFormat.outcome(run.outcome), tone = stepTone(run.outcome))
            }
            if (expanded) {
                Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                    for (s in run.steps) StepLine(s)
                    if (run.canUndo) Row { VfButton("Undo run", { onIntent(AskIntent.UndoSaga(run.runId)) }, icon = VfIcons.Undo, compact = true) }
                    TechTrace(run.steps, listOf("${seconds(run.latencyMs)} · ${run.model}"))
                }
            }
        }
    }
}

@Composable
private fun BrainCard(b: BrainStatus, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val ready = b.server == ServerStatus.READY
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(VfSize.dot + VfSpace.xxs).clip(VfRadius.pill).background(if (ready) c.success else if (b.server == ServerStatus.STARTING) c.warning else c.textFaint))
            Spacer(Modifier.width(VfSpace.s))
            Text("Brain", style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
            VfChip(b.server.name.lowercase(), tone = if (ready) Tone.SUCCESS else Tone.NEUTRAL)
        }
        Text(b.modelId.ifBlank { "local model" }, style = Vf.type.mono, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.s))
        val stats = listOfNotNull(
            "model ${b.model.name.lowercase()}",
            "attached".takeIf { b.attached },
            b.lastLatencyMs?.let { "last $it ms" },
            b.lastTokensPerSecond?.let { "${(it * 10).toInt() / 10.0} tok/s" },
        ).joinToString(" · ")
        Text(stats, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs))
        b.detail?.let { Text(it, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs)) }
        // Phone with an unpinned manifest: no Start / Verify (nothing can be installed yet); the detail line says why.
        if (PhoneModelText.showsBrainControls(b.detail)) Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            if (b.server == ServerStatus.READY || b.server == ServerStatus.STARTING) {
                VfButton("Stop", { onIntent(AskIntent.BrainStop) }, compact = true)
            } else {
                VfButton("Start", { onIntent(AskIntent.BrainStart) }, kind = ButtonKind.AI, icon = VfIcons.Play, compact = true)
            }
            VfButton("Verify", { onIntent(AskIntent.BrainRefresh) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
        }
    }
}
