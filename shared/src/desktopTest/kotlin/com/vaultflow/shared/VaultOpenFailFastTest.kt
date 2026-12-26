package com.vaultflow.shared

import com.vaultflow.shared.store.DbOpenFailedException
import com.vaultflow.shared.store.VAULT_OPEN_FAILED
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phone audit 2026-12-26: when the vault cannot open, every waiter (phone composition, reminder engine, debug
 * receivers) must fail fast with the reason, and the UI must show ONE "Couldn't open your vault: <class>. [Repair]"
 * card naming only the exception class (never its message, which can carry paths or SQL).
 */
class VaultOpenFailFastTest {
    private class SyntheticOpenFailure : IllegalStateException("file:/synthetic/secret/path.db is not a database")

    @Test
    fun dependentStartupDeferredsFailFastWithTheReason() = runBlockingTest {
        val rt = VaultFlowRuntime(
            nodeId = "n_failfast1",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { 1_798_000_000_000L },
            openDatabase = { throw SyntheticOpenFailure() },
        )
        // Mirrors VaultFlowApplication: the composition deferred is failed with the awaitReady() error.
        val composition = CompletableDeferred<String>()
        rt.start()
        try {
            rt.awaitReady()
            composition.complete("never")
        } catch (t: Throwable) {
            composition.completeExceptionally(t)
        }
        val outcome = withTimeoutOrNull(2_000) { runCatching { composition.await() } }
        assertNotNull(outcome, "composition waiters must not time out")
        val err = outcome.exceptionOrNull()
        assertTrue(err is DbOpenFailedException, "got $err")
        // (coroutines' stack-trace recovery may wrap the exception once more: look down the cause chain)
        assertTrue(generateSequence<Throwable>(err) { it.cause }.any { it is SyntheticOpenFailure })

        val cards = rt.uiState.value.warnings.filter { it.kind == VAULT_OPEN_FAILED }
        assertEquals(1, cards.size)
        assertEquals("Couldn't open your vault: SyntheticOpenFailure.", cards.single().messageCode)
        assertFalse(cards.single().messageCode.contains("synthetic/secret"), "the card must not carry the exception message")
    }
}
