package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
        return prev.copy(active = active, pipeline = pipeline, history = history.take(MAX_HISTORY))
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
// Composable (Ask tab section on Desk + phone)
// ---------------------------------------------------------------------------------------------

@Composable
fun BrainUpdatesSection(s: BrainUpdatesUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Brain / Updates", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Button(enabled = !s.running, onClick = { onIntent(UpdatesIntent.RunGatesNow) }) {
                    Text(if (s.running) "Running…" else "Run eval gates now")
                }
                Spacer(Modifier.width(4.dp))
                TextButton(enabled = !s.running, onClick = { onIntent(UpdatesIntent.JudgeNow) }) { Text("Judge") }
                TextButton(onClick = { onIntent(UpdatesIntent.StartPromptEdit) }) { Text("Edit prompt") }
            }
            s.message?.let { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onIntent(UpdatesIntent.DismissMessage) }) { Text("OK") }
                }
            }
            if (s.editingPrompt) {
                OutlinedTextField(
                    value = s.promptDraft,
                    onValueChange = { onIntent(UpdatesIntent.PromptDraftChanged(it)) },
                    label = { Text("Planner instructions (tools are always added by code)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    Button(onClick = { onIntent(UpdatesIntent.ProposePrompt) }) { Text("Propose as candidate") }
                    TextButton(onClick = { onIntent(UpdatesIntent.CancelPromptEdit) }) { Text("Cancel") }
                }
            }
            Text("Active", fontWeight = FontWeight.Medium)
            for (a in s.active) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val since = a.sinceMs?.let { " since ${IstFormatter.formatShort(it)}" }.orEmpty()
                    Text("${a.label}: ${a.tag}$since", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    if (a.canRollBack) {
                        TextButton(onClick = { onIntent(UpdatesIntent.RollbackToPrevious(a.component, a.key)) }) { Text("Roll back to previous") }
                    }
                }
            }
            if (s.pipeline.isNotEmpty()) Text("Candidates", fontWeight = FontWeight.Medium)
            for (v in s.pipeline) VersionCard(v, onIntent)
            if (s.history.isNotEmpty()) {
                Text("Rollback / stage history", fontWeight = FontWeight.Medium)
                for (h in s.history) {
                    val color = if (h.to == "rolled_back") Color(0xFFB00020) else Color.Unspecified
                    Text("${IstFormatter.formatShort(h.atMs)} ${h.tag}: ${h.from} → ${h.to} (${h.reason})", style = MaterialTheme.typography.labelSmall, color = color)
                }
            }
        }
    }
}

@Composable
private fun VersionCard(v: VersionRowUi, onIntent: (VaultFlowIntent) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text("${v.component}/${v.key} ${v.tag} · ${v.stage} · ${v.stageReason}", fontWeight = FontWeight.Medium)
            Text("reason: ${v.reason} · approval: ${v.approval}", style = MaterialTheme.typography.labelSmall)
            for (l in v.report) {
                val c = when {
                    l.contains(" FAIL") -> Color(0xFFB00020)
                    l.contains(" PASS") -> Color(0xFF1B5E20)
                    else -> Color.Unspecified
                }
                Text(l, style = MaterialTheme.typography.labelSmall, color = c)
            }
            for (d in v.diff) Text(d, style = MaterialTheme.typography.labelSmall)
            if (v.needsApproval) {
                Row {
                    Button(onClick = { onIntent(UpdatesIntent.Approve(v.id)) }) { Text("Approve") }
                    Spacer(Modifier.width(4.dp))
                    OutlinedButton(onClick = { onIntent(UpdatesIntent.Reject(v.id)) }) { Text("Reject") }
                }
            }
        }
    }
}
