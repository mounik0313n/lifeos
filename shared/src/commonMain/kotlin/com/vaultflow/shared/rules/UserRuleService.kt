package com.vaultflow.shared.rules

import com.vaultflow.shared.events.RuleCreatedPayload
import com.vaultflow.shared.events.RuleDeletedPayload
import com.vaultflow.shared.events.RuleEnabledSetPayload
import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.events.RuleUpdatedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RuleCommand
import com.vaultflow.shared.store.VaultFlowDatabase

sealed interface RuleEditResult {
    data class Done(val ruleId: String, val eventIds: List<String>) : RuleEditResult
    /** [code] = [RuleValidator] code, "no_such_rule" or "unchanged". */
    data class Invalid(val code: String) : RuleEditResult
}

/**
 * Owner rule edits (Rules screen): every change is one USER-provenance `rule.*` event through `EventStore.append()`.
 * Delete is a tombstone; every change is undoable (`Command.Undo`, 30 days).
 */
class UserRuleService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    fun list(): List<UserRule> = UserRuleFold.read(database)

    private fun find(id: String): UserRule? = list().firstOrNull { it.id == id }

    suspend fun create(spec: RuleSpec): RuleEditResult {
        val clean = normalize(spec)
        RuleValidator.check(clean)?.let { return RuleEditResult.Invalid(it) }
        val id = Id.uuidv7(clockNowMs())
        return append(id.value, RuleCommand(id, RuleCreatedPayload(clean.copy(enabled = true))))
    }

    suspend fun update(ruleId: String, spec: RuleSpec): RuleEditResult {
        val cur = find(ruleId) ?: return RuleEditResult.Invalid("no_such_rule")
        val clean = normalize(spec).copy(enabled = cur.enabled)
        RuleValidator.check(clean)?.let { return RuleEditResult.Invalid(it) }
        if (clean == cur.spec) return RuleEditResult.Invalid("unchanged")
        return append(ruleId, RuleCommand(Id(ruleId), RuleUpdatedPayload(cur.spec, clean)))
    }

    suspend fun setEnabled(ruleId: String, enabled: Boolean): RuleEditResult {
        val cur = find(ruleId) ?: return RuleEditResult.Invalid("no_such_rule")
        if (cur.enabled == enabled) return RuleEditResult.Invalid("unchanged")
        return append(ruleId, RuleCommand(Id(ruleId), RuleEnabledSetPayload(cur.enabled, enabled)))
    }

    suspend fun delete(ruleId: String): RuleEditResult {
        val cur = find(ruleId) ?: return RuleEditResult.Invalid("no_such_rule")
        return append(ruleId, RuleCommand(Id(ruleId), RuleDeletedPayload(cur.spec)))
    }

    /** Undoes [eventIds] newest first; returns how many were undone. */
    suspend fun undo(eventIds: List<String>): Int {
        var n = 0
        for (id in eventIds.reversed()) {
            val out = eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER)
            if (out.any { it is AppendOutcome.Applied }) n++
        }
        return n
    }

    private suspend fun append(ruleId: String, cmd: RuleCommand): RuleEditResult {
        val out = eventStore.append(listOf(cmd), Actor.USER)
        val ids = out.filterIsInstance<AppendOutcome.Applied>().map { it.event.id.value }
        return if (ids.isEmpty()) RuleEditResult.Invalid("not_saved") else RuleEditResult.Done(ruleId, ids)
    }

    companion object {
        fun normalize(s: RuleSpec): RuleSpec = s.copy(
            title = s.title.trim().take(60),
            text = s.text.trim().take(120),
            days = s.days.distinct().sorted().let { if (it.size == 7) emptyList() else it },
        )
    }
}
