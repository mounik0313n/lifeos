package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 10 (ARCHITECTURE §2.2 `ledger`, §10 Notifications/UPI connector): one money movement.
 * - Irreversible, like `signal.recorded`: it records that a payment notification was seen. A wrong
 *   category is a later, separate edit (not part of Slice 10).
 * - Built ONLY from parser output (amount, direction, minimised counterparty, app). The raw
 *   notification text is never stored; [rawRef] is the id of the `money.upi` signal, not text.
 * - Projected earliest-HLC-wins by entry id, so any replay order converges.
 */
@Serializable
@SerialName("ledger.recorded")
data class LedgerEntryRecordedPayload(
    val at: Long,
    val amountPaise: Long,
    /** `debit` | `credit`. */
    val direction: String,
    val counterparty: String,
    val category: String = "",
    /** e.g. `upi.gpay`, `upi.sms`. */
    val source: String,
    val rawRef: String? = null,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "ledger.recorded"
        const val DEBIT = "debit"
        const val CREDIT = "credit"
    }
}
