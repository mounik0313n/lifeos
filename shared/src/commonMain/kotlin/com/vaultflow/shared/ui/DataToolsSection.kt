package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.datatools.DataRemoval
import com.vaultflow.shared.datatools.StarterAdd
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Settings → Data (owner decision 2026-12-26): starter pack and test-data clean-up. */
data class DataToolsUiState(
    /** null = not checked yet. */
    val starterActive: Boolean? = null,
    val confirm: DataConfirm? = null,
    val message: String? = null,
    /** Saga of the last removal: one Undo puts all of it back. */
    val undoSagaId: String? = null,
    val busy: Boolean = false,
)

sealed interface DataConfirm {
    data object AddStarter : DataConfirm
    data object RemoveStarter : DataConfirm
    data class RemoveTest(val count: Int, val firstTitles: List<String>) : DataConfirm
}

sealed interface DataToolsIntent : VaultFlowIntent {
    data object Refresh : DataToolsIntent
    data object AskAddStarter : DataToolsIntent
    data object AskRemoveStarter : DataToolsIntent
    data object ScanTestData : DataToolsIntent
    data object Confirm : DataToolsIntent
    data object Cancel : DataToolsIntent
    data object Undo : DataToolsIntent
}

/** Intent → [com.vaultflow.shared.datatools.DataToolsService] (EventStore events only) → state. */
internal object DataToolsIntents {
    fun handle(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: DataToolsIntent): Job? {
        fun set(f: (DataToolsUiState) -> DataToolsUiState) = runtime.updateUi { it.copy(dataTools = f(it.dataTools)) }
        return when (intent) {
            DataToolsIntent.Refresh -> scope.launch { val a = runtime.dataTools().starterActive(); set { it.copy(starterActive = a) } }
            DataToolsIntent.AskAddStarter -> { set { it.copy(confirm = DataConfirm.AddStarter, message = null) }; null }
            DataToolsIntent.AskRemoveStarter -> { set { it.copy(confirm = DataConfirm.RemoveStarter, message = null) }; null }
            DataToolsIntent.Cancel -> { set { it.copy(confirm = null) }; null }
            DataToolsIntent.ScanTestData -> scope.launch {
                val s = runtime.dataTools().scanTestData()
                set { if (s.count == 0) it.copy(confirm = null, message = "No test data found. Your vault is clean.", undoSagaId = null) else it.copy(confirm = DataConfirm.RemoveTest(s.count, s.firstTitles), message = null) }
            }
            DataToolsIntent.Confirm -> scope.launch {
                val c = runtime.uiState.value.dataTools.confirm ?: return@launch
                set { it.copy(busy = true, confirm = null) }
                val tools = runtime.dataTools()
                val (msg, saga) = when (c) {
                    DataConfirm.AddStarter -> when (val r = tools.addStarter()) {
                        is StarterAdd.Added -> { runtime.replanToday(); "Starter data added: ${r.counts.habits} habits, ${r.counts.goals} goals, ${r.counts.tasks} tasks and a week of health numbers." to null }
                        StarterAdd.AlreadyAdded -> "Starter data is already in your vault." to null
                    }
                    DataConfirm.RemoveStarter -> tools.removeStarter().let { removedText(it, "starter") to it.sagaId }
                    is DataConfirm.RemoveTest -> tools.removeTestData().let { removedText(it, "test") to it.sagaId }
                }
                val active = tools.starterActive()
                set { it.copy(busy = false, message = msg, undoSagaId = saga, starterActive = active) }
                runtime.refreshStateAwait()
            }
            DataToolsIntent.Undo -> scope.launch {
                val saga = runtime.uiState.value.dataTools.undoSagaId ?: return@launch
                val tools = runtime.dataTools()
                val u = tools.undoRemoval(saga)
                val active = tools.starterActive()
                set { it.copy(undoSagaId = null, starterActive = active, message = if (u.conflicts + u.refused == 0) "Put back." else "Put back ${u.undone}; ${u.conflicts + u.refused} changed since and kept as they are.") }
                runtime.refreshStateAwait()
            }
        }
    }

