package com.vaultflow.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import com.vaultflow.shared.sync.BytePipe
import com.vaultflow.shared.sync.BytePipeProvider
import com.vaultflow.shared.sync.PipeBinderContract
import com.vaultflow.shared.sync.PipeBinderProxy
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * CORE half of `SyncBridgeClient` (ARCHITECTURE §3): binds LINK's `PipeService` (explicit component,
 * `signature` permission) for one sync/pairing exchange and unbinds afterwards. Before binding it
 * checks LINK is signed with CORE's key. CORE holds no INTERNET permission: LINK owns the socket,
 * CORE owns all crypto.
 */
class LinkPipeConnection(private val context: Context, private val bindTimeoutMs: Long = 5_000L) : BytePipeProvider {

    private fun linkSignature(): Int =
        context.packageManager.checkSignatures(context.packageName, PipeBinderContract.LINK_PACKAGE)

    fun linkInstalled(): Boolean = linkSignature() != PackageManager.SIGNATURE_UNKNOWN_PACKAGE

    /**
     * Android 17+ (bug B1): LINK holds the runtime `ACCESS_LOCAL_NETWORK` permission? Read-only package
     * check (LINK is in CORE's `<queries>`); true below API 37 where the permission does not exist.
     */
    fun linkLocalNetworkGranted(): Boolean = Build.VERSION.SDK_INT < LOCAL_NETWORK_API ||
        context.packageManager.checkPermission(LOCAL_NETWORK_PERMISSION, PipeBinderContract.LINK_PACKAGE) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val LOCAL_NETWORK_API = 37
        private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val LINK_MAIN_ACTIVITY = "com.vaultflow.link.MainActivity"

        /** Explicit intent to our own LINK app's screen, which asks for the permission and returns. No data. */
        fun allowLocalNetworkIntent(): Intent = Intent().setComponent(ComponentName(PipeBinderContract.LINK_PACKAGE, LINK_MAIN_ACTIVITY))
    }

    override suspend fun <T> withPipe(block: suspend (BytePipe) -> T): T {
        when (linkSignature()) {
            PackageManager.SIGNATURE_MATCH -> Unit
            PackageManager.SIGNATURE_UNKNOWN_PACKAGE -> throw PipeException(PipeCodes.UNAVAILABLE, "Saathi Link is not installed")
            else -> throw PipeException(PipeCodes.UNTRUSTED_LINK, "LINK is not signed with CORE's key")
        }
        val connected = CompletableDeferred<IBinder>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) connected.complete(service)
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
            override fun onNullBinding(name: ComponentName?) {
                connected.completeExceptionally(PipeException(PipeCodes.UNAVAILABLE, "LINK returned no pipe"))
            }
        }
        val intent = Intent().setComponent(ComponentName(PipeBinderContract.LINK_PACKAGE, PipeBinderContract.PIPE_SERVICE_CLASS))
        val bound = try {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            throw PipeException(PipeCodes.DENIED, "bind refused: ${e::class.simpleName}")
        }
        if (!bound) {
            runCatching { context.unbindService(conn) }
            throw PipeException(PipeCodes.UNAVAILABLE, "could not bind LINK PipeService")
        }
        try {
            val binder = try {
                withTimeout(bindTimeoutMs) { connected.await() }
            } catch (_: TimeoutCancellationException) {
                throw PipeException(PipeCodes.UNAVAILABLE, "LINK PipeService bind timeout")
            }
            return block(PipeBinderProxy(binder))
        } finally {
            runCatching { context.unbindService(conn) }
        }
    }
}
