package com.vaultflow.shared.memory

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MEMORY_TARGET_FACT
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.MemoryCommand
import com.vaultflow.shared.store.MemoryProjector
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.EpisodeUiModel
import com.vaultflow.shared.ui.FactUiModel

/**
 * Memory browser + owner actions (Slice 9b): archive / restore an episode or fact through an undoable
 * `memory.archive.set` event (never a delete, never a direct table write). The event carries the row's
 * own caps, so an archive can never launder provenance.
 */
class MemoryService(private val database: VaultFlowDatabase, private val eventStore: EventStore) {
    private val m = database.memoryQueries

    suspend fun setArchived(target: String, id: String, archived: Boolean): PlanEditResult {
        val (current, caps) = when (target) {
            MEMORY_TARGET_EPISODE -> m.selectEpisodeById(id).executeAsOneOrNull()?.takeIf { it.day.isNotEmpty() }
                ?.let { (it.archived == 1L) to it.caps }
            MEMORY_TARGET_FACT -> m.selectFactById(id).executeAsOneOrNull()?.takeIf { it.subject.isNotEmpty() }
                ?.let { (it.archived == 1L) to it.caps }
            else -> null
        } ?: return PlanEditResult.Rejected("memory_not_found")
        if (current == archived) return PlanEditResult.Rejected(if (archived) "memory_already_archived" else "memory_not_archived")
        val events = eventStore.append(
            listOf(
                MemoryCommand.SetArchived(
                    Id(id),
                    MemoryArchiveSetPayload(target, before = current, after = archived, reason = MemoryArchiveSetPayload.REASON_USER),
                    EventCodec.decodeCaps(caps),
                ),
            ),
            Actor.USER,
        )
        return when (val o = events.single()) {
            is AppendOutcome.Applied -> PlanEditResult.Applied(o.event.id)
            is AppendOutcome.Conflict -> PlanEditResult.Rejected("memory_conflict")
            is AppendOutcome.Refused -> PlanEditResult.Rejected(o.reason)
        }
    }

    fun episodes(limit: Int = 200): List<EpisodeUiModel> = m.selectVisibleEpisodes().executeAsList()
        .sortedWith(compareByDescending<com.vaultflow.shared.store.Episodes> { it.day }.thenByDescending { it.importance })
        .take(limit)
        .map {
            EpisodeUiModel(
                it.id, it.day, it.summary, it.summarizer, it.importance, it.sensitivity,
                MemoryProjector.decodeList(it.caps), it.archived == 1L, it.archive_reason,
            )
        }

    fun facts(limit: Int = 200): List<FactUiModel> = m.selectVisibleFacts().executeAsList()
        .sortedWith(compareByDescending<com.vaultflow.shared.store.Facts> { it.last_seen }.thenBy { it.id })
        .take(limit)
        .map {
            FactUiModel(
                it.id, it.subject, it.predicate, it.object_, it.confidence, it.status, it.superseded_by != null,
                MemoryProjector.decodeList(it.caps), it.archived == 1L,
            )
        }
}
