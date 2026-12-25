package com.vaultflow.shared.ui

/** Slice 9a Vault tab (ARCHITECTURE §12 retrieval, §13 Reflex ClarifyCards). */
data class VaultResultUiModel(
    val item: ItemUiModel,
    val area: String?,
    val projectTitle: String?,
    /** "keyword", "semantic", "linked" (display order), never empty for a search hit. */
    val reasons: List<String>,
    val linkedVia: String? = null,
    /** False when any provenance is not USER (shown with an "external" badge). */
    val trusted: Boolean = true,
)

data class ClarifyUiModel(
    val id: String,
    val itemId: String,
    val itemTitle: String,
    val head: String,
    val question: String,
    val options: List<String>,
)

data class VaultUiState(
    val query: String = "",
    val searching: Boolean = false,
    val results: List<VaultResultUiModel> = emptyList(),
    /** Recent items, shown when [query] is blank. */
    val recent: List<VaultResultUiModel> = emptyList(),
    /** True when vectors were used for the last search / are available. */
    val semanticOn: Boolean = false,
    /** Short status line, e.g. "Semantic search off" or "Semantic search on · 42/42 indexed". */
    val semanticStatus: String = VaultMessages.SEMANTIC_OFF,
    val reflexStatus: String = VaultMessages.REFLEX_NOT_TRAINED,
    val clarify: List<ClarifyUiModel> = emptyList(),
    val message: String? = null,
)

object VaultMessages {
    const val SEMANTIC_OFF = "Semantic search off"
    const val SEMANTIC_ERROR = "Semantic search unavailable (keyword only)"
    const val REFLEX_NOT_TRAINED = "Reflex: not trained yet"
    const val NO_RESULTS = "No matches"
    const val LABEL_SAVED = "Saved. Reflex learns from this."

    fun semanticOn(indexed: Int, total: Int) = "Semantic search on · $indexed/$total indexed"
}

sealed interface VaultIntent : VaultFlowIntent {
    data class QueryChanged(val text: String) : VaultIntent
    data class AnswerClarify(val cardId: String, val choice: String) : VaultIntent
    data class DismissClarify(val cardId: String) : VaultIntent
    /** Explicit correction (a Reflex training label). Null = unchanged. */
    data class CorrectLabels(val itemId: String, val kind: String?, val area: String?) : VaultIntent
    data object RetrainReflex : VaultIntent
    data object DismissVaultMessage : VaultIntent
}
