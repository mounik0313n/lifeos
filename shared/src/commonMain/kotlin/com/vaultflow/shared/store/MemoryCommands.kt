package com.vaultflow.shared.store

import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.FactSupersededPayload
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Slice 9b memory commands. A sealed sub-family of [Command] so `EventStore.append()` needs a single
 * dispatch branch (same pattern as [GoalsCommand]). Caps are REQUIRED (no USER default): every memory
 * write states its provenance explicitly (union of source caps, plus `READER:*` when the quarantined
 * Reader produced any of it).
 */
sealed interface MemoryCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): EventPayload

    data class RecordEpisode(
        val episodeId: Id,
        val payload: EpisodeRecordedPayload,
        override val caps: List<CapSource>,
    ) : MemoryCommand {
        override val entity: String get() = ENTITY_EPISODE
        override val entityId: Id get() = episodeId
        override fun payload(): EventPayload = payload
    }

    data class AssertFact(
        val factId: Id,
        val payload: FactAssertedPayload,
        override val caps: List<CapSource>,
    ) : MemoryCommand {
        override val entity: String get() = ENTITY_FACT
        override val entityId: Id get() = factId
        override fun payload(): EventPayload = payload
    }

    data class ReinforceFact(
        val factId: Id,
        val payload: FactReinforcedPayload,
        override val caps: List<CapSource>,
    ) : MemoryCommand {
        override val entity: String get() = ENTITY_FACT
        override val entityId: Id get() = factId
        override fun payload(): EventPayload = payload
    }

    data class SupersedeFact(
        val factId: Id,
        val supersededBy: String,
        override val caps: List<CapSource>,
    ) : MemoryCommand {
        override val entity: String get() = ENTITY_FACT
        override val entityId: Id get() = factId
        override fun payload(): EventPayload = FactSupersededPayload(supersededBy)
    }

    data class SetArchived(
        val targetId: Id,
        val payload: MemoryArchiveSetPayload,
        override val caps: List<CapSource>,
    ) : MemoryCommand {
        override val entity: String get() = if (payload.target == MEMORY_TARGET_EPISODE) ENTITY_EPISODE else ENTITY_FACT
        override val entityId: Id get() = targetId
        override fun payload(): EventPayload = payload
    }

    companion object {
        const val ENTITY_EPISODE = "episode"
        const val ENTITY_FACT = "fact"
    }
}
