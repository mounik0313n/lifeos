package com.vaultflow.shared.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * H1: opening an item's detail (the inline editor) goes through this gate. The default lets everything
 * open (Android until its device-credential lock lands; tests). Desk provides one backed by `AppLock`, which
 * asks for a fresh Windows credential for `health` / `money` items when the last one is older than 5 min.
 * [onGranted] runs on the UI thread only when access is granted.
 */
fun interface SensitiveOpenGate {
    fun requestOpen(sensitivity: String, onGranted: () -> Unit)

    companion object {
        val AllowAll: SensitiveOpenGate = SensitiveOpenGate { _, onGranted -> onGranted() }
    }
}

val LocalSensitiveOpenGate = staticCompositionLocalOf { SensitiveOpenGate.AllowAll }
