package com.vaultflow.shared.money

import com.vaultflow.shared.events.LedgerCategorizedPayload
import com.vaultflow.shared.events.MoneySettingSetPayload
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.MoneyQueries
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure projection of `ledger.categorized` / `money.setting.set` into `ledger_category_override` /
 * `money_settings`: LWW by HLC (strictly newer wins), so live, in-order and shuffled replays converge.
 * Undo writes the inverse with a newer HLC, so it simply wins. Never reads `now()`.
 */
internal class MoneyProjector(private val q: MoneyQueries) {

    fun applyCategorized(entryId: String, hlc: Hlc, payload: LedgerCategorizedPayload) {
        q.upsertCategoryOverrideLww(ledger_id = entryId, category = payload.after, hlc = hlc.toFixedWidth())
    }

    fun applySetting(hlc: Hlc, payload: MoneySettingSetPayload) {
        q.upsertMoneySettingLww(key = payload.key, value_ = payload.after, hlc = hlc.toFixedWidth())
    }

    /** Current value for the EventStore undo-conflict check (must equal the target event's `after`). */
    fun currentCategory(entryId: String): JsonElement? =
        q.selectCategoryOverride(entryId).executeAsOneOrNull()?.category?.let(::JsonPrimitive)

    fun currentSetting(key: String): JsonElement? =
        q.selectMoneySetting(key).executeAsOneOrNull()?.value_?.let(::JsonPrimitive)

    fun clear() {
        q.deleteAllCategoryOverrides()
        q.deleteAllMoneySettings()
    }
}
