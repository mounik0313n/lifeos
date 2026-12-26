package com.vaultflow.shared

import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.UpiParseResult
import com.vaultflow.shared.store.EventStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Owner decision (2026-12-26): Money is removed from the app. With recordPayments = false (what the
 * phone uses) a payment notification stores nothing (no event, no signal, no ledger row), and an
 * OTP is still dropped before anything is parsed. Synthetic notifications only.
 */
class PaymentsNotRecordedTest {
    private val gpay = "com.google.android.apps.nbu.paisa.user"

    @Test
    fun paymentNotificationStoresNothing() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { 1_000_000L })
        val svc = ConnectorService(db, store, { 1_000_000L }, connectors = emptyList(), recordPayments = false)

        val res = svc.onNotification(RawNotification(gpay, "₹2,500 paid to Demo Electronics", "Paid via UPI", 1_000_000L, "k1"))

        assertEquals(UpiParseResult.NotTransaction, res)
        assertTrue(db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().isEmpty(), "no event")
        assertTrue(db.connectorsQueries.selectAllLedger().executeAsList().isEmpty(), "no ledger row")
    }

    @Test
    fun otpIsStillDroppedFirst() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { 1_000_000L })
        val svc = ConnectorService(db, store, { 1_000_000L }, connectors = emptyList(), recordPayments = false)

        val res = svc.onNotification(RawNotification(gpay, "GPay", "482913 is your OTP. Do not share it", 1_000_000L, "otp"))

        assertEquals(UpiParseResult.DroppedSensitive, res)
        assertTrue(db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().isEmpty())
    }
}
