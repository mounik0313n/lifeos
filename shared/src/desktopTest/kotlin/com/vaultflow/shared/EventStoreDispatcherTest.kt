package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking

class EventStoreDispatcherTest {

    // BUG 7: EventStore must run every transaction on its injected CoroutineDispatcher,
    // never on the caller's ("main") thread.
    @Test
    fun appendRunsTransactionOnInjectedDispatcherNotCallerThread() {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vf-fake-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vf-fake-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()

        try {
            var clockThreadName: String? = null
            var callerThreadName: String? = null
            val db = createTestDatabase()
            val store = EventStore(
                database = db,
                node = "desk01",
                clockNowMs = {
                    clockThreadName = Thread.currentThread().name
                    1_798_000_000_000L
                },
                ioDispatcher = ioDispatcher,
            )

            runBlocking(mainDispatcher) {
                callerThreadName = Thread.currentThread().name
                store.append(
                    listOf(Command.CreateItem(Id("disp-1"), ItemSnapshot(kind = "task", title = "OffMain"))),
                    Actor.USER,
                )
            }

            assertEquals(true, callerThreadName?.startsWith("vf-fake-main"), "Expected caller on vf-fake-main, got $callerThreadName")
            assertEquals(true, clockThreadName?.startsWith("vf-fake-io"), "Expected tx on vf-fake-io, got $clockThreadName")
            assertNotEquals(callerThreadName, clockThreadName, "Transaction must never execute on caller thread")
        } finally {
            mainDispatcher.close()
            ioDispatcher.close()
            mainExecutor.shutdown()
            ioExecutor.shutdown()
        }
    }
}
