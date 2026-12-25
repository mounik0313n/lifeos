package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Onboarding (3-minute setup): the owner's own profile (name, language, wake / sleep, work hours, energy peak,
 * onboarded-at). One entity (`profile` / `me`), per-field before/after, so [inverse] is a pure swap and undo of a
 * setup run restores the previous values (or the defaults). Always USER provenance: it is typed by the owner.
 *
 * Read model: [com.vaultflow.shared.onboarding.UserProfileReader] folds these events per field, last writer by HLC
 * wins, straight from the event log (no table, so no migration and nothing for `rebuildProjections()` to rebuild;
 * any replay order gives the same profile).
 */
@Serializable
@SerialName("profile.set")
data class ProfileSetPayload(val changes: Map<String, FieldChange>) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = ProfileSetPayload(changes.mapValues { (_, c) -> FieldChange(before = c.after, after = c.before) })

    companion object {
        const val TYPE_NAME = "profile.set"
    }
}
