package com.vaultflow.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * "Pair with laptop" (§9, owner decision 2026-12-26): find the Desk (LINK NSD, or a typed LAN / Tailscale
 * address), compare the 6 digits both screens show, tap Match. The QR scan (Camera2 + ZXing core, frames
 * never stored) and the pasted code stay under "Other ways to pair". FLAG_SECURE: digits and codes are
 * pairing secrets. Every UI update runs on the main thread (camera callbacks arrive on its HandlerThread).
 */
class PairActivity : Activity(), PairViews.Actions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var scanner: Camera2QrScanner? = null
    private lateinit var views: PairViews

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        views = PairViews(this, this)
        setContentView(views.root)
        scope.launch {
            val c = (application as VaultFlowApplication).awaitComposition()
            c.sync.start()
            c.sync.state.collectLatest { s ->
                val extra = if (!c.pipes.linkInstalled()) "\nInstall VaultFlow LINK (same signing key) to sync." else ""
                views.render(s, extra) // collected on Dispatchers.Main
            }
        }
    }

    override fun findLaptops() = act { it.sync.discoverDesks() }

    override fun pairAddress(address: String) {
        if (address.isBlank()) return
        act { it.sync.pairWithAddress(address) }
    }

    override fun confirm(match: Boolean) = act { it.sync.confirmSas(match) }

    override fun pairCode(code: String) {
        if (code.isBlank()) return
        act { c ->
            val r = c.sync.pairWithCode(code)
            if (r.isSuccess) c.sync.syncNow("paired")
        }
    }

    override fun showOtherWays() {
        if (scanner != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    private fun startCamera() {
        // Camera2 calls back on its own HandlerThread: hop to the main thread before touching any view.
        val s = Camera2QrScanner(
            this,
            onDecoded = { text -> runOnUiThread { pairCode(text) } },
            onError = { e -> runOnUiThread { if (!isDestroyed) views.appendStatus(e) } },
        )
        scanner = s
        val preview = views.preview
        if (preview.isAvailable) preview.surfaceTexture?.let(s::start)
        else preview.surfaceTextureListener = Camera2QrScanner.textureListener { s.start(it) }
    }

    override fun saveLaptopAddress(text: String) = act { c ->
        val peer = c.sync.state.value.peers.firstOrNull { it.needsLaptopAddress } ?: return@act
        c.sync.setLaptopAddress(peer.node, text)
    }

    override fun syncNow() = act { it.sync.syncNow("manual") }

    override fun unpairAll() = act { it.sync.unpairAll() }

    private fun act(block: suspend (PhoneComposition) -> Unit) {
        scope.launch(Dispatchers.IO) { runCatching { block((application as VaultFlowApplication).awaitComposition()) } }
    }

    override fun onDestroy() {
        scanner?.stop()
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val REQ_CAMERA = 41
    }
}
