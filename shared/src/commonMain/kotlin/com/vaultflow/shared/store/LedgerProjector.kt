package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc

/**
 * Pure projection of `ledger.recorded` into the synced `ledger` read model (Slice 10).
 * Keyed by entry id; on an id collision the event with the EARLIEST HLC wins, so live, in-order and
 * shuffled replays give the same table. Reads only the payload + envelope, never `now()`.
 */
internal class LedgerProjector(private val queries: ConnectorsQueries) {

    fun apply(entryId: String, hlc: Hlc, caps: List<CapSource>, payload: LedgerEntryRecordedPayload) {
        queries.upsertLedgerEarliestWins(
            id = entryId,
            at = payload.at,
            amount_paise = payload.amountPaise,
            direction = payload.direction,
            counterparty = payload.counterparty,
            category = payload.category,
            source = payload.source,
            raw_ref = payload.rawRef,
            caps = EventCodec.encodeCaps(caps),
            hlc = hlc.toFixedWidth(),
        )
    }

    fun clear() {
        queries.deleteAllLedger()
    }
}
