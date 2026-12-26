package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.brain.PlanParser
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.selfupdate.BrainComponent
import com.vaultflow.shared.brain.selfupdate.BrainVersion
import com.vaultflow.shared.brain.selfupdate.FewShotArtifact
import com.vaultflow.shared.brain.selfupdate.ModelFileArtifact
import com.vaultflow.shared.brain.selfupdate.PromptArtifact
import com.vaultflow.shared.brain.selfupdate.ReflexHeadArtifact
import com.vaultflow.shared.brain.selfupdate.SelfUpdateService
import com.vaultflow.shared.brain.selfupdate.VersionStage
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------------------------
// State (Slice 9c, ARCHITECTURE §15 "Brain / Updates")
// ---------------------------------------------------------------------------------------------

data class ActiveVersionUi(val component: String, val key: String, val label: String, val tag: String, val sinceMs: Long?, val canRollBack: Boolean)

data class VersionRowUi(
    val id: String,
    val tag: String,
    val component: String,
    val key: String,
    val stage: String,
    val approval: String,
    val reason: String,
    val stageReason: String,
    /** One line per suite, e.g. `golden 148/150 PASS`, plus latency delta. */
    val report: List<String>,
    val reportPass: Boolean?,
    val needsApproval: Boolean,
    /** `+ line` / `- line` against the active version (prompt / few-shot only). */
    val diff: List<String>,
)

data class StageHistoryUi(val tag: String, val from: String, val to: String, val reason: String, val atMs: Long)

data class BrainUpdatesUiState(
    val active: List<ActiveVersionUi> = emptyList(),
    val pipeline: List<VersionRowUi> = emptyList(),
    val history: List<StageHistoryUi> = emptyList(),
    val running: Boolean = false,
    val message: String? = null,
    val editingPrompt: Boolean = false,
    val promptDraft: String = "",
    /** How many updates this device has proposed so far (baselines excluded). */
    val proposedCount: Int = 0,
)

sealed interface UpdatesIntent : VaultFlowIntent {
    data object RunGatesNow : UpdatesIntent
    data object JudgeNow : UpdatesIntent
    data class Approve(val versionId: String) : UpdatesIntent
    data class Reject(val versionId: String) : UpdatesIntent
    data class RollbackToPrevious(val component: String, val key: String) : UpdatesIntent
    data object StartPromptEdit : UpdatesIntent
    data class PromptDraftChanged(val text: String) : UpdatesIntent
    data object ProposePrompt : UpdatesIntent
    data object CancelPromptEdit : UpdatesIntent
    data object DismissMessage : UpdatesIntent
}

/** Slice 9c part of [VaultFlowIntentHandler]: every [UpdatesIntent] → one runtime call. */
internal fun handleUpdatesIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: UpdatesIntent): Job? = when (intent) {
    UpdatesIntent.RunGatesNow -> scope.launch { runtime.runEvalGatesNow() }
    UpdatesIntent.JudgeNow -> scope.launch { runtime.judgeRecentRuns() }
    is UpdatesIntent.Approve -> scope.launch { runtime.approveBrainVersion(intent.versionId) }
    is UpdatesIntent.Reject -> scope.launch { runtime.rejectBrainVersion(intent.versionId) }
    is UpdatesIntent.RollbackToPrevious -> scope.launch { runtime.rollbackBrainToPrevious(intent.component, intent.key) }
    UpdatesIntent.StartPromptEdit -> scope.launch { runtime.startPromptEdit() }
    is UpdatesIntent.PromptDraftChanged -> {
        runtime.updateUi { it.copy(brainUpdates = it.brainUpdates.copy(promptDraft = intent.text)) }
        null
    }
    UpdatesIntent.ProposePrompt -> scope.launch { runtime.proposePromptDraft() }
    UpdatesIntent.CancelPromptEdit -> {
        runtime.updateUi { it.copy(brainUpdates = it.brainUpdates.copy(editingPrompt = false, promptDraft = "")) }
        null
    }
    UpdatesIntent.DismissMessage -> {
        runtime.updateUi { it.copy(brainUpdates = it.brainUpdates.copy(message = null)) }
        null
    }
}

