package com.vaultflow.core

import android.content.Context
import androidx.core.content.edit
import com.vaultflow.shared.engines.PendingDirectBootAction
import com.vaultflow.shared.engines.PendingDirectBootFire

data class DirectBootEntry(
    val reminderId: String,
    val fireAtMs: Long,
    val requestCode: Int,
)

/**
 * Minimal schedule + pending fire/action queue stored in **device-protected storage** so
 * `LOCKED_BOOT_COMPLETED`, `ReminderReceiver`, and `ReminderActionReceiver` can work before
 * first unlock.
 *
 * Security: stores ONLY reminder IDs, timestamps, request codes, and action tokens.
 * NEVER stores titles, bodies, or any personal content.
 */
class DirectBootAlarmStore(context: Context) {
    private val dpsContext = context.createDeviceProtectedStorageContext()
    private val alarmsPrefs = dpsContext.getSharedPreferences(ALARMS_PREFS, Context.MODE_PRIVATE)
    private val firesPrefs = dpsContext.getSharedPreferences(FIRES_PREFS, Context.MODE_PRIVATE)
    private val actionsPrefs = dpsContext.getSharedPreferences(ACTIONS_PREFS, Context.MODE_PRIVATE)

    fun save(reminderId: String, fireAtMs: Long, requestCode: Int) {
        alarmsPrefs.edit { putString(reminderId, "$fireAtMs:$requestCode") }
    }

    fun remove(reminderId: String) {
        alarmsPrefs.edit { remove(reminderId) }
    }

    fun findById(reminderId: String): DirectBootEntry? {
        val raw = alarmsPrefs.getString(reminderId, null) ?: return null
        val parts = raw.split(":")
        if (parts.size != 2) return null
        val fireAt = parts[0].toLongOrNull() ?: return null
        val reqCode = parts[1].toIntOrNull() ?: return null
        return DirectBootEntry(reminderId, fireAt, reqCode)
    }

    fun loadAll(): List<DirectBootEntry> {
        val result = mutableListOf<DirectBootEntry>()
        for ((id, raw) in alarmsPrefs.all) {
            val s = raw as? String ?: continue
            val parts = s.split(":")
            if (parts.size != 2) continue
            val fireAt = parts[0].toLongOrNull() ?: continue
            val reqCode = parts[1].toIntOrNull() ?: continue
            result.add(DirectBootEntry(id, fireAt, reqCode))
        }
        return result
    }

    fun recordFire(reminderId: String, firedAtMs: Long) {
        firesPrefs.edit { putLong(reminderId, firedAtMs) }
        remove(reminderId)
    }

    fun loadPendingFires(): List<PendingDirectBootFire> {
        val result = mutableListOf<PendingDirectBootFire>()
        for ((id, raw) in firesPrefs.all) {
            val ts = (raw as? Long) ?: continue
            result.add(PendingDirectBootFire(id, ts))
        }
        return result
    }

    fun clearPendingFires() {
        firesPrefs.edit { clear() }
    }

    fun recordAction(reminderId: String, action: String, atMs: Long) {
        val key = "${atMs}_${reminderId}_$action"
        actionsPrefs.edit { putString(key, "$reminderId:$action:$atMs") }
    }

    fun loadPendingActions(): List<PendingDirectBootAction> {
        val result = mutableListOf<PendingDirectBootAction>()
        for ((_, raw) in actionsPrefs.all.entries.sortedBy { it.key }) {
            val s = raw as? String ?: continue
            val parts = s.split(":")
            if (parts.size != 3) continue
            val atMs = parts[2].toLongOrNull() ?: continue
            result.add(PendingDirectBootAction(parts[0], parts[1], atMs))
        }
        return result
    }

    fun clearPendingActions() {
        actionsPrefs.edit { clear() }
    }

    fun clear() {
        alarmsPrefs.edit { clear() }
        firesPrefs.edit { clear() }
        actionsPrefs.edit { clear() }
    }

    companion object {
        private const val ALARMS_PREFS = "vf_direct_boot_alarms"
        private const val FIRES_PREFS = "vf_direct_boot_fires"
        private const val ACTIONS_PREFS = "vf_direct_boot_actions"
    }
}
