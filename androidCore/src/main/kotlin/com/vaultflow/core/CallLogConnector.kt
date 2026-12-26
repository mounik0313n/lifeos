package com.vaultflow.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.vaultflow.shared.connectors.CallLogMapper
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.Signal
import java.security.SecureRandom

/**
 * §10 call-log connector (owner decision 2026-12-26: metadata only, READ_CALL_LOG). Reads type, date and duration;
 * the number is hashed in memory with a device-local random salt ([CallLogMapper.contactKey]) and never stored,
 * logged or synced. CACHED_NAME and every other column are never read. Signals carry `CALLLOG` provenance.
 */
class CallLogConnector(private val context: Context) : Connector {
    override val id = ConnectorIds.CALL_LOG
    override val permissions = listOf(Manifest.permission.READ_CALL_LOG)
    override val purpose = "How many calls and how long, per day (numbers are hashed, never stored)"
    override val retentionMs = CallLogMapper.RETENTION_MS

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    override suspend fun status(): ConnectorStatus =
        if (hasPermission()) ConnectorStatus(ConnectorState.READY) else ConnectorStatus(ConnectorState.NEEDS_PERMISSION, "call log")

    override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> {
        if (!hasPermission()) return emptyList()
        val salt = salt()
        val projection = arrayOf(CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.NUMBER)
        val out = mutableListOf<Signal>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI, projection, CallLog.Calls.DATE + " > ? AND " + CallLog.Calls.DATE + " <= ?",
            arrayOf(sinceMs.toString(), nowMs.toString()), CallLog.Calls.DATE + " ASC",
        )?.use { c ->
            while (c.moveToNext() && out.size < MAX_CALLS) {
                val direction = direction(c.getInt(0)) ?: continue
                out += CallLogMapper.signal(direction, c.getLong(1), c.getLong(2), c.getString(3), salt)
            }
        }
        return out
    }

    private fun direction(type: Int): String? = when (type) {
        CallLog.Calls.INCOMING_TYPE -> CallLogMapper.INCOMING
        CallLog.Calls.OUTGOING_TYPE -> CallLogMapper.OUTGOING
        CallLog.Calls.MISSED_TYPE -> CallLogMapper.MISSED
        CallLog.Calls.REJECTED_TYPE, CallLog.Calls.BLOCKED_TYPE -> CallLogMapper.REJECTED
        else -> null // voicemail and others: not a call
    }

    /** Device-local random salt (never synced); a reinstall gets a new one, which only resets contact keys. */
    private fun salt(): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_SALT, null)?.let { return it }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit(commit = true) { putString(KEY_SALT, hex) }
        return hex
    }

    private companion object {
        const val MAX_CALLS = 2_000
        const val PREFS = "vaultflow_calllog"
        const val KEY_SALT = "contact_salt"
    }
}
