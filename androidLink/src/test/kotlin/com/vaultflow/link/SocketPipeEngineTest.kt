package com.vaultflow.link

import com.vaultflow.shared.sync.PipeCodes
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** LINK byte pipe against a real loopback TCP echo server (no Android framework needed). */
class SocketPipeEngineTest {
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val port = server.localPort

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use {
                        val inp = it.getInputStream()
                        val out = it.getOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = runCatching { inp.read(buf) }.getOrDefault(-1)
                            if (n < 0) break
                            if (n == 1 && buf[0] == 'Q'.code.toByte()) break // test: server closes
                            out.write(buf, 0, n)
                            out.flush()
                        }
                    }
                }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        server.close()
    }

    private fun readExactly(engine: SocketPipeEngine, h: Int, n: Int): ByteArray {
        val acc = java.io.ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + 5_000
        while (acc.size() < n && System.currentTimeMillis() < deadline) {
            val (code, bytes) = engine.receive(h, 65_536, 500)
            assertTrue(code >= 0, "receive failed: $code")
            if (bytes != null) acc.write(bytes)
        }
        return acc.toByteArray()
    }

    @Test
    fun opaqueBytesRoundTripUnchanged() {
        val engine = SocketPipeEngine()
        val h = engine.open("127.0.0.1", port, "", 2_000)
        assertTrue(h > 0)
        val payload = ByteArray(40_000) { (it * 31 + 7).toByte() }
        assertEquals(PipeCodes.OK, engine.send(h, payload))
        assertContentEquals(payload, readExactly(engine, h, payload.size))
        engine.close(h)
        assertEquals(0, engine.openStreams)
    }

    @Test
    fun receiveTimesOutWithEmptyChunk() {
        val engine = SocketPipeEngine()
        val h = engine.open("127.0.0.1", port, "", 2_000)
        val (code, bytes) = engine.receive(h, 1024, 50)
        assertEquals(0, code)
        assertNotNull(bytes)
        assertEquals(0, bytes.size)
        engine.closeAll()
    }

    @Test
    fun peerCloseIsEofAndReleasesHandle() {
        val engine = SocketPipeEngine()
        val h = engine.open("127.0.0.1", port, "", 2_000)
        engine.send(h, byteArrayOf('Q'.code.toByte()))
        var last: Pair<Int, ByteArray?> = 0 to ByteArray(0)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            last = engine.receive(h, 1024, 200)
            if (last.first != 0) break
        }
        assertEquals(PipeCodes.EOF, last.first)
        assertNull(last.second)
        assertEquals(PipeCodes.BAD_HANDLE, engine.send(h, byteArrayOf(1)))
    }

    @Test
    fun handlesAreIsolatedAndUnknownHandleRejected() {
        val engine = SocketPipeEngine()
        val a = engine.open("127.0.0.1", port, "", 2_000)
        val b = engine.open("127.0.0.1", port, "", 2_000)
        assertTrue(a != b)
        engine.send(a, byteArrayOf(1, 2, 3))
        engine.send(b, byteArrayOf(9))
        assertContentEquals(byteArrayOf(1, 2, 3), readExactly(engine, a, 3))
        assertContentEquals(byteArrayOf(9), readExactly(engine, b, 1))
        assertEquals(PipeCodes.BAD_HANDLE, engine.receive(999, 10, 10).first)
        engine.closeAll()
    }

    @Test
    fun streamLimitEnforced() {
        val engine = SocketPipeEngine(maxStreams = 2)
        engine.open("127.0.0.1", port, "", 2_000)
        engine.open("127.0.0.1", port, "", 2_000)
        assertEquals(PipeCodes.TOO_MANY, engine.open("127.0.0.1", port, "", 2_000))
        engine.closeAll()
    }

    @Test
    fun onlyLanIpv4LiteralsAreDialed() {
        val engine = SocketPipeEngine()
        assertEquals(PipeCodes.BAD_ARGS, engine.open("8.8.8.8", 443, "", 500))
        assertEquals(PipeCodes.BAD_ARGS, engine.open("example.com", 443, "", 500))
        assertEquals(PipeCodes.BAD_ARGS, engine.open("127.0.0.1", 0, "", 500))
        assertEquals(PipeCodes.BAD_ARGS, engine.open("300.1.1.1", 80, "", 500))
        assertNotNull(SocketPipeEngine.lanAddress("192.168.1.20"))
        assertNotNull(SocketPipeEngine.lanAddress("10.0.0.5"))
        assertNotNull(SocketPipeEngine.lanAddress("172.20.1.1"))
        assertNull(SocketPipeEngine.lanAddress("100.64.0.1"))
    }

    @Test
    fun staleHintFallsBackToNsdResolvedEndpoint() {
        val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).also { it.close() }.localPort
        var askedFor = ""
        val engine = SocketPipeEngine(resolver = { name, _ ->
            askedFor = name
            listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        })
        val h = engine.open("127.0.0.1", dead, "desknode1", 1_000)
        assertTrue(h > 0, "expected NSD fallback to connect, got $h")
        assertEquals("desknode1", askedFor)
        engine.closeAll()
    }

    @Test
    fun unreachableWithoutResolverIsConnectFailed() {
        val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).also { it.close() }.localPort
        assertEquals(PipeCodes.CONNECT_FAILED, SocketPipeEngine().open("127.0.0.1", dead, "x", 1_000))
    }

    @Test
    fun deadLanHintFallsBackToTailnetOrManualAddressAfterNsd() {
        val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).also { it.close() }.localPort
        val order = mutableListOf<String>()
        val engine = SocketPipeEngine(resolver = { _, _ ->
            order += "nsd"
            emptyList()
        })
        // Public / DNS fallbacks are ignored; the loopback fallback stands in for the tailnet hint.
        val h = engine.open("127.0.0.1", dead, "desknode1", 1_000, listOf("8.8.8.8:443", "example.com:1", "127.0.0.1:$port"))
        order += "connected"
        assertTrue(h > 0, "expected the fallback to connect, got $h")
        assertEquals(listOf("nsd", "connected"), order, "NSD runs before the tailnet / manual fallbacks")
        engine.closeAll()
    }

    @Test
    fun missingLocalNetworkPermissionIsTypedErrorWithoutDialing() {
        var browsed = false
        val engine = SocketPipeEngine(
            resolver = { _, _ -> error("NSD must not run without the permission") },
            browser = { _ -> browsed = true; emptyList() },
            localNetworkAllowed = { false },
        )
        // A live LAN listener is NOT dialed: the typed code tells CORE to ask the owner (bug B1).
        assertEquals(PipeCodes.LOCAL_NETWORK_DENIED, engine.open("127.0.0.1", port, "desknode1", 1_000))
        assertEquals(0, engine.openStreams)
        assertTrue(engine.discover(500).isEmpty())
        assertFalse(browsed)
        assertEquals("local_network_denied", PipeCodes.name(PipeCodes.LOCAL_NETWORK_DENIED))
        // Granted again: the same call connects.
        val ok = SocketPipeEngine(localNetworkAllowed = { true }).open("127.0.0.1", port, "", 1_000)
        assertTrue(ok > 0)
    }

    @Test
    fun onlyPublicFallbacksAreBadArgs() {
        val engine = SocketPipeEngine()
        assertEquals(PipeCodes.BAD_ARGS, engine.open("", 0, "", 500, listOf("8.8.8.8:443", "example.ts.net:47811")))
        assertNotNull(SocketPipeEngine.literalAddress("100.101.102.103"))
        assertNotNull(SocketPipeEngine.literalAddress("fd7a:115c:a1e0::1"))
        assertNull(SocketPipeEngine.literalAddress("2001:db8::1"))
        assertNull(SocketPipeEngine.literalAddress("8.8.8.8"))
    }

    @Test
    fun nsdInstanceNameMatching() {
        assertTrue(NsdLanResolver.matches("abc123", "abc123"))
        assertTrue(NsdLanResolver.matches("abc123 (2)", "abc123"))
        assertFalse(NsdLanResolver.matches("abc1234", "abc123"))
        assertFalse(NsdLanResolver.matches(null, "abc123"))
    }
}
