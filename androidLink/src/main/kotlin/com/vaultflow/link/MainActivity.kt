package com.vaultflow.link

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.vaultflow.shared.ui.NowScreen

class MainActivity : ComponentActivity() {
    private val localNetworkLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* PipeService just fails to connect if denied */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestLocalNetworkIfNeeded()
        setContent {
            NowScreen(appLabel = "LINK")
        }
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
    }
}
