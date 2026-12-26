package com.vaultflow.shared.sync

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * CORE <-> LINK byte-pipe Binder contract (ARCHITECTURE §3 "AIDL (signature permission)").
 * Hand-written Binder transactions instead of AIDL code generation (AGENTS: no codegen beyond
 * SQLDelight/serialization). The parcel layout is defined ONLY here and used by both apps.
 *
 * TX_OPEN layout: host, port, serviceName, timeoutMs, then (owner decision 2026-12-26, OPTIONAL trailing
 * field) a string list of tailnet / manual fallbacks ("host:port"). Backward compatible both ways: an old
 * LINK ignores the trailing list; a new LINK reads it only when the parcel still has data.
 */
object PipeBinderContract {
    const val DESCRIPTOR = "com.vaultflow.link.IBytePipe.v1"
    const val TX_OPEN = IBinder.FIRST_CALL_TRANSACTION
    const val TX_SEND = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TX_RECEIVE = IBinder.FIRST_CALL_TRANSACTION + 2
    const val TX_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 3

    /** NSD browse for Desks (6-digit pairing, 2026-12-26). Old LINK builds refuse it: CORE shows an address field. */
    const val TX_DISCOVER = IBinder.FIRST_CALL_TRANSACTION + 4
    const val MAX_DISCOVERED = 8
    const val MAX_DISCOVER_MS = 8_000

    const val CORE_PACKAGE = "com.vaultflow.core"
    const val LINK_PACKAGE = "com.vaultflow.link"
    const val PIPE_SERVICE_CLASS = "com.vaultflow.link.PipeService"
    const val PIPE_PERMISSION = "com.vaultflow.link.permission.PIPE"

    /** TX_OPEN fallbacks: tailnet hint + manual address (a few spare); "[v6]:port" fits easily. */
    const val MAX_FALLBACKS = 4
    const val MAX_FALLBACK_LEN = 64
}

/**
 * LINK-side Binder stub. [authorize] runs on EVERY transaction with the caller's UID (signature +
 * package check, §19); denied calls get [PipeCodes.DENIED] and never reach [server].
 */
class PipeBinderStub(
    private val server: BytePipeServer,
    private val authorize: (callingUid: Int) -> Boolean,
) : Binder() {
    init {
        attachInterface(null, PipeBinderContract.DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(PipeBinderContract.DESCRIPTOR)
            return true
        }
        if (code !in PipeBinderContract.TX_OPEN..PipeBinderContract.TX_DISCOVER) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(PipeBinderContract.DESCRIPTOR)
        val out = reply ?: return true
        if (!authorize(Binder.getCallingUid())) {
            out.writeInt(PipeCodes.DENIED)
            return true
        }
        when (code) {
            PipeBinderContract.TX_OPEN -> {
                val host = data.readString().orEmpty()
                val port = data.readInt()
                val service = data.readString().orEmpty()
                val timeout = data.readInt()
                val fallbacks = if (data.dataAvail() > 0) {
                    data.createStringArrayList().orEmpty().filterNotNull()
                        .filter { it.length <= PipeBinderContract.MAX_FALLBACK_LEN }.take(PipeBinderContract.MAX_FALLBACKS)
                } else {
                    emptyList()
                }
                out.writeInt(server.open(host, port, service, timeout, fallbacks))
            }
            PipeBinderContract.TX_SEND -> {
                val handle = data.readInt()
                val bytes = data.createByteArray() ?: ByteArray(0)
                out.writeInt(if (bytes.size > BytePipe.MAX_CHUNK) PipeCodes.BAD_ARGS else server.send(handle, bytes))
            }
            PipeBinderContract.TX_RECEIVE -> {
                val handle = data.readInt()
                val max = data.readInt().coerceIn(1, BytePipe.MAX_CHUNK)
                val timeout = data.readInt()
                val (n, bytes) = server.receive(handle, max, timeout)
                out.writeInt(n)
                out.writeByteArray(bytes)
            }
            PipeBinderContract.TX_CLOSE -> {
                server.close(data.readInt())
                out.writeInt(PipeCodes.OK)
            }
            PipeBinderContract.TX_DISCOVER -> {
                val timeout = data.readInt().coerceIn(500, PipeBinderContract.MAX_DISCOVER_MS)
                out.writeInt(PipeCodes.OK)
                out.writeStringList(server.discover(timeout).filter { it.length <= 128 }.take(PipeBinderContract.MAX_DISCOVERED))
            }
        }
        return true
    }
}

/** CORE-side proxy: blocking Binder calls run on [Dispatchers.IO]. */
class PipeBinderProxy(private val remote: IBinder) : BytePipe {
    override suspend fun open(target: PipeTarget, connectTimeoutMs: Int): Int {
        val code = call(PipeBinderContract.TX_OPEN, { p ->
            p.writeString(target.host)
            p.writeInt(target.port)
            p.writeString(target.serviceName)
            p.writeInt(connectTimeoutMs)
            p.writeStringList(target.fallbacks.take(PipeBinderContract.MAX_FALLBACKS))
        }) { it.readInt() }
        if (code <= 0) throw PipeException(code, "open failed: ${PipeCodes.name(code)}")
        return code
    }

    override suspend fun send(handle: Int, bytes: ByteArray) {
        require(bytes.size <= BytePipe.MAX_CHUNK) { "chunk too large" }
        val code = call(PipeBinderContract.TX_SEND, { p ->
            p.writeInt(handle)
            p.writeByteArray(bytes)
        }) { it.readInt() }
        if (code != PipeCodes.OK) throw PipeException(code, "send failed: ${PipeCodes.name(code)}")
    }

    override suspend fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): ByteArray? {
        val (n, bytes) = call(PipeBinderContract.TX_RECEIVE, { p ->
            p.writeInt(handle)
            p.writeInt(maxBytes)
            p.writeInt(timeoutMs)
        }) { r ->
            val n = r.readInt()
            n to if (n == PipeCodes.DENIED) null else r.createByteArray()
        }
        return when {
            n > 0 -> bytes ?: ByteArray(0)
            n == 0 -> ByteArray(0)
            n == PipeCodes.EOF -> null
            else -> throw PipeException(n, "receive failed: ${PipeCodes.name(n)}")
        }
    }

    override suspend fun close(handle: Int) {
        runCatching { call(PipeBinderContract.TX_CLOSE, { p -> p.writeInt(handle) }) { it.readInt() } }
    }

    override suspend fun discover(timeoutMs: Int): List<String> = call(PipeBinderContract.TX_DISCOVER, { p -> p.writeInt(timeoutMs) }) { r ->
        if (r.readInt() != PipeCodes.OK) emptyList() else r.createStringArrayList().orEmpty().filterNotNull()
    }

    private suspend fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T = withContext(Dispatchers.IO) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PipeBinderContract.DESCRIPTOR)
            write(data)
            val ok = try {
                remote.transact(code, data, reply, 0)
            } catch (e: RemoteException) {
                throw PipeException(PipeCodes.UNAVAILABLE, "LINK pipe died: ${e::class.simpleName}")
            }
            if (!ok) throw PipeException(PipeCodes.UNAVAILABLE, "LINK pipe refused transaction")
            read(reply)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
