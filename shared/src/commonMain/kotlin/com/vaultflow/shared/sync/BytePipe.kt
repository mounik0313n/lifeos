package com.vaultflow.shared.sync

/**
 * Where the LINK app should dial (ARCHITECTURE §3, §9). [host] is the IPv4 literal from the peer's
 * `lan_hint`; [serviceName] is the NSD instance-name hint (the peer's node id) LINK may use to find
 * the peer via `_vaultflow._tcp` discovery when the hint is stale. [fallbacks] ("host:port", owner
 * decision 2026-12-26) are tried AFTER the LAN steps, in order: the Desk's Tailscale hint, then the
 * owner-typed laptop address ([PipeDialOrder]). Carries no secrets.
 */
data class PipeTarget(val host: String, val port: Int, val serviceName: String, val fallbacks: List<String> = emptyList())

/** A pipe-level failure. [code] is one of [PipeCodes]; the message never contains payload bytes. */
class PipeException(val code: Int, message: String) : Exception(message)

/** True when [this] (or a cause) is LINK's typed "no local-network permission" error. */
fun Throwable.isLocalNetworkDenied(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is PipeException && it.code == PipeCodes.LOCAL_NETWORK_DENIED }

/** Wire status codes shared by CORE's pipe client and LINK's PipeService (negative = error). */
object PipeCodes {
    const val OK = 0
    const val DENIED = -1
    const val BAD_HANDLE = -2
    const val CONNECT_FAILED = -3
    const val IO = -4
    const val EOF = -5
    const val TOO_MANY = -6
    const val BAD_ARGS = -7
    const val TIMEOUT = -8
    const val UNAVAILABLE = -9
    const val UNTRUSTED_LINK = -10

    /**
     * Android 17+: LINK lacks the runtime `ACCESS_LOCAL_NETWORK` permission (granted only from LINK's own
     * screen), so it cannot reach the laptop. CORE shows "Allow Saathi Link to find your laptop".
     */
    const val LOCAL_NETWORK_DENIED = -11

    fun name(code: Int): String = when (code) {
        OK -> "ok"
        DENIED -> "denied"
        BAD_HANDLE -> "bad_handle"
        CONNECT_FAILED -> "connect_failed"
        IO -> "io"
        EOF -> "eof"
        TOO_MANY -> "too_many_streams"
        BAD_ARGS -> "bad_args"
        TIMEOUT -> "timeout"
        UNAVAILABLE -> "link_unavailable"
        UNTRUSTED_LINK -> "link_untrusted"
        LOCAL_NETWORK_DENIED -> "local_network_denied"
        else -> "code_$code"
    }
}

/**
 * The dumb byte pipe LINK exposes to CORE (§3): opaque bytes in, opaque bytes out. Implementations
 * never parse, store or log payloads. All crypto (Noise) and protocol (HELLO/PUSH/ACK) stay in CORE.
 */
interface BytePipe {
    /** Opens one TCP stream to [target]; returns a handle > 0. Throws [PipeException]. */
    suspend fun open(target: PipeTarget, connectTimeoutMs: Int): Int

    /** Writes all of [bytes] (at most [MAX_CHUNK] per call). */
    suspend fun send(handle: Int, bytes: ByteArray)

    /** Up to [maxBytes]; an EMPTY array means "nothing within [timeoutMs]"; null means the peer closed. */
    suspend fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): ByteArray?

    suspend fun close(handle: Int)

    /**
     * Desks announcing `_vaultflow._tcp` on the LAN (6-digit pairing, owner decision 2026-12-26), as raw
     * "instanceName<TAB>ip:port" entries. Discovery is a hint only: identity comes from the 6 digits.
     * Default: none (older LINK builds), so the phone shows an address field.
     */
    suspend fun discover(timeoutMs: Int): List<String> = emptyList()

    companion object {
        /** Binder transactions stay far below the 1 MB binder buffer. */
        const val MAX_CHUNK = 64 * 1024
    }
}

/** Gives a connected [BytePipe] for the duration of [withPipe] (CORE: bind LINK, run, unbind). */
interface BytePipeProvider {
    suspend fun <T> withPipe(block: suspend (BytePipe) -> T): T
}

/** LINK-side blocking pipe implementation the Binder stub delegates to. Return codes are [PipeCodes]. */
interface BytePipeServer {
    /** Handle > 0 or a negative [PipeCodes] error. */
    fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int

    /**
     * Same, with tailnet / manual [fallbacks] tried after the LAN steps ([PipeDialOrder]). Servers that
     * predate the Tailscale decision ignore them (default), so old LINK builds keep working LAN-only.
     */
    fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int, fallbacks: List<String>): Int =
        open(host, port, serviceName, connectTimeoutMs)

    fun send(handle: Int, bytes: ByteArray): Int

    /** (n > 0, bytes) data, (0, empty) nothing within the timeout, ([PipeCodes.EOF], null) closed, (<0, null) error. */
    fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?>

    fun close(handle: Int)

    /** NSD browse for `_vaultflow._tcp`: "instanceName<TAB>ip:port" entries (LAN IPv4 only). Default none. */
    fun discover(timeoutMs: Int): List<String> = emptyList()
}
