package com.vaultflow.shared.sync

/**
 * Address classes for sync dialing and binding (ARCHITECTURE §9/§19, owner decision 2026-12-26: sync
 * also over the owner's Tailscale tailnet). Pure string checks over IP LITERALS only: no DNS, no
 * java.net (commonMain). Allowed sync addresses are
 * - LAN IPv4: loopback 127/8, site-local 10/8, 172.16/12, 192.168/16, link-local 169.254/16;
 * - Tailscale: IPv4 100.64.0.0/10 (CGNAT range Tailscale assigns) or IPv6 fd7a:115c:a1e0::/48.
 * Everything else (public addresses, host names) is refused.
 */
object SyncAddresses {
    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val IPV6 = Regex("""^[0-9a-fA-F:]{2,39}$""")

    fun parseIpv4(host: String): IntArray? {
        val m = IPV4.matchEntire(host) ?: return null
        val o = m.groupValues.drop(1).map { it.toInt() }
        if (o.any { it !in 0..255 }) return null
        return o.toIntArray()
    }

    /** First three hextets of an IPv6 literal (zone ids refused), or null if it is not a plain IPv6 literal. */
    private fun ipv6Prefix(host: String): IntArray? {
        if (!IPV6.matches(host) || !host.contains(':')) return null
        if (host.indexOf("::") != host.lastIndexOf("::")) return null
        val head = host.substringBefore("::").split(':').filter { it.isNotEmpty() }
        if (head.any { it.length > 4 }) return null
        val groups = head.map { it.toInt(16) }
        if (!host.contains("::") && host.split(':').size != 8) return null
        return IntArray(3) { groups.getOrElse(it) { 0 } }
    }

    fun isLanV4(host: String): Boolean {
        val o = parseIpv4(host) ?: return false
        return o[0] == 127 || o[0] == 10 || (o[0] == 172 && o[1] in 16..31) ||
            (o[0] == 192 && o[1] == 168) || (o[0] == 169 && o[1] == 254)
    }

    /** 100.64.0.0/10. */
    fun isTailnetV4(host: String): Boolean {
        val o = parseIpv4(host) ?: return false
        return o[0] == 100 && o[1] in 64..127
    }

    /** fd7a:115c:a1e0::/48. */
    fun isTailnetV6(host: String): Boolean {
        val p = ipv6Prefix(host) ?: return false
        return p[0] == 0xfd7a && p[1] == 0x115c && p[2] == 0xa1e0
    }

    fun isIpv6Literal(host: String): Boolean = ipv6Prefix(host) != null

    fun isTailnet(host: String): Boolean = isTailnetV4(host) || isTailnetV6(host)

    /** A literal LINK / Desk may dial for sync: LAN IPv4 or a Tailscale address. */
    fun isDialable(host: String): Boolean = isLanV4(host) || isTailnet(host)

    /**
     * A route a PEER may advertise for itself (pairing hints): dialable, but never loopback (127/8, its own
     * machine, which on the receiving device means "me") nor link-local 169.254/16 (not routable across
     * links). Only the address this device actually dialed may be loopback (selftests, emulator host).
     */
    fun isRemoteRouteHint(host: String): Boolean {
        if (!isDialable(host)) return false
        val o = parseIpv4(host) ?: return true // IPv6: only Tailscale literals are dialable
        return o[0] != 127 && !(o[0] == 169 && o[1] == 254)
    }

    /** "a.b.c.d:port" or "[v6]:port" -> (host, port); null when malformed. */
    fun parseHostPort(hint: String): Pair<String, Int>? {
        val s = hint.trim()
        val host: String
        val portText: String
        if (s.startsWith("[")) {
            val close = s.indexOf(']')
            if (close < 0 || close + 1 >= s.length || s[close + 1] != ':') return null
            host = s.substring(1, close)
            portText = s.substring(close + 2)
            if (!isIpv6Literal(host)) return null
        } else {
            host = s.substringBeforeLast(':', "")
            portText = s.substringAfterLast(':', "")
            if (parseIpv4(host) == null) return null
        }
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return host to port
    }

    fun formatHostPort(host: String, port: Int): String = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    /**
     * Normalizes a user-typed laptop address ("100.101.1.2", "100.101.1.2:47811", "[fd7a:...]:47811")
     * to "host:port" using [defaultPort] when no port is given. Null when it is not a dialable literal.
     */
    fun normalizeManual(input: String, defaultPort: Int): String? {
        val s = input.trim()
        if (s.isEmpty()) return null
        val parsed = parseHostPort(s) ?: when {
            parseIpv4(s) != null || isIpv6Literal(s) -> s to defaultPort
            else -> null
        } ?: return null
        if (!isDialable(parsed.first) || parsed.second !in 1..65535) return null
        return formatHostPort(parsed.first, parsed.second)
    }
}

/**
 * Where a paired peer can be reached (device-local). [lan] is the classic `lan_hint` ("ip:port", empty for
 * a phone that never listens), [tailnet] the pairing code's `tsHint`, [manual] the owner-typed "Laptop
 * address (Tailscale)". Persisted in the existing `local_sync_peer_secrets.lan_hint` column as
 * `"<lan> ts=<tailnet> addr=<manual>"` so no schema change is needed; a plain old "ip:port" value decodes
 * unchanged (backward compatible).
 */
