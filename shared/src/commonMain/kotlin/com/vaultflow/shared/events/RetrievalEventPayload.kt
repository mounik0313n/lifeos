package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 9a (ARCHITECTURE §4 step 5, §13): Reflex ClarifyCard events. Both are **Irreversible**:
 * - `clarify.requested`: Reflex was unsure (τ_ask ≤ p < τ_auto) and asked ONE question with 2–3 options.
 *   It is a fact that the question was asked; it changes no user data.
 * - `clarify.resolved`: the owner answered (or dismissed, [ClarifyResolvedPayload.choice] = null). The
 *   actual change to the item is a separate, Undoable `item.updated` appended in the same batch, so the
 *   answer's effect can be undone while the record that the owner answered stays.
 */
@Serializable
@SerialName("clarify.requested")
data class ClarifyRequestedPayload(
    val itemId: String,
    val head: String,
    val question: String,
    val options: List<String>,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "clarify.requested"
    }
}

@Serializable
@SerialName("clarify.resolved")
data class ClarifyResolvedPayload(
    val itemId: String,
    val head: String,
    val choice: String? = null,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "clarify.resolved"
    }
}
