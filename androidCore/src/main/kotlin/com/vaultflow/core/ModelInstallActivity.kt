package com.vaultflow.core

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * §3.1 manual pick: opens the system Storage Access Framework picker (read-only content URI, no
 * network) and hands the picked file to [PhoneBrainControl.installFrom], which verifies SHA-256 and
 * size against the bundled `assets/brain/phone-models.json` before copying into app-private storage.
 * Not exported; launched only via `AskIntent.BrainStart` (Ask banner "Install model", or the Brain card Start on wide screens).
 */
class ModelInstallActivity : ComponentActivity() {
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) (application as VaultFlowApplication).phoneBrain.installFrom(uri)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) pick.launch(arrayOf("application/octet-stream", "*/*"))
    }
}
