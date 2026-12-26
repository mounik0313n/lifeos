package com.vaultflow.link

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * LINK's only screen (bug B1, 2026-12-26). LINK carries encrypted sync bytes for Saathi; on Android 17+ it
 * asks for "local network" on first open, with a plain-language reason. When Saathi opens this screen
 * (startActivityForResult from its pair screen) it returns RESULT_OK / RESULT_CANCELED and closes, so
 * Saathi can retry pairing once. No data is read from or returned in the intent.
 */
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var settingsButton: Button

    private val localNetworkLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Denied with no "ask again" = the system will not show the dialog: point to Settings instead.
        val blocked = !granted && !shouldShowRequestPermissionRationale(LocalNetworkAccess.PERMISSION)
        if (callingActivity != null && (granted || !blocked)) finishWith(granted) else render(blockedForever = blocked)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { textSize = 16f }
        settingsButton = Button(this).apply {
            setText(R.string.link_open_settings)
            setOnClickListener { openAppSettings() }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(status)
                addView(settingsButton)
            },
        )
        if (LocalNetworkAccess.granted(this)) {
            if (callingActivity != null) finishWith(true) else render(blockedForever = false)
            return
        }
        render(blockedForever = false)
        if (savedInstanceState == null) localNetworkLauncher.launch(LocalNetworkAccess.PERMISSION)
    }

    override fun onResume() {
        super.onResume()
        // Back from Settings with the permission on: report success to Saathi.
        if (::status.isInitialized && LocalNetworkAccess.granted(this)) {
            if (callingActivity != null) finishWith(true) else render(blockedForever = false)
        }
    }

    private fun render(blockedForever: Boolean) {
        val granted = LocalNetworkAccess.granted(this)
        status.setText(
            when {
                granted -> R.string.link_ready
                blockedForever -> R.string.link_local_network_blocked
                else -> R.string.link_local_network_rationale
            },
        )
        settingsButton.visibility = if (!granted && blockedForever) View.VISIBLE else View.GONE
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }
    }

    private fun finishWith(granted: Boolean) {
        setResult(if (granted) Activity.RESULT_OK else Activity.RESULT_CANCELED)
        finish()
    }
}
