package com.vaultflow.shared

import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.sync.BytePipeServer
import com.vaultflow.shared.sync.LocalBytePipe
import com.vaultflow.shared.sync.PhoneSyncService
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.isLocalNetworkDenied
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Bug B1 (Android 17, 2026-12-26): LINK without `ACCESS_LOCAL_NETWORK` answers the typed
 * [PipeCodes.LOCAL_NETWORK_DENIED]; the phone's pairing state then asks the owner to allow Saathi Link
 * instead of "Could not reach the laptop: PipeException". Once LINK may connect, the flag clears.
 */
class PhonePairLocalNetworkTest {
    private class FakeLink(var allowed: Boolean) : BytePipeServer {
        var opens = 0
        override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int {
            opens++
            return if (allowed) PipeCodes.CONNECT_FAILED else PipeCodes.LOCAL_NETWORK_DENIED
        }
        override fun send(handle: Int, bytes: ByteArray) = PipeCodes.BAD_HANDLE
        override fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?> = PipeCodes.BAD_HANDLE to null
        override fun close(handle: Int) = Unit
    }

    @Test
    fun deniedLinkPermissionIsShownAsAllowSaathiLink() = runBlockingTest {
        val db = createTestDatabase()
        val rt = VaultFlowRuntime("phone01", Dispatchers.IO, { 1_800_000_000_000L }, { db })
        rt.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val link = FakeLink(allowed = false)
            val sync = PhoneSyncService(rt, "phone01", LocalBytePipe(link), scope, { 1_800_000_000_000L }, autoTick = false)
            val r = sync.pairWithAddress("192.168.1.20")
            assertTrue(r.exceptionOrNull()?.isLocalNetworkDenied() == true)
            val s = sync.state.value
            assertTrue(s.linkNeedsLocalNetwork)
            assertFalse(s.pairing)
            assertFalse(s.message.orEmpty().contains("PipeException"), s.message)
            assertTrue(s.message.orEmpty().contains("Saathi Link"), s.message)

            link.allowed = true // owner allowed it in Saathi Link: the one retry clears the banner
            sync.pairWithAddress("192.168.1.20")
            assertFalse(sync.state.value.linkNeedsLocalNetwork)
            assertTrue(link.opens == 2)
        } finally {
            scope.cancel()
        }
    }
}
