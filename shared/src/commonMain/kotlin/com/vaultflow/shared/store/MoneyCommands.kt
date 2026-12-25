package com.vaultflow.shared.store

import com.vaultflow.shared.events.LedgerCategorizedPayload
import com.vaultflow.shared.events.MoneySettingSetPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Money view commands (`ledger.categorized`, `money.setting.set`). Own file so the addition to the sealed
 * [Command] hierarchy does not touch `Command.kt`. Always USER provenance: only the owner categorizes,
 * budgets or grants consent.
 */
sealed interface MoneyCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): UndoablePayload

    data class CategorizeLedgerEntry(
        val entryId: Id,
        val before: String?,
        val after: String?,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : MoneyCommand {
        override val entity: String get() = ENTITY_LEDGER
        override val entityId: Id get() = entryId
        override fun payload(): UndoablePayload = LedgerCategorizedPayload(before = before, after = after)
    }

    data class SetMoneySetting(
        val key: String,
        val before: String?,
        val after: String?,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : MoneyCommand {
        override val entity: String get() = ENTITY_MONEY_SETTING
        override val entityId: Id get() = settingEntityId(key)
        override fun payload(): UndoablePayload = MoneySettingSetPayload(key = key, before = before, after = after)
    }

    companion object {
        const val ENTITY_LEDGER = "ledger"
        const val ENTITY_MONEY_SETTING = "money_setting"
        fun settingEntityId(key: String): Id = Id("money-setting:$key")
    }
}
