package com.vaultflow.shared.store

import com.vaultflow.shared.events.SkillPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Skill map commands (owner decision 2026-12-26). One generic shape like [GoalsCommand]: the service builds the
 * payload, `EventStore.append()` writes it (single dispatch branch). No direct DB writes.
 */
data class SkillCommand(
    val entity: String,
    val entityId: Id,
    val payload: SkillPayload,
    val caps: List<CapSource> = listOf(CapSource.USER),
) : Command {
    companion object {
        const val ENTITY_SKILL = "skill"
        const val ENTITY_PRACTICE = "skill_practice"
        const val ENTITY_TARGET = "skill_target"
        const val ENTITY_PLAN = "skill_plan"
        /** Hidden suggestions (skill-map-dynamic): entity id = `skill-hidden:<key>`. */
        const val ENTITY_HIDDEN = "skill_hidden"
        val ENTITIES = listOf(ENTITY_SKILL, ENTITY_PRACTICE, ENTITY_TARGET, ENTITY_PLAN, ENTITY_HIDDEN)

        fun hiddenId(key: String): Id = Id("skill-hidden:$key")

        /** The single target profile has a fixed entity id (one profile per vault). */
        val TARGET_ID = Id("skill-target-profile")
    }
}
