package com.vaultflow.shared

import com.vaultflow.shared.guardian.EngineStarter
import com.vaultflow.shared.guardian.EngineState
import com.vaultflow.shared.guardian.RegexInitCheck
import com.vaultflow.shared.store.VAULT_OPEN_FAILED
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Robustness audit 2026-12-26: one ICU-invalid regex threw inside the phone's composition start and, because the
 * whole start sat in one try, killed rules, life, sync, Guardian scheduling and the clean-start mark. Each engine /
 * service now starts on its own; a failure is a class-name code, never content, and never fails awaitReady().
 */
class EngineIsolationTest {
    private class SyntheticServiceBug : IllegalStateException("SYNTHETIC secret text that must never be logged")

    @Test
    fun oneFailingEngineDoesNotStopTheOthers() {
        val lines = mutableListOf<String>()
        val engines = EngineStarter { lines += it }
        val a = engines.start("rules") { throw SyntheticServiceBug() }
        val b = engines.start("life") { "life-ok" }
        engines.skip("sync", "safe_mode")
        assertNull(a)
        assertEquals("life-ok", b)
        assertEquals(listOf("rules"), engines.failed())
        assertEquals(EngineState.OK, engines.stateOf("life")?.state)
        assertEquals(
            listOf(
                "ENGINE id=rules state=FAILED reason=SyntheticServiceBug",
                "ENGINE id=life state=OK",
                "ENGINE id=sync state=SKIPPED reason=safe_mode",
            ),
            lines,
        )
        assertFalse(lines.any { "SYNTHETIC" in it }, "codes only, never the exception message")
        assertEquals("rules=FAILED(SyntheticServiceBug) life=OK sync=SKIPPED", engines.stateCodes())
    }

    private fun runtime(failing: String?) = VaultFlowRuntime(
        nodeId = "n_isolation",
        ioDispatcher = Dispatchers.Unconfined,
        clockNowMs = { 1_798_000_000_000L },
        openDatabase = { createTestDatabase() },
        serviceStartHook = { id -> if (id == failing) throw SyntheticServiceBug() },
    )

    @Test
    fun aFailingServiceNeverFailsAwaitReadyOrShowsTheVaultCard() = runBlockingTest {
        val rt = runtime(failing = "sync")
        rt.start()
        val ready = withTimeoutOrNull(5_000) { runCatching { rt.awaitReady() } }
        assertNotNull(ready, "awaitReady must not hang")
        assertTrue(ready.isSuccess, "a service bug is not a vault-open failure: ${ready.exceptionOrNull()}")
        assertTrue(rt.uiState.value.warnings.none { it.kind == VAULT_OPEN_FAILED }, "no \"Couldn't open your vault\" card")
        assertNull(rt.uiState.value.dbError)
        val sync = rt.services.stateOf("sync")
        assertEquals(EngineState.FAILED, sync?.state)
        assertEquals("SyntheticServiceBug", sync?.reason)
        assertEquals(listOf("sync"), rt.services.failed())

        // Capture (another service) still works end to end.
        val handle = rt.submitCapture("SYNTHETIC isolation capture")
        rt.flushPending()
        val ids = ready.getOrThrow().database.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }
        assertTrue(handle.itemId.value in ids, "capture persisted while sync is down")
        // Only the broken service's callers fail.
        assertTrue(runCatching { rt.getSyncSession() }.isFailure)
    }

    @Test
    fun dependentsOfAFailedServiceAreSkippedNotCrashed() = runBlockingTest {
        val rt = runtime(failing = "dayplan")
        rt.start()
        rt.awaitReady()
        assertEquals(EngineState.FAILED, rt.services.stateOf("dayplan")?.state)
        assertEquals(EngineState.SKIPPED, rt.services.stateOf("drafts")?.state)
        assertEquals(EngineState.SKIPPED, rt.services.stateOf("guide")?.state)
        assertEquals(EngineState.OK, rt.services.stateOf("capture")?.state)
        assertEquals(EngineState.OK, rt.services.stateOf("interpreter")?.state)
        assertEquals(EngineState.OK, rt.services.stateOf("approvals")?.state)
    }

    @Test
    fun allServicesStartOnAHealthyVault() = runBlockingTest {
        val rt = runtime(failing = null)
        rt.start()
        rt.awaitReady()
        assertEquals(emptyList(), rt.services.failed())
        for (id in listOf("retrieval", "capture", "dayplan", "drafts", "interpreter", "sync", "approvals", "ask", "guide")) {
            assertEquals(EngineState.OK, rt.services.stateOf(id)?.state, id)
        }
    }

    @Test
    fun everyRegexHolderInitialises() {
        // JVM twin of the phone's REGEX_CHECK hook (on Android the same objects initialise under ICU).
        val r = RegexInitCheck.run()
        assertEquals(emptyList(), r.failed)
        assertEquals(RegexInitCheck.targets.size, r.ok)
        assertEquals("ok=${r.ok} failed=-", r.logLine())
    }
}