// ---------------------------------------------------------------------------------------------
// Read model
// ---------------------------------------------------------------------------------------------

object BrainUpdatesReadModel {
    private const val MAX_DIFF_LINES = 40
    private const val MAX_HISTORY = 20

    fun build(service: SelfUpdateService, node: String, history: List<StageHistoryUi>, prev: BrainUpdatesUiState): BrainUpdatesUiState {
        val all = service.versions()
        val mine = all.filter { it.scope == "*" || it.scope == node }
        val active = mutableListOf<ActiveVersionUi>()
        fun slotRow(c: BrainComponent, key: String, label: String) {
            val a = mine.filter { it.component == c && it.key == key && it.stage == VersionStage.ACTIVE }.maxWithOrNull(compareBy({ it.stageHlc }, { it.id }))
            active += ActiveVersionUi(c.code, key, label, a?.tag ?: PlannerPromptSet.BUILTIN_TAG, a?.stageAt, canRollBack = a != null && a.stageReason != "proposed")
        }
        slotRow(BrainComponent.PLANNER_PROMPT, "planner", "Planner prompt")
        slotRow(BrainComponent.FEW_SHOT, "planner", "Few-shot examples")
        for (h in listOf("kind", "area", "urgent")) slotRow(BrainComponent.REFLEX_HEAD, h, "Reflex $h")
        mine.filter { it.component == BrainComponent.MODEL_FILE }.map { it.key }.distinct().forEach { slotRow(BrainComponent.MODEL_FILE, it, "Model $it") }

        val promptSet = service.activePromptSet()
        val pipeline = mine.filter { it.stage == VersionStage.CANDIDATE || it.stage == VersionStage.SHADOW || it.stage == VersionStage.CANARY }
            .sortedByDescending { it.createdAt }
            .map { v -> row(v, promptSet) }
        return prev.copy(
            active = active, pipeline = pipeline, history = history.take(MAX_HISTORY),
            proposedCount = mine.count { it.node == node && it.reason != SelfUpdateService.REASON_BASELINE },
        )
    }

    private fun row(v: BrainVersion, active: PlannerPromptSet): VersionRowUi {
        val r = v.evalReport
        val lines = r?.suites.orEmpty().map { s ->
            "${s.suite} ${s.passed}/${s.total} ${if (s.pass) "PASS" else "FAIL"}" + (if (s.note.isNotBlank()) " (${s.note})" else "") +
                (if (s.failures.isNotEmpty()) " fails: ${s.failures.take(4).joinToString(",")}" else "")
        } + listOfNotNull(
            r?.latencyDeltaPct?.let { "latency ${if (it >= 0) "+" else ""}${(it * 10).toInt() / 10.0}% (median ${r.candidateMedianMs} vs ${r.activeMedianMs} ms)" },
            r?.reflex?.let { "precision@τ_auto cand=${it.candidatePrecision ?: "-"} active=${it.activePrecision ?: "-"} · coverage cand=${it.candidateCoverage} active=${it.activeCoverage} · n=${it.validation}" },
            r?.takeIf { it.suites.isEmpty() }?.let { "eval: ${it.code}" },
        )
        return VersionRowUi(
            id = v.id, tag = v.tag, component = v.component.code, key = v.key, stage = v.stage.code, approval = v.approval,
            reason = v.reason, stageReason = v.stageReason, report = lines, reportPass = r?.pass,
            needsApproval = v.component.needsOwnerApproval && v.approval == SelfUpdateService.APPROVAL_PENDING && v.stage == VersionStage.CANDIDATE,
            diff = diff(v, active),
        )
    }

    fun diff(v: BrainVersion, active: PlannerPromptSet): List<String> = when (val a = v.artifact) {
        is PromptArtifact -> lineDiff(active.instructions.lines(), a.instructions.lines())
        is FewShotArtifact -> {
            fun label(user: String, assistant: String): String {
                val req = user.lines().lastOrNull { it.startsWith("REQUEST:") }?.removePrefix("REQUEST:")?.trim() ?: "?"
                val tools = (PlanParser.parse(assistant) as? PlanParser.Parsed.Ok)?.plan?.steps?.joinToString("+") { it.tool }.orEmpty().ifEmpty { "reply" }
                return "\"$req\" → $tools"
            }
            lineDiff(active.fewShots.map { label(it.user, it.assistant) }, a.examples.map { label(it.user, it.assistant) })
        }
        is ReflexHeadArtifact -> listOf("head ${a.head} v${a.headVersion} τ_auto=${a.tauAuto} τ_ask=${a.tauAsk} T=${a.temp}")
        is ModelFileArtifact -> listOf("model ${a.modelId} ${a.version} sha256 ${a.sha256.take(12)}…")
        null -> emptyList()
    }