    private fun removedText(r: DataRemoval, what: String): String = when {
        r.sagaId == null -> "Nothing to remove."
        what == "test" -> "Removed ${r.items} test item${if (r.items == 1) "" else "s"}" + (if (r.reminders > 0) " and ${r.reminders} reminder${if (r.reminders == 1) "" else "s"}" else "") + "."
        r.tooOld > 0 -> "Removed starter data. ${r.tooOld} older than 30 days stayed."
        else -> "Removed starter data."
    }
}

/** The "Data" block of Settings: three plain rows and an inline confirm. Emits intents only. */
@Composable
internal fun DataToolsSection(state: DataToolsUiState, onIntent: (VaultFlowIntent) -> Unit) {
    LaunchedEffect(Unit) { onIntent(DataToolsIntent.Refresh) }
    val c = Vf.colors
    SectionHeader("Data", caption = "Sample data to try things out, and clean-up after tests.")
    VfCard {
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            val active = state.starterActive == true
            DataRow(
                "Starter data",
                if (active) "Sample habits, goals, tasks and a week of steps, sleep, water and energy, all marked Starter." else "Add sample habits, goals, tasks and a week of steps, sleep, water and energy. Remove it any time.",
                if (active) "Remove starter data" else "Add starter data",
                enabled = !state.busy && state.starterActive != null,
                chip = if (active) "Starter" else null,
            ) { onIntent(if (active) DataToolsIntent.AskRemoveStarter else DataToolsIntent.AskAddStarter) }
            VfDivider(Modifier.padding(vertical = VfSpace.xs))
            DataRow(
                "Test data",
                "Finds only items our automatic checks left behind (like \"vf test 6pm\"). Your own items stay.",
                "Remove test data",
                enabled = !state.busy,
            ) { onIntent(DataToolsIntent.ScanTestData) }
            state.confirm?.let { ConfirmBlock(it, onIntent) }
            state.message?.let { msg ->
                VfDivider(Modifier.padding(vertical = VfSpace.xs))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.weight(1f))
                    if (state.undoSagaId != null) VfButton("Undo", { onIntent(DataToolsIntent.Undo) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
                }
            }
        }
    }
}

@Composable
private fun DataRow(title: String, body: String, action: String, enabled: Boolean, chip: String? = null, onClick: () -> Unit) {
    val c = Vf.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = Vf.type.bodyStrong, color = c.text)
                Text(body, style = Vf.type.bodySmall, color = c.textMuted)
            }
            if (chip != null) { Spacer(Modifier.width(VfSpace.s)); VfChip(chip, tone = Tone.ACCENT) }
        }
        VfButton(action, onClick, kind = ButtonKind.GHOST, enabled = enabled, compact = true)
    }
}

@Composable
private fun ConfirmBlock(confirm: DataConfirm, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    val (title, lines, cta) = when (confirm) {
        DataConfirm.AddStarter -> Triple("Add starter data?", listOf("Everything is marked Starter, stays out of your patterns and goes away with one tap."), "Add")
        DataConfirm.RemoveStarter -> Triple("Remove all starter data?", listOf("Only rows marked Starter go. You can undo."), "Remove")
        is DataConfirm.RemoveTest -> Triple(
            "Remove ${confirm.count} test item${if (confirm.count == 1) "" else "s"}?",
            confirm.firstTitles.map { "· $it" } + (if (confirm.count > confirm.firstTitles.size) listOf("…and ${confirm.count - confirm.firstTitles.size} more") else emptyList()) + "You can undo.",
            "Remove",
        )
    }
    VfDivider(Modifier.padding(vertical = VfSpace.xs))
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(title, style = Vf.type.bodyStrong, color = c.text)
        for (l in lines) Text(l, style = Vf.type.bodySmall, color = c.textMuted, maxLines = 1)
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton(cta, { onIntent(DataToolsIntent.Confirm) }, kind = if (confirm is DataConfirm.AddStarter) ButtonKind.PRIMARY else ButtonKind.DANGER, compact = true)
            VfButton("Cancel", { onIntent(DataToolsIntent.Cancel) }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}
