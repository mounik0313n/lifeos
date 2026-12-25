package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.json.JsonObject

/**
 * Pure projection of `signal.recorded` into the `signals` read model (Slice 6).
 * - Keyed by the signal id; duplicates are no-ops and on an id collision the event with the
 *   EARLIEST HLC wins (`ON CONFLICT ... WHERE excluded.hlc < signals.hlc`), so any replay order
 *   gives the same table.
 * - Reads only the payload and the event envelope (`node`); never `now()`.
 */
internal class SignalProjector(private val queries: WorkQueries) {

    fun apply(signalId: String, node: String, hlc: Hlc, payload: SignalRecordedPayload) {
        queries.upsertSignalEarliestWins(
            id = signalId,
            source = payload.source,
            kind = payload.kind,
            at = payload.at,
            data_ = EventCodec.json.encodeToString(JsonObject.serializer(), payload.data),
            ttl_until = payload.ttlUntil,
            node = node,
            sensitivity = payload.sensitivity,
            hlc = hlc.toFixedWidth(),
        )
    }

    fun clear() {
        queries.deleteAllSignals()
    }
}