data class PeerRoutes(val lan: String, val tailnet: String? = null, val manual: String? = null) {
    fun encode(): String = buildString {
        append(lan.trim())
        tailnet?.takeIf { it.isNotBlank() }?.let { append(" ").append(TS).append(it.trim()) }
        manual?.takeIf { it.isNotBlank() }?.let { append(" ").append(ADDR).append(it.trim()) }
    }

    /** Dial order after the LAN step (§9 Tailscale decision): tailnet hint, then the manual address. */
    fun fallbacks(): List<String> = listOfNotNull(tailnet, manual).map { it.trim() }.filter { it.isNotEmpty() && it != lan }.distinct()

    companion object {
        private const val TS = "ts="
        private const val ADDR = "addr="

        fun decode(raw: String): PeerRoutes {
            var lan = ""
            var ts: String? = null
            var manual: String? = null
            for (tok in raw.trim().split(' ').filter { it.isNotEmpty() }) {
                when {
                    tok.startsWith(TS) -> ts = tok.removePrefix(TS).ifEmpty { null }
                    tok.startsWith(ADDR) -> manual = tok.removePrefix(ADDR).ifEmpty { null }
                    lan.isEmpty() && !tok.contains('=') -> lan = tok
                }
            }
            return PeerRoutes(lan, ts, manual)
        }
    }
}

/** Which step of the connect order a candidate belongs to. */
enum class DialRoute { LAN_HINT, LAN_NSD, TAILNET, MANUAL }

data class DialCandidate(val host: String, val port: Int, val route: DialRoute, val timeoutMs: Int)

/**
 * LINK's connect order (owner decision 2026-12-26), pure and shared so LINK and the host tests run the
 * same logic: (1) the LAN hint with a SHORT timeout, (2) NSD `_vaultflow._tcp` results (LAN only, short
 * timeout), (3) the tailnet hint, (4) the owner-typed laptop address. Only [SyncAddresses.isDialable]
 * literals are ever tried; duplicates are skipped. Bytes only: nothing here sees plaintext.
 */
object PipeDialOrder {
    const val LAN_TIMEOUT_MS = 2_500
    const val NSD_TIMEOUT_MS = 3_000

    /**
     * Static candidates without NSD: the LAN hint first (a tailnet address there, e.g. a Desk with only
     * Tailscale up, is labelled TAILNET and gets the full timeout), then [fallbacks] in the order CORE gave
     * them (`PeerRoutes.fallbacks()`: tailnet hint, then the manual address). LAN literals get the short
     * timeout, tailnet literals the full one (DERP relays can be slow to open).
     */
    fun candidates(host: String, port: Int, fallbacks: List<String>, connectTimeoutMs: Int): List<DialCandidate> {
        val full = connectTimeoutMs.coerceIn(500, 30_000)
        val short = minOf(LAN_TIMEOUT_MS, full)
        val out = mutableListOf<DialCandidate>()
        fun add(h: String, p: Int, lanRoute: DialRoute) {
            if (p !in 1..65535 || !SyncAddresses.isDialable(h)) return
            if (out.any { it.host == h && it.port == p }) return
            val ts = SyncAddresses.isTailnet(h)
            out += DialCandidate(h, p, if (ts) DialRoute.TAILNET else lanRoute, if (ts) full else short)
        }
        add(host, port, DialRoute.LAN_HINT)
        for (f in fallbacks) {
            val hp = SyncAddresses.parseHostPort(f) ?: continue
            add(hp.first, hp.second, DialRoute.MANUAL)
        }
        return out
    }

    /**
     * Runs the full order: LAN hint → NSD (only if [nsd] and [serviceName] given) → tailnet → manual.
     * [connect] returns a connection or null; [onAttempt] sees every candidate tried (tests / counters).
     * Returns null when nothing connected. [S] is the socket type (kept generic for commonMain).
     */
    fun <S : Any> dial(
        host: String,
        port: Int,
        serviceName: String,
        fallbacks: List<String>,
        connectTimeoutMs: Int,
        nsd: ((serviceName: String, timeoutMs: Int) -> List<Pair<String, Int>>)?,
        connect: (DialCandidate) -> S?,
        onAttempt: (DialCandidate, Boolean) -> Unit = { _, _ -> },
    ): S? {
        val all = candidates(host, port, fallbacks, connectTimeoutMs)
        val tried = mutableSetOf<Pair<String, Int>>()
        fun attempt(c: DialCandidate): S? {
            if (!tried.add(c.host to c.port)) return null
            val s = runCatching { connect(c) }.getOrNull()
            onAttempt(c, s != null)
            return s
        }
        val lanFirst = all.firstOrNull { it.route == DialRoute.LAN_HINT }
        lanFirst?.let { c -> attempt(c)?.let { return it } }
        if (nsd != null && serviceName.isNotBlank()) {
            val found = runCatching { nsd(serviceName, NSD_TIMEOUT_MS) }.getOrDefault(emptyList())
            for ((h, p) in found) {
                if (!SyncAddresses.isLanV4(h) || p !in 1..65535) continue
                attempt(DialCandidate(h, p, DialRoute.LAN_NSD, minOf(LAN_TIMEOUT_MS, connectTimeoutMs.coerceIn(500, 30_000))))?.let { return it }
            }
        }
        for (c in all) {
            if (c === lanFirst) continue
            attempt(c)?.let { return it }
        }
        return null
    }

    /** True when [host] / [fallbacks] contain at least one dialable literal (else LINK answers BAD_ARGS). */
    fun hasAnyTarget(host: String, port: Int, fallbacks: List<String>): Boolean = candidates(host, port, fallbacks, 10_000).isNotEmpty()
}
