package com.vaultflow.shared.store

import com.vaultflow.shared.events.ClarifyRequestedPayload
import com.vaultflow.shared.events.ClarifyResolvedPayload
import com.vaultflow.shared.events.IrreversiblePayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Slice 9a: wraps one command so its event carries a different [actor] than the rest of the batch.
 * Used by capture so `capture.received` stays `user` while the Reflex-filed `item.created` is
 * `actor = reflex:<heads>@<version>` (ARCHITECTURE §4 step 5), all in ONE atomic append.
 */
data class AttributedCommand(val actor: Actor, val command: Command) : Command {
    init {
        require(command !is AttributedCommand) { "nested AttributedCommand" }
    }
}

/** Slice 9a ClarifyCard commands. One dispatch branch in `EventStore.append()`; no direct DB writes. */
sealed interface ClarifyCommand : Command {
    val entity: String get() = ENTITY_CLARIFY
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): IrreversiblePayload

    data class Request(
        val cardId: Id,
        val itemId: String,
        val head: String,
        val question: String,
        val options: List<String>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : ClarifyCommand {
        init {
            require(options.size in 2..3) { "ClarifyCard needs 2–3 options" }
        }
        override val entityId: Id get() = cardId
        override fun payload(): IrreversiblePayload = ClarifyRequestedPayload(itemId, head, question, options)
    }

    data class Resolve(
        val cardId: Id,
        val itemId: String,
        val head: String,
        val choice: String?,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : ClarifyCommand {
        override val entityId: Id get() = cardId
        override fun payload(): IrreversiblePayload = ClarifyResolvedPayload(itemId, head, choice)
    }

    companion object {
        const val ENTITY_CLARIFY = "clarify"
    }
}
