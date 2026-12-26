package com.vaultflow.shared

import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.ui.AskRelayUi
import com.vaultflow.shared.ui.AskResultUi
import com.vaultflow.shared.ui.AskRunUi
import com.vaultflow.shared.ui.AskStepUi
import com.vaultflow.shared.ui.AskThread
import com.vaultflow.shared.ui.AskThreadItem
import com.vaultflow.shared.ui.AskUiState
import com.vaultflow.shared.ui.ASK_EXAMPLES
import com.vaultflow.shared.ui.i18n.S
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Ask conversation holds only the owner's asks and their replies, in order, each exactly once. */
class AskThreadTest {
    private fun run(id: String, at: Long, question: String?) =
        AskRunUi(id, at, "committed", "m", 10, listOf(AskStepUi("s1", "create_item", "auto-committed", "LOW", listOf("USER"), "")), canUndo = true, question = question, reply = "ok")

    @Test
    fun threadIsOwnersAsksOnlyOldestFirstLatestLastNoDuplicates() {
        val s = AskUiState(
            last = AskResultUi("r3", "committed", "Added.", null, 10, emptyList(), true, question = "add milk"),
            history = listOf(
                run("r3", 300, "add milk"), // the latest run is also in history: shown once, as Latest
                run("r2", 200, "what's left today?"),
                run("mcp1", 150, null), // an MCP client / internal run: no owner words → not a chat turn
                run("relayRun", 120, "from phone"), // answered relay: shown as the relay turn, not twice
                run("r1", 100, "plan my evening"),
            ),
            relay = listOf(AskRelayUi("ask1", "from phone", 110, "answered", reply = "Done.", fromThisDevice = false, runId = "relayRun")),
        )
        val items = AskThread.items(s)
        assertEquals(listOf("run-r1", "relay-ask1", "run-r2", "last-r3"), items.map { it.key })
        assertTrue(items.last() is AskThreadItem.Latest)
        assertFalse(AskThread.isEmpty(s))
    }

    @Test
    fun emptyThreadOffersThreeExamplesThatOnlyFillTheBox() {
        assertTrue(AskThread.isEmpty(AskUiState()))
        assertTrue(AskThread.isEmpty(AskUiState(history = listOf(run("x", 1, null)))), "internal runs alone do not count as a conversation")
        assertEquals(3, ASK_EXAMPLES.size)
        assertEquals(listOf("Plan my evening", "Remind me to drink water every 2 hours", "What's left today?"), ASK_EXAMPLES.map { it.en })
    }

    @Test
    fun askWordingHasNoTechnicalTermsInAnyLanguage() {
        val keys = S.entries.filter { it.name.startsWith("ASK_") || it.name == "SUB_ASK" }
        val texts = keys.flatMap { listOfNotNull(it.en, it.te, it.hi) } +
            listOf(AskMessages.MODEL_NOT_RUNNING, AskMessages.MODEL_MISSING, AskMessages.MODEL_MISMATCH, AskMessages.MODEL_STARTING, AskMessages.NOTHING_CHANGED)
        val banned = listOf("planner", "quarantined", "auto-committed", "brain", "reader", "model", "llm")
        for (t in texts) {
            for (b in banned) assertFalse(t.lowercase().contains(b), "\"$t\" contains \"$b\"")
            assertFalse(Regex("\\bAI\\b").containsMatchIn(t), "\"$t\" says AI")
        }
        assertEquals("Ask, plan or capture — changes wait for your OK", S.SUB_ASK.en)
    }
}
