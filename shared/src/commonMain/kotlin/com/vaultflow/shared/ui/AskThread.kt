package com.vaultflow.shared.ui

/**
 * The Ask conversation as an ordered list (oldest first). It holds ONLY the owner's own asks and the
 * replies to them: earlier runs typed here (with their question), asks relayed from / to the phone, and
 * the latest run. Assistant self-updates, stage history and other internal records are never part of
 * [AskUiState], so they can never reach this thread (they live under Settings → Labs).
 */
sealed interface AskThreadItem {
    val key: String

    data class Past(val run: AskRunUi) : AskThreadItem {
        override val key: String get() = "run-" + run.runId
    }

    data class Relay(val relay: AskRelayUi) : AskThreadItem {
        override val key: String get() = "relay-" + relay.askId
    }

    data class Latest(val result: AskResultUi) : AskThreadItem {
        override val key: String get() = "last-" + result.runId
    }
}

object AskThread {
    /** How many earlier exchanges the thread keeps on screen. */
    const val MAX_PAST = 12

    fun items(s: AskUiState): List<AskThreadItem> {
        val lastId = s.last?.runId
        val relayRuns = s.relay.mapNotNull { it.runId }.toSet()
        // A run without the owner's own words (an MCP client, a relayed run, an expired request) is not a chat turn.
        val past = s.history
            .filter { it.question != null && it.runId != lastId && it.runId !in relayRuns }
            .sortedByDescending { it.at }
            .take(MAX_PAST)
            .map { it.at to AskThreadItem.Past(it) }
        val relay = s.relay.map { it.at to AskThreadItem.Relay(it) }
        val ordered = (past + relay).sortedBy { it.first }.map { it.second }
        return ordered + listOfNotNull(s.last?.let { AskThreadItem.Latest(it) })
    }

    /** True when nothing has been asked yet: the screen shows example prompts instead of a thread. */
    fun isEmpty(s: AskUiState): Boolean = items(s).isEmpty() && s.approvals.isEmpty() && !s.running && s.question == null
}
