package com.vaultflow.link

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Dumb encrypted byte pipe (ARCHITECTURE §3, §9).
 * - Guarded by signature permission `com.vaultflow.link.permission.PIPE`.
 * - NEVER parses, stores, or logs payloads. All crypto runs strictly inside CORE.
 */
class PipeService : Service() {
    private val binder = PipeBinder()

    inner class PipeBinder : Binder() {
        fun serviceType(): String = "_vaultflow._tcp"
    }

    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        const val NSD_SERVICE_TYPE = "_vaultflow._tcp"
    }
}
