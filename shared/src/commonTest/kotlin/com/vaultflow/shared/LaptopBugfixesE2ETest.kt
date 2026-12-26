package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DbOpenFailedException
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultGate
import com.vaultflow.shared.ui.onboarding.OnboardingController
import com.vaultflow.shared.ui.onboarding.OnboardingPlatform
import com.vaultflow.shared.ui.vaultGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Owner's laptop, 2026-12-26 (lane laptop-bugfixes), through the real runtime path:
 *  - "Not today" never lists deleted / done items: Remove test data (item.deleted saga) → state, and the stored
 *    list after the automatic and the manual Re-plan.
 *  - A failed vault open is visible and retried: never an empty vault or the setup flow while the data is not open.
 * Only the clock and the DB-open boundary are faked.
 */
class LaptopBugfixesE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))

    @Test
    fun notTodayDropsDeletedAndDoneItemsAndReplanRewritesIt() = runBlockingTest {
        val runtime = VaultFlowRuntime(nodeId = "n_fix01", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { ist(21, 0) }, openDatabase = { createTestDatabase() })
        runtime.start()
        val ready = runtime.awaitReady()
        // 21:00 → 90 free minutes before 22:30: 3 × 30-min tasks fit at most, the rest overflow.
        for (n in 1..8) runtime.submitCapture("vf lat $n today", source = "app") // harness text (phone-test.ps1)
        val owner = listOf("call the bank", "pack the bag", "water plants").map { runtime.submitCapture(it, source = "app").itemId.value }
        runtime.flushPending()
        runtime.replanToday()
        val before = runtime.uiState.value.plan.notToday
        assertTrue(before.any { it.title.startsWith("vf lat") }, "harness tasks overflow first: $before")

        // Remove test data = one item.deleted saga, exactly as Settings → Data does.
        val removed = runtime.dataTools().removeTestData()
        assertEquals(8, removed.items)
        runtime.refreshStateAwait()
        val after = runtime.uiState.value.plan
        assertTrue(after.notToday.none { it.title.startsWith("vf lat") }, "deleted items must leave Not today at once: ${after.notToday}")
        assertTrue(after.blocks.none { it.title.startsWith("vf lat") && it.startAt >= ist(21, 0) }, "no future block for a deleted item: ${after.blocks}")

        // The stored list is rewritten too (automatic items_changed re-plan), and again after a manual Re-plan.
        runtime.refreshStateAwait()
        val day = after.day
        val deletedIds = ready.database.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList().filter { it.deleted == 1L }.map { it.id }.toSet()
        assertEquals(8, deletedIds.size)
        fun stored() = ready.database.vaultFlowQueries.selectPlanDay(day).executeAsOne().not_today
        assertTrue(deletedIds.none { it in stored() }, "auto re-plan must drop deleted ids from plan_days")
        runtime.replanToday()
        assertTrue(deletedIds.none { it in stored() }, "Re-plan keeps them out")
        assertTrue(runtime.uiState.value.plan.notToday.none { it.itemId in deletedIds })

        // A Not-today task marked done leaves the list too.
        val overflowOwner = runtime.uiState.value.plan.notToday.map { it.itemId }.firstOrNull { it in owner }
        if (overflowOwner != null) {
            runtime.setTaskDone(overflowOwner, true)
            runtime.refreshStateAwait()
            assertTrue(runtime.uiState.value.plan.notToday.none { it.itemId == overflowOwner }, "done task must leave Not today")
        }
    }

    @Test
    fun vaultOpenFailsOnceThenRetriesAutomatically() = runBlockingTest {
        var calls = 0
        val log = mutableListOf<String>()
        val runtime = VaultFlowRuntime(
            nodeId = "n_fix02", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { ist(10) },
            openDatabase = { calls++; if (calls == 1) error("database is locked") else createTestDatabase() },
            engineLog = { log += it }, vaultRetryDelayMs = 10,
        )
        assertEquals(VaultGate.OPENING, vaultGate(runtime.uiState.value), "before start: Opening, never an empty vault")
        runtime.start()
        withTimeout(5_000) { runtime.awaitReady() }
        runtime.refreshStateAwait()
        assertEquals(2, calls)
        assertEquals(listOf("vault_open_failed code=IllegalStateException attempt=1"), log.filter { it.startsWith("vault_open_failed") })
        val s = runtime.uiState.value
        assertTrue(s.dbReady)
        assertNull(s.vaultError)
        assertNull(vaultGate(s))
        assertTrue(s.warnings.none { it.kind == com.vaultflow.shared.store.VAULT_OPEN_FAILED })
    }

    @Test
    fun vaultOpenFailsTwiceShowsRetryAndOnboardingWaitsForTheVault() = runBlockingTest {
        var calls = 0
        val log = mutableListOf<String>()
        val runtime = VaultFlowRuntime(
            nodeId = "n_fix03", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { ist(10) },
            openDatabase = { calls++; if (calls <= 2) error("database is locked") else createTestDatabase() },
            engineLog = { log += it }, vaultRetryDelayMs = 10,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val onboarding = OnboardingController(runtime, scope, object : OnboardingPlatform { override val isPhone = false }, clockNowMs = { ist(10) })
            onboarding.start()
            runtime.start()
            runtime.dbState.first { it is DbState.Failed }
            assertFailsWith<DbOpenFailedException> { runtime.awaitReady() }
            runtime.refreshState() // a refresh while not open must not clear the error or show an empty vault
            val failed = runtime.uiState.value
            assertEquals(VaultGate.FAILED, vaultGate(failed))
            assertEquals("IllegalStateException", failed.vaultError)
            assertFalse(failed.dbReady)
            assertTrue(failed.warnings.any { it.kind == com.vaultflow.shared.store.VAULT_OPEN_FAILED })
            assertEquals(2, log.count { it.startsWith("vault_open_failed") })
            assertFalse(onboarding.state.value.visible, "setup must never show while the vault is not loaded")
            assertFalse(onboarding.state.value.loaded)

            // "Retry" on the full-screen error → the vault opens, data shows, and only now setup may appear.
            VaultFlowIntentHandler(runtime, scope, nanoTime = { 0L }).handle(VaultFlowIntent.RetryVaultOpen)
            withTimeout(5_000) { runtime.awaitOpened() }
            withTimeout(5_000) { runtime.awaitReady() }
            runtime.refreshStateAwait()
            val ok = runtime.uiState.value
            assertEquals(3, calls)
            assertNull(vaultGate(ok))
            assertTrue(ok.dbReady)
            assertTrue(ok.warnings.none { it.kind == com.vaultflow.shared.store.VAULT_OPEN_FAILED })
            withTimeout(5_000) { onboarding.state.first { it.loaded } }
            assertTrue(onboarding.state.value.visible, "a fresh vault offers setup once it is loaded")
            assertFalse(runtime.retryVaultOpen(), "Retry is a no-op once open")
        } finally {
            scope.cancel()
        }
    }
}
