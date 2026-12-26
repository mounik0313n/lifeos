package com.vaultflow.shared.store

import com.vaultflow.shared.events.RulePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Owner-made rules (owner decision 2026-12-26). One generic shape like [SkillCommand]: the service builds the payload,
 * `EventStore.append()` writes it (single dispatch branch). No direct DB writes. Rules are always the owner's own
 * words, so the provenance is USER.
 */
data class RuleCommand(
    val ruleId: Id,
    val payload: RulePayload,
    val caps: List<CapSource> = listOf(CapSource.USER),
) : Command {
    companion object {
        const val ENTITY = "rule"
    }
}
