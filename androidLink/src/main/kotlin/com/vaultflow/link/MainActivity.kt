package com.vaultflow.link

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.TextView
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val localNetworkLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* PipeService just fails to connect if denied */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestLocalNetworkIfNeeded()
        // LINK has no screens of its own: it is the encrypted byte pipe for CORE (status line only).
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(TextView(this).apply { text = STATUS_TEXT; setPadding(pad, pad, pad, pad) })
    }

    /** Android 17+ (API 37) gates LAN sockets behind a runtime permission; ask once from the LINK launcher. */
    private fun requestLocalNetworkIfNeeded() {
        if (Build.VERSION.SDK_INT < LOCAL_NETWORK_API) return
        if (ContextCompat.checkSelfPermission(this, PERMISSION_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) return
        localNetworkLauncher.launch(PERMISSION_LOCAL_NETWORK)
    }

    companion object {
        private const val LOCAL_NETWORK_API = 37
        private const val PERMISSION_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val STATUS_TEXT = "VaultFlow Link is ready. It only carries encrypted sync bytes for VaultFlow; open VaultFlow to use the app."
    }
}
