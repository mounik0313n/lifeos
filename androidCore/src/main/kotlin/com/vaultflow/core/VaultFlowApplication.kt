package com.vaultflow.core

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import androidx.core.content.edit
import com.vaultflow.shared.engines.DirectBootReconciler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Direct-boot-safe application entry point.
 * - While locked (before first unlock), credential-encrypted DB/SharedPreferences are NOT touched.
 * - Once unlocked, opens the single SQLCipher DB ONCE off the main thread on `Dispatchers.IO`,
 *   persists a stable per-install `node_id`, wires `onReminderScheduled` & `onMissedReminder`,
 *   and completes [reminderEngineDeferred] so receivers awaiting it never race the ~400 ms open.
 */
open class VaultFlowApplication : Application() {
    lateinit var runtime: VaultFlowRuntime
        private set

    val latencyBuffer = LatencyRingBuffer()

    @Volatile
    var reminderEngine: ReminderEngine? = null
        private set

    private val engineDeferred = CompletableDeferred<ReminderEngine>()
    private val compositionDeferred = CompletableDeferred<PhoneComposition>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Connectors (calendar, Health Connect, usage stats): composition root registration. */
    val connectorHub: ConnectorHub by lazy { ConnectorHub(this, appScope) }

    @Volatile
    private var unlockedInitDone = false

    override fun onCreate() {
        super.onCreate()
        ensureUnlockedInit()
    }

    @Synchronized
    fun ensureUnlockedInit(): Boolean {
        if (unlockedInitDone) return true
        val um = getSystemService(Context.USER_SERVICE) as UserManager
        if (!um.isUserUnlocked) return false
        unlockedInitDone = true

        val safeMode = PhoneStartGuard(this).beginStart() // H2: 2 unfinished starts in a row → safe mode
        val nodeId = loadOrCreateNodeId()
        val dbFactory = AndroidDbFactory(this)
        runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { VaultFlowDatabase(dbFactory.createDriver(DB_NAME, openKey().passphrase)) },
            appLabel = "CORE",
            deviceAffinity = "phone",
            onReminderScheduled = { reminderId, fireAtMs ->
                appScope.launch {
                    awaitReminderEngine().armSingle(reminderId, fireAtMs, alarmClock = true)
                }
            },
            onReminderCancelled = { reminderId -> appScope.launch { awaitReminderEngine().disarm(reminderId) } },
            // Audit #4: re-arm / disarm after undo, approval, task done, editor and sync (idempotent request codes).
            onRemindersChanged = { engineDeferred.await().reconcile(System.currentTimeMillis()) },
            monotonicMs = { SystemClock.elapsedRealtime() }, // H2 / audit #9 clock-jump guard (counts deep sleep)
        )
        runtime.start()
        WidgetRefresher.start(this, appScope) // home-screen widgets follow the projection
        connectorHub.start() // Connectors: waits for the DB, then observer + WorkManager + first pull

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
            engineDeferred.complete(engine)
            reconcileAndRearm()
            val composition = PhoneComposition(this@VaultFlowApplication, runtime, nodeId, engine, appScope, safeMode)
            runCatching { composition.start() }
            compositionDeferred.complete(composition)
        }
        return true
    }

    suspend fun reconcileAndRearm() {
        val ready = runtime.awaitReady()
        val engine = engineDeferred.await()
        val dps = DirectBootAlarmStore(this)
        val fires = dps.loadPendingFires()
        val actions = dps.loadPendingActions()
        if (fires.isNotEmpty() || actions.isNotEmpty()) {
            DirectBootReconciler.reconcile(
                engine = engine,
                lastFiredLookup = { id ->
                    ready.database.vaultFlowQueries.selectReminderById(id).executeAsOneOrNull()?.last_fired
                },
                fires = fires,
                actions = actions,
            )
            dps.clearPendingFires()
            dps.clearPendingActions()
        }
        engine.rearmAll(System.currentTimeMillis())
    }

    suspend fun awaitReminderEngine(): ReminderEngine {
        ensureUnlockedInit()
        return engineDeferred.await()
    }

    /** Sync / connectors / rules / Guardian (built after the runtime and reminders are ready). */
    suspend fun awaitComposition(): PhoneComposition {
        ensureUnlockedInit()
        return compositionDeferred.await()
    }

    private val dbKey = PhoneDbKey(this)

    private fun openKey() = dbKey.open(DB_NAME)

    fun keyStatusLine(): String = dbKey.statusLine()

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
        private const val DB_NAME = "vaultflow.db"
    }
}
