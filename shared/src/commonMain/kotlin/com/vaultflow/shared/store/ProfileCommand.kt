package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.model.CapSource

/**
 * Onboarding: sets fields of the owner's profile (`profile.set`, Undoable). Own file so the addition to the sealed
 * [Command] hierarchy does not touch `Command.kt`. Entity is always `profile` / `me` (one row per vault).
 */
data class SetProfileCommand(
    val changes: Map<String, FieldChange>,
    val caps: List<CapSource> = listOf(CapSource.USER),
) : Command {
    companion object {
        const val ENTITY_PROFILE = "profile"
        const val PROFILE_ID = "me"
    }
}
