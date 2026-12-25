package com.vaultflow.core

import android.content.Context
import androidx.core.content.edit

data class DirectBootEntry(
    val reminderId: String,
    val fireAtMs: Long,
    val requestCode: Int,
)

/**
 * Minimal schedule stored in **device-protected storage** so `LOCKED_BOOT_COMPLETED` can re-arm
 * OS alarms before first unlock.
 *
 * Security: stores ONLY `reminderId -> "<fireAtMs>:<requestCode>"`.
 * NEVER stores titles, bodies, or any personal content.
 */
class DirectBootAlarmStore(context: Context) {
    private val dpsContext = context.createDeviceProtectedStorageContext()
    private val prefs = dpsContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(reminderId: String, fireAtMs: Long, requestCode: Int) {
        prefs.edit { putString(reminderId, "$fireAtMs:$requestCode") }
    }

    fun remove(reminderId: String) {
        prefs.edit { remove(reminderId) }
    }

    fun loadAll(): List<DirectBootEntry> {
        val result = mutableListOf<DirectBootEntry>()
        for ((id, raw) in prefs.all) {
            val s = raw as? String ?: continue
            val parts = s.split(":")
            if (parts.size != 2) continue
            val fireAt = parts[0].toLongOrNull() ?: continue
            val reqCode = parts[1].toIntOrNull() ?: continue
            result.add(DirectBootEntry(id, fireAt, reqCode))
        }
        return result
    }

    fun clear() {
        prefs.edit { clear() }
    }

    companion object {
        private const val PREFS_NAME = "vf_direct_boot_alarms"
    }
}