    private fun lineDiff(old: List<String>, new: List<String>): List<String> {
        val oldSet = old.toSet()
        val newSet = new.toSet()
        return (old.filter { it !in newSet }.map { "- $it" } + new.filter { it !in oldSet }.map { "+ $it" }).take(MAX_DIFF_LINES)
    }
}

// ---------------------------------------------------------------------------------------------
// Composables: Settings → Labs summary ("Assistant updates": count + last result) and its details
// ---------------------------------------------------------------------------------------------

/** Plain words for the newest stage change ("Kept the current version"), or null when there is none. */
internal fun lastUpdateResult(s: BrainUpdatesUiState): String? {
    val h = s.history.firstOrNull() ?: return null
    val what = when (h.to) {
        "active" -> "Started using a new version"
        "rejected", "rolled_back" -> "Kept the current version"
        "shadow", "canary" -> "Trying a new version quietly"
        "retired" -> "Replaced an older version"
        else -> "Checking a new version"
    }
    return "$what \u00B7 ${IstFormatter.formatShort(h.atMs)}"
}

/** Settings → Labs: one row with the count and the last result; the full audit view folds out under Details. */
@Composable
fun AssistantUpdatesCard(s: BrainUpdatesUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Assistant updates", style = Vf.type.bodyStrong, color = c.text)
                Text(
                    listOfNotNull("${s.proposedCount} so far", lastUpdateResult(s) ?: "No updates yet").joinToString(" \u00B7 "),
                    style = Vf.type.caption,
                    color = c.textMuted,
                )
            }
            VfButton(if (open) "Hide" else "Details", { open = !open }, kind = ButtonKind.GHOST, icon = if (open) VfIcons.ChevronDown else VfIcons.ChevronRight, compact = true)
        }
        if (open) Column(Modifier.padding(top = VfSpace.m)) { BrainUpdatesSection(s, onIntent) }
    }
}

