package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Money view (product review pick #4; ARCHITECTURE §2.2 `ledger`, §12 sensitivity governance).
 * Both payloads are **Undoable** user statements with a pure before/after swap:
 * - `ledger.categorized`: the user's category for ONE ledger entry (`entity = ledger`, `entity_id` = entry id).
 *   `before`/`after` are the per-entry override (null = no override, the deterministic guess applies).
 * - `money.setting.set`: one Money setting by key (`entity = money_setting`, `entity_id = "money-setting:<key>"`):
 *   `payee:<normalized payee>` → category for future payments from that payee, `budget:<Category>` → monthly
 *   budget in paise (decimal string), `planner_consent` → `"yes"` (money totals may reach the planner).
 *   `before`/`after` null = unset.
 * Projected LWW by HLC (see `MoneyProjector`), so live, in-order and shuffled replays converge.
 */
@Serializable
@SerialName("ledger.categorized")
data class LedgerCategorizedPayload(
    val before: String? = null,
    val after: String? = null,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = LedgerCategorizedPayload(before = after, after = before)

    companion object {
        const val TYPE_NAME = "ledger.categorized"
    }
}

@Serializable
@SerialName("money.setting.set")
data class MoneySettingSetPayload(
    val key: String,
    val before: String? = null,
    val after: String? = null,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = MoneySettingSetPayload(key = key, before = after, after = before)

    companion object {
        const val TYPE_NAME = "money.setting.set"
    }
}
