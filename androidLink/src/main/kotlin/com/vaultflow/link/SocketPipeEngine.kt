package com.vaultflow.link

import com.vaultflow.shared.sync.BytePipe
import com.vaultflow.shared.sync.BytePipeServer
import com.vaultflow.shared.sync.PipeCodes
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Finds `_vaultflow._tcp` endpoints for an NSD instance name (Android: [NsdLanResolver]). */
fun interface LanResolver {
    fun resolve(serviceName: String, timeoutMs: Int): List<InetSocketAddress>
}

/**
 * LINK's dumb TCP byte pipe (ARCHITECTURE §3, §9). Opaque bytes only: never parsed, stored or logged
 * (this class has no logger at all). LAN-only: targets must be IPv4 literals in loopback, site-local or
 * link-local ranges (no DNS, no internet hosts). Every read/connect has a timeout; idle streams are reaped.
 */
class SocketPipeEngine(
    private val resolver: LanResolver? = null,
    private val maxStreams: Int = 4,
    private val idleTimeoutMs: Long = 120_000L,
    private val nsdTimeoutMs: Int = 3_000,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : BytePipeServer {
    private class Stream(val socket: Socket, @Volatile var lastUsedMs: Long)

    private val streams = ConcurrentHashMap<Int, Stream>()
    private val nextHandle = AtomicInteger(1)

    val openStreams: Int get() = streams.size

    override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int {
        reapIdle()
        if (port !in 1..65535) return PipeCodes.BAD_ARGS
        val hint = lanAddress(host) ?: return PipeCodes.BAD_ARGS
        if (streams.size >= maxStreams) return PipeCodes.TOO_MANY
        val timeout = connectTimeoutMs.coerceIn(500, 30_000)
        connect(InetSocketAddress(hint, port), timeout)?.let { return register(it) }
        val nsd = resolver
        if (nsd != null && serviceName.isNotBlank()) {
            val found = runCatching { nsd.resolve(serviceName, nsdTimeoutMs) }.getOrDefault(emptyList())
            for (addr in found) {
                val a = addr.address ?: continue
                if (!isLan(a)) continue
                connect(addr, timeout)?.let { return register(it) }
            }
        }
        return PipeCodes.CONNECT_FAILED
    }

    override fun send(handle: Int, bytes: ByteArray): Int {
        val s = streams[handle] ?: return PipeCodes.BAD_HANDLE
        if (bytes.size > BytePipe.MAX_CHUNK) return PipeCodes.BAD_ARGS
        return try {
            val out = s.socket.getOutputStream()
            out.write(bytes)
            out.flush()
            s.lastUsedMs = nowMs()
            PipeCodes.OK
        } catch (_: IOException) {
            close(handle)
            PipeCodes.IO
        }
    }

    override fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?> {
        val s = streams[handle] ?: return PipeCodes.BAD_HANDLE to null
        val buf = ByteArray(maxBytes.coerceIn(1, BytePipe.MAX_CHUNK))
        return try {
            s.socket.soTimeout = timeoutMs.coerceIn(1, 30_000)
            val n = s.socket.getInputStream().read(buf)
            s.lastUsedMs = nowMs()
            if (n < 0) {
                close(handle)
                PipeCodes.EOF to null
            } else {
                n to buf.copyOf(n)
            }
        } catch (_: SocketTimeoutException) {
            0 to ByteArray(0)
        } catch (_: IOException) {
            close(handle)
            PipeCodes.IO to null
        }
    }

    override fun close(handle: Int) {
        streams.remove(handle)?.let { runCatching { it.socket.close() } }
    }

    fun closeAll() {
        for (h in streams.keys.toList()) close(h)
    }

    private fun register(socket: Socket): Int {
        val h = nextHandle.getAndUpdate { if (it >= Int.MAX_VALUE - 1) 1 else it + 1 }
        streams[h] = Stream(socket, nowMs())
        return h
    }

    private fun connect(addr: InetSocketAddress, timeoutMs: Int): Socket? {
        val s = Socket()
        return try {
            s.tcpNoDelay = true
            s.connect(addr, timeoutMs)
            s
        } catch (_: IOException) {
            runCatching { s.close() }
            null
        }
    }

    private fun reapIdle() {
        val cutoff = nowMs() - idleTimeoutMs
        for ((h, s) in streams) if (s.lastUsedMs < cutoff) close(h)
    }

    companion object {
        private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        /** Parses an IPv4 literal WITHOUT DNS and returns it only if it is a LAN/loopback address. */
        fun lanAddress(host: String): InetAddress? {
            val m = IPV4.matchEntire(host) ?: return null
            val octets = m.groupValues.drop(1).map { it.toInt() }
            if (octets.any { it !in 0..255 }) return null
            val addr = InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
            return addr.takeIf { isLan(it) }
        }

        fun isLan(a: InetAddress): Boolean =
            a is Inet4Address && (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress)
    }
}
