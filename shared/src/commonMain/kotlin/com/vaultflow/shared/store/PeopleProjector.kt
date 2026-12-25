package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.PersonCreatedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc

/**
 * Pure projection of `person.created` / `person.deleted` into the synced `people` read model.
 * Two LWW clocks (`snap_hlc` for the snapshot fields, `del_hlc` for `deleted`) make live, in-order and
 * shuffled replays converge. An undo-generated create affects ONLY `deleted = 0` (like items), so it never
 * clobbers a later edit. Reads only payload + envelope, never `now()`.
 */
internal class PeopleProjector(private val queries: PeopleQueries) {

    fun applyCreated(id: String, hlc: Hlc, caps: List<CapSource>, payload: PersonCreatedPayload, isUndo: Boolean) {
        val h = hlc.toFixedWidth()
        if (!isUndo) {
            val s = payload.snapshot
            queries.upsertPersonSnapshot(id, s.name, s.relation, s.cadenceDays?.toLong(), s.phone, s.email, EventCodec.encodeCaps(caps), h)
        }
        queries.setPersonDeleted(id, 0L, h)
    }

    fun applyDeleted(id: String, hlc: Hlc) {
        queries.setPersonDeleted(id, 1L, hlc.toFixedWidth())
    }

    fun clear() {
        queries.deleteAllPeople()
    }
}
