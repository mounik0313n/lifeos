package com.vaultflow.core

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Opens the single encrypted SQLCipher DB ONCE off the main thread on `Dispatchers.IO`,
 * persists a stable per-install `node_id`, arms capture-created reminders immediately,
 * and handles missed reminders on boot/app start/time change.
 */
open class VaultFlowApplication : Application() {
    lateinit var runtime: VaultFlowRuntime
        private set

    val latencyBuffer = LatencyRingBuffer()

    @Volatile
    var reminderEngine: ReminderEngine? = null
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val nodeId = loadOrCreateNodeId()
        val dbFactory = AndroidDbFactory(this)
        runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { VaultFlowDatabase(dbFactory.createDriver("vaultflow.db")) },
            appLabel = "CORE",
            deviceAffinity = "phone",
            onReminderScheduled = { reminderId, fireAtMs ->
                reminderEngine?.armSingle(reminderId, fireAtMs, alarmClock = true)
            },
        )
        runtime.start()

        appScope.launch {
            val ready = runtime.awaitReady()
            val engine = ReminderEngine(
                database = ready.database,
                eventStore = ready.eventStore,
                scheduler = AndroidAlarmScheduler(this@VaultFlowApplication),
                deviceAffinity = "phone",
                clockNowMs = { System.currentTimeMillis() },
                onMissedReminder = { reminderId, scheduledAtMs ->
                    ReminderReceiver.postMissedNotification(this@VaultFlowApplication, reminderId, scheduledAtMs)
                },
            )
            reminderEngine = engine
            engine.rearmAll()
        }
    }

    private fun loadOrCreateNodeId(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_NODE_ID, null)?.trim().orEmpty()
        if (NodeId.isValid(existing)) return existing
        val created = NodeId.generate()
        prefs.edit { putString(KEY_NODE_ID, created) }
        return created
    }

    companion object {
        private const val PREFS_NAME = "vaultflow_device_local"
        private const val KEY_NODE_ID = "node_id"
    }
}
