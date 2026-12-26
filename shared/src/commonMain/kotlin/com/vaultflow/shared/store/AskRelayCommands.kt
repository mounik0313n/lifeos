package com.vaultflow.shared.store

import com.vaultflow.shared.events.AskAnsweredPayload
import com.vaultflow.shared.events.AskRequestedPayload
import com.vaultflow.shared.events.IrreversiblePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Ask relay commands (`ask.requested`, `ask.answered`). Own file so the addition to the sealed [Command]
 * hierarchy does not touch `Command.kt`. One entity per ask (`ask` / askId); `EventStore.append()` writes it.
 */
sealed interface AskRelayCommand : Command {
    val askId: Id
    val caps: List<CapSource>
    fun payload(): IrreversiblePayload

    /** The owner's own words: always USER provenance. */
    data class Request(
        override val askId: Id,
        val text: String,
        val at: Long,
        /** Always USER from the Ask screen; overridable only so tests can prove a non-USER ask is never run. */
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : AskRelayCommand {
        override fun payload(): IrreversiblePayload = AskRequestedPayload(askId.value, text, at)
    }

    data class Answer(
        override val askId: Id,
        val reply: String?,
        val runId: String?,
        val outcome: String,
        val at: Long,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : AskRelayCommand {
        override fun payload(): IrreversiblePayload =
            AskAnsweredPayload(askId.value, reply?.take(AskAnsweredPayload.MAX_REPLY_CHARS), runId, outcome, at)
    }

    companion object {
        const val ENTITY_ASK = "ask"
    }
}
