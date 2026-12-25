package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.PersonCreatedPayload
import com.vaultflow.shared.events.PersonDeletedPayload
import com.vaultflow.shared.events.PersonSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * `people` commands (Google Takeout bridge). A sealed sub-family of [Command] so `EventStore.append()` needs a
 * single dispatch branch (same pattern as [MemoryCommand]). Caps are REQUIRED: an imported contact carries
 * `IMPORT:google.contacts`, never USER.
 */
sealed interface PeopleCommand : Command {
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): EventPayload

    data class CreatePerson(val personId: Id, val snapshot: PersonSnapshot, override val caps: List<CapSource>) : PeopleCommand {
        override val entityId: Id get() = personId
        override fun payload(): EventPayload = PersonCreatedPayload(snapshot)
    }

    data class DeletePerson(val personId: Id, val snapshot: PersonSnapshot, override val caps: List<CapSource>) : PeopleCommand {
        override val entityId: Id get() = personId
        override fun payload(): EventPayload = PersonDeletedPayload(snapshot)
    }

    companion object {
        const val ENTITY_PERSON = "person"
    }
}
