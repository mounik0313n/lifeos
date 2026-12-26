package com.vaultflow.link

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.vaultflow.shared.sync.PipeBinderStub

/**
 * Dumb encrypted byte pipe (ARCHITECTURE §3, §9, §19).
 * - Exported ONLY behind the `signature` permission `com.vaultflow.link.permission.PIPE`.
 * - Every Binder call re-checks the caller UID + signing certificate ([CallerVerifier]).
 * - Moves opaque bytes between CORE and a LAN TCP socket ([SocketPipeEngine]); NEVER parses, stores,
 *   or logs payloads. All crypto (Noise) and the sync protocol run inside CORE.
 */
class PipeService : Service() {
    private val nsd by lazy { NsdLanResolver(this) }
    private val engine by lazy { SocketPipeEngine(resolver = nsd, browser = nsd, localNetworkAllowed = { LocalNetworkAccess.granted(this) }) }
    private val verifier by lazy { CallerVerifier(AndroidPackageFacts(packageManager, packageName)) }
    private val binder by lazy { PipeBinderStub(engine) { uid -> verifier.isAllowed(uid) } }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        engine.closeAll()
        return false
    }

    override fun onDestroy() {
        engine.closeAll()
        super.onDestroy()
    }

    companion object {
        const val NSD_SERVICE_TYPE = NsdLanResolver.SERVICE_TYPE
    }
}
