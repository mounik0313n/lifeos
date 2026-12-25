package com.vaultflow.shared.store

import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Records one ledger entry (`ledger.recorded`, Irreversible; Slice 10). Own file so the addition to
 * the sealed [Command] hierarchy does not touch `Command.kt`. [caps] is REQUIRED: a UPI entry carries
 * the notification's provenance (`NOTIF:<pkg>`), never USER.
 */
data class RecordLedgerEntryCommand(
    val entryId: Id,
    val payload: LedgerEntryRecordedPayload,
    val caps: List<CapSource>,
) : Command
