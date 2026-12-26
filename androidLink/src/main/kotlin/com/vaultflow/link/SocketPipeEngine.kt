package com.vaultflow.link

import com.vaultflow.shared.sync.BytePipe
import com.vaultflow.shared.sync.BytePipeServer
import com.vaultflow.shared.sync.DialCandidate
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeDialOrder
import com.vaultflow.shared.sync.SyncAddresses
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

/** Lists every `_vaultflow._tcp` instance (name -> endpoints) seen within [timeoutMs] (Android: [NsdLanResolver]). */
fun interface LanBrowser {
    fun browse(timeoutMs: Int): List<Pair<String, InetSocketAddress>>
}

/**
 * LINK's dumb TCP byte pipe (ARCHITECTURE §3, §9). Opaque bytes only: never parsed, stored or logged
 * (this class has no logger at all). Targets must be IP literals (no DNS, no internet hosts): LAN IPv4
 * (loopback, site-local, link-local) or, owner decision 2026-12-26, the owner's Tailscale tailnet
 * (100.64.0.0/10, fd7a:115c:a1e0::/48). Connect order ([PipeDialOrder]): LAN hint (short timeout) →
 * NSD → tailnet hint → manual laptop address. Every read/connect has a timeout; idle streams are reaped.
 */
class SocketPipeEngine(
    private val resolver: LanResolver? = null,
    private val browser: LanBrowser? = null,
    private val maxStreams: Int = 4,
    private val idleTimeoutMs: Long = 120_000L,
    private val nsdTimeoutMs: Int = 3_000,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Android 17+ `ACCESS_LOCAL_NETWORK` granted? False = typed [PipeCodes.LOCAL_NETWORK_DENIED] (bug B1). */
    private val localNetworkAllowed: () -> Boolean = { true },
) : BytePipeServer {
    private class Stream(val socket: Socket, @Volatile var lastUsedMs: Long)

    private val streams = ConcurrentHashMap<Int, Stream>()
    private val nextHandle = AtomicInteger(1)

    val openStreams: Int get() = streams.size

    override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int =
        open(host, port, serviceName, connectTimeoutMs, emptyList())

    override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int, fallbacks: List<String>): Int {
        reapIdle()
        if (!PipeDialOrder.hasAnyTarget(host, port, fallbacks)) return PipeCodes.BAD_ARGS
        if (streams.size >= maxStreams) return PipeCodes.TOO_MANY
        val lanAllowed = localNetworkAllowed()
        // No permission and only LAN targets: fail fast with the typed code (a tailnet route may still work).
        if (!lanAllowed && PipeDialOrder.candidates(host, port, fallbacks, connectTimeoutMs).none { SyncAddresses.isTailnet(it.host) }) {
            return PipeCodes.LOCAL_NETWORK_DENIED
        }
        val nsd = resolver.takeIf { lanAllowed }
        val socket = PipeDialOrder.dial(
            host = host,
            port = port,
            serviceName = serviceName,
            fallbacks = fallbacks,
            connectTimeoutMs = connectTimeoutMs,
            nsd = nsd?.let { r ->
                { name, _ -> r.resolve(name, nsdTimeoutMs).mapNotNull { a -> a.address?.hostAddress?.let { it to a.port } } }
            },
            connect = ::connect,
        )
        return socket?.let(::register) ?: if (lanAllowed) PipeCodes.CONNECT_FAILED else PipeCodes.LOCAL_NETWORK_DENIED
    }

    /** "instance<TAB>ip:port" for LAN IPv4 endpoints only (6-digit pairing). Names are NSD data, never trusted. */
    override fun discover(timeoutMs: Int): List<String> {
        val b = browser?.takeIf { localNetworkAllowed() } ?: return emptyList()
        return runCatching { b.browse(timeoutMs) }.getOrDefault(emptyList()).mapNotNull { (name, a) ->
            val ip = (a.address as? Inet4Address)?.hostAddress ?: return@mapNotNull null
            if (!SyncAddresses.isLanV4(ip) || a.port !in 1..65535) return@mapNotNull null
            "${name.replace('\t', ' ').take(63)}\t$ip:${a.port}"
        }.distinct()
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

    private fun connect(c: DialCandidate): Socket? {
        val addr = literalAddress(c.host) ?: return null
        val s = Socket()
        return try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(addr, c.port), c.timeoutMs)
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

        /**
         * A dialable literal ([SyncAddresses.isDialable]: LAN IPv4 or Tailscale) as an [InetAddress] WITHOUT
         * DNS: IPv4 from octets, IPv6 only after the strict literal check (getByName never resolves a literal).
         */
        fun literalAddress(host: String): InetAddress? {
            if (!SyncAddresses.isDialable(host)) return null
            SyncAddresses.parseIpv4(host)?.let { o -> return InetAddress.getByAddress(ByteArray(4) { o[it].toByte() }) }
            return if (SyncAddresses.isTailnetV6(host)) InetAddress.getByName(host) else null
        }
    }
}