@Composable
fun BrainUpdatesSection(s: BrainUpdatesUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfCard {
        // Phone: the three actions go on their own row under the title (no squeezed title column).
        if (Vf.compact) {
            Text("Assistant updates", style = Vf.type.title, color = c.text)
            Text("Every update is tested before it is used.", style = Vf.type.caption, color = c.textFaint)
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = if (Vf.compact) Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()) else Modifier) {
            if (!Vf.compact) Column(Modifier.weight(1f)) {
                Text("Assistant updates", style = Vf.type.title, color = c.text)
                Text("Every update is tested before it is used.", style = Vf.type.caption, color = c.textFaint)
            }
            VfButton("Judge", { onIntent(UpdatesIntent.JudgeNow) }, kind = ButtonKind.GHOST, enabled = !s.running, compact = true)
            VfButton("Edit prompt", { onIntent(UpdatesIntent.StartPromptEdit) }, kind = ButtonKind.GHOST, icon = VfIcons.Edit, compact = true)
            Spacer(Modifier.width(VfSpace.xs))
            VfButton(
                if (s.running) "Running\u2026" else "Run eval gates now",
                { onIntent(UpdatesIntent.RunGatesNow) },
                kind = ButtonKind.AI,
                icon = VfIcons.Shield,
                enabled = !s.running,
                compact = true,
            )
        }
        s.message?.let { m ->
            Banner(m, tone = Tone.INFO, modifier = Modifier.padding(top = VfSpace.s)) {
                VfButton("OK", { onIntent(UpdatesIntent.DismissMessage) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        if (s.editingPrompt) {
            Column(Modifier.padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfTextField(
                    value = s.promptDraft,
                    onValueChange = { onIntent(UpdatesIntent.PromptDraftChanged(it)) },
                    placeholder = "Planner instructions",
                    label = "Planner instructions (tools are always added by code)",
                    singleLine = false,
                    textStyle = Vf.type.mono,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfButton("Propose as candidate", { onIntent(UpdatesIntent.ProposePrompt) }, kind = ButtonKind.PRIMARY, compact = true)
                    VfButton("Cancel", { onIntent(UpdatesIntent.CancelPromptEdit) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        Text("ACTIVE", style = Vf.type.overline, color = c.textMuted)
        for (a in s.active) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Text(a.label, style = Vf.type.bodySmall, color = c.text, modifier = Modifier.weight(1f))
                a.sinceMs?.let { Text("since ${IstFormatter.formatShort(it)}", style = Vf.type.caption, color = c.textFaint) }
                Spacer(Modifier.width(VfSpace.s))
                VfChip(a.tag, tone = if (a.canRollBack) Tone.AI else Tone.NEUTRAL)
                if (a.canRollBack) {
                    VfButton("Roll back", { onIntent(UpdatesIntent.RollbackToPrevious(a.component, a.key)) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
                }
            }
        }
        if (s.pipeline.isNotEmpty()) {
            Text("CANDIDATES", style = Vf.type.overline, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.m, bottom = VfSpace.xs))
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) { for (v in s.pipeline) VersionCard(v, onIntent) }
        }
        if (s.history.isNotEmpty()) {
            Text("STAGE HISTORY", style = Vf.type.overline, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.m, bottom = VfSpace.xs))
            for (h in s.history) {
                Row(Modifier.padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                    Text(IstFormatter.formatShort(h.atMs), style = Vf.type.time, color = c.textFaint, modifier = Modifier.width(VfSpace.huge + VfSpace.xxl))
                    Text("${h.tag}: ${h.from} \u2192 ${h.to}", style = Vf.type.bodySmall, color = if (h.to == "rolled_back") c.danger else c.text)
                    Text("  ${h.reason}", style = Vf.type.caption, color = c.textFaint)
                }
            }
        }
    }
}

@Composable
private fun VersionCard(v: VersionRowUi, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val border = when (v.reportPass) {
        true -> c.success.copy(alpha = 0.4f)
        false -> c.danger.copy(alpha = 0.4f)
        null -> c.border
    }
    VfSurface(Modifier.fillMaxWidth(), color = c.sunken, borderColor = border) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.xxs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                Text("${v.component}/${v.key}", style = Vf.type.bodyStrong, color = c.text)
                VfChip(v.tag, tone = Tone.AI)
                VfChip(v.stage, tone = Tone.INFO)
                VfChip(
                    v.approval,
                    tone = if (v.needsApproval) Tone.WARNING else Tone.NEUTRAL,
                )
                v.reportPass?.let { VfChip(if (it) "gates pass" else "gates fail", tone = if (it) Tone.SUCCESS else Tone.DANGER, icon = if (it) VfIcons.Check else VfIcons.Warning) }
            }
            Text("${v.reason} \u00B7 ${v.stageReason}", style = Vf.type.caption, color = c.textFaint)
            for (l in v.report) {
                val col = when {
                    l.contains(" FAIL") -> c.danger
                    l.contains(" PASS") -> c.success
                    else -> c.textMuted
                }
                Text(l, style = Vf.type.mono, color = col)
            }
            if (v.diff.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().padding(top = VfSpace.xs).clip(VfRadius.s).background(c.surface).padding(VfSpace.s)) {
                    for (d in v.diff) {
                        Text(
                            d,
                            style = Vf.type.mono,
                            color = when {
                                d.startsWith("+") -> c.success
                                d.startsWith("-") -> c.danger
                                else -> c.text
                            },
                        )
                    }
                }
            }
            if (v.needsApproval) {
                Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfButton("Approve", { onIntent(UpdatesIntent.Approve(v.id)) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check, compact = true)
                    VfButton("Reject", { onIntent(UpdatesIntent.Reject(v.id)) }, kind = ButtonKind.GHOST, icon = VfIcons.Close, compact = true)
                }
            }
        }
    }
}