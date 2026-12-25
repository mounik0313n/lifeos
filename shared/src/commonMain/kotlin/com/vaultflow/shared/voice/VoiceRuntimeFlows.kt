package com.vaultflow.shared.voice

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.VaultFlowRuntime

/**
 * The two real commit paths a voice transcript can take (ARCHITECTURE §16 → §4 / §5). Nothing
 * here writes state itself:
 * - capture → `VaultFlowRuntime.submitCapture` (CaptureHandler → EventStore.append → Projector),
 *   source `voice`, USER provenance (the owner's own speech is user-trusted, like typed capture);
 *   the confirmation is then read back from the `items` / `reminders` read models;
 * - ask → `VaultFlowRuntime.runAgentRequest` (Planner → Plan DSL → Interpreter → Gates).
 */
object VoiceRuntimeFlows {
    const val SOURCE_VOICE = "voice"

    suspend fun capture(runtime: VaultFlowRuntime, text: String): VoiceCaptureOutcome {
        val handle = runtime.submitCapture(raw = text, source = SOURCE_VOICE, caps = listOf(CapSource.USER))
        val itemId = handle.itemId.value
        if (handle.isQueued) {
            return VoiceCaptureOutcome(itemId, kind = "", title = "", dueAt = null, hasExplicitTime = false, reminderAt = null, queued = true)
        }
        val q = runtime.awaitReady().database.vaultFlowQueries
        val item = q.selectItemById(itemId).executeAsOneOrNull()
            ?: return VoiceCaptureOutcome(itemId, kind = "", title = "", dueAt = null, hasExplicitTime = false, reminderAt = null, queued = true)
        val reminder = q.selectAllReminders().executeAsList().firstOrNull { it.item_id == itemId && it.cancelled == 0L && it.fire_at > 0L }
        return VoiceCaptureOutcome(
            itemId = itemId,
            kind = item.kind.orEmpty(),
            title = item.title.orEmpty(),
            dueAt = item.due_at,
            // CaptureHandler arms a reminder exactly when the phrase carried an explicit time.
            hasExplicitTime = reminder != null,
            reminderAt = reminder?.fire_at,
        )
    }

    suspend fun ask(runtime: VaultFlowRuntime, text: String): AgentRunResult = runtime.runAgentRequest(text)
}
