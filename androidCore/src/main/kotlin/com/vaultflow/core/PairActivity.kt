package com.vaultflow.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.TextureView
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * "Pair with Desk" (§9): scan the Desk Sync-tab QR (Camera2 + ZXing core, frames never stored) or paste
 * its text code, then "Sync now". Reached from the CORE launcher icon's long-press shortcut. Plain views
 * on purpose (no UI-module dependency). FLAG_SECURE: the pairing code is a one-time secret.
 */
class PairActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var scanner: Camera2QrScanner? = null
    private lateinit var status: TextView
    private lateinit var code: EditText
    private lateinit var preview: TextureView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { setText(R.string.sync_starting) }
        code = EditText(this).apply { setHint(R.string.pair_paste_hint); minLines = 2 }
        preview = TextureView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@PairActivity).apply { setText(R.string.pair_label); textSize = 22f })
            addView(status)
            addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (280 * resources.displayMetrics.density).toInt()))
            addView(code)
            addView(button("Pair") { pair(code.text.toString()) })
            addView(button("Sync now") { syncNow() })
            addView(button("Unpair all") { act { it.sync.unpairAll() } })
        }
        setContentView(root)
        scope.launch {
            val c = (application as VaultFlowApplication).awaitComposition()
            c.sync.start()
            c.sync.state.collectLatest { s ->
                status.text = buildString {
                    append(if (s.peers.isEmpty()) "Not paired" else "Paired: " + s.peers.joinToString { it.node })
                    s.lastSession?.let { append("\nLast sync: ${if (it.ok) "ok" else "failed"} · sent ${it.sent} · received ${it.received}") }
                    s.message?.let { append("\n$it") }
                    if (!c.pipes.linkInstalled()) append("\nInstall VaultFlow LINK (same signing key) to sync.")
                }
            }
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    private fun startCamera() {
        val s = Camera2QrScanner(this, onDecoded = { text -> pair(text) }, onError = { e -> status.append("\n$e") })
        scanner = s
        if (preview.isAvailable) preview.surfaceTexture?.let(s::start)
        else preview.surfaceTextureListener = Camera2QrScanner.textureListener { s.start(it) }
    }

    private fun pair(text: String) {
        if (text.isBlank()) return
        code.setText("")
        act { c ->
            val r = c.sync.pairWithCode(text)
            if (r.isSuccess) c.sync.syncNow("paired")
        }
    }

    private fun syncNow() = act { it.sync.syncNow("manual") }

    private fun act(block: suspend (PhoneComposition) -> Unit) {
        scope.launch(Dispatchers.IO) { runCatching { block((application as VaultFlowApplication).awaitComposition()) } }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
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
