package com.vaultflow.core

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import androidx.core.content.edit
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Direct-boot-safe entry point: opens the SQLCipher DB once after unlock, then reminders, then [PhoneComposition]. */
open class VaultFlowApplication : Application() {
    lateinit var runtime: VaultFlowRuntime
        private set

    val latencyBuffer = LatencyRingBuffer()
    val phoneBrain by lazy { PhoneBrainControl(this, database = { runtime.awaitReady().database }) }

    @Volatile var reminderEngine: ReminderEngine? = null
        private set

    // laptop-bugfixes: replaced once the vault opens after a failed open + Retry (readers fetch them on every call).
    @Volatile private var engineDeferred = CompletableDeferred<ReminderEngine>()
    @Volatile private var compositionDeferred = CompletableDeferred<PhoneComposition>()
    private val timings = StartTimings()

    // No coroutine failure may crash the process or vanish: class names only (VF_APP), never content.
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> StartTimings.uncaught(t) })

    /** Connectors (calendar, Health Connect, usage stats): composition root registration. */
    val connectorHub: ConnectorHub by lazy { ConnectorHub(this, appScope) }

    @Volatile private var unlockedInitDone = false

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
            openDatabase = { timings.openDb(dbFactory) { dbFactory.createDriver(DB_NAME, timings.key { openKey() }.passphrase) } },
            appLabel = "CORE", engineLog = { android.util.Log.i("VF_APP", it) }, // VF_APP ENGINE id=<service> state=..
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
            brain = phoneBrain.wiring(), // §3.1 model installer; Ask shows "not installed" (no phone LLM runtime yet)
        )
        runtime.start()
        WidgetRefresher.start(this, appScope) // home-screen widgets follow the projection
        connectorHub.start() // Connectors: waits for the DB, then observer + WorkManager + first pull

        appScope.launch {
            // A failed DB open / migration fails every waiter fast with the reason (the UI shows the Repair card).
            val ready = try { runtime.awaitReady() } catch (t: Throwable) {
                timings.failed("db", t)
                engineDeferred.completeExceptionally(t)
                compositionDeferred.completeExceptionally(t)
                // laptop-bugfixes: "Couldn't open your data · Retry" re-opens the vault; wire everything once it opens.
                val opened = runtime.awaitOpened()
                engineDeferred = CompletableDeferred()
                compositionDeferred = CompletableDeferred()
                opened
            }
            try {
                val engine = ReminderEngine(
                    database = ready.database,
                    eventStore = ready.eventStore,
                    scheduler = AndroidAlarmScheduler(this@VaultFlowApplication),
                    deviceAffinity = "phone",
                    clockNowMs = { System.currentTimeMillis() },
                    onMissedReminder = { reminderId, scheduledAtMs ->
                        ReminderReceiver.postMissedNotification(this@VaultFlowApplication, ready.database, reminderId, scheduledAtMs)
                    },
                )
                reminderEngine = engine
                engineDeferred.complete(engine)
                timings.rearm { reconcileAndRearm() }
                // Robustness audit 2026-12-26: one try per step (PhoneComposition.start isolates each engine inside).
                val composition = runCatching { PhoneComposition(this@VaultFlowApplication, runtime, nodeId, engine, appScope, safeMode) }
                    .onFailure { timings.stepFailed("composition", it); compositionDeferred.completeExceptionally(it) }.getOrNull()
                composition?.let { c -> runCatching { c.start() }.onFailure { timings.stepFailed("composition_start", it) }; compositionDeferred.complete(c) }
                runCatching { phoneBrain.refresh() }.onFailure { timings.stepFailed("brain", it) }
                PhoneStartGuard(this@VaultFlowApplication).markCleanStart() // DB + reminders are OK: never stuck in safe mode
                timings.done()
            } catch (t: Throwable) {
                timings.failed("start", t)
                engineDeferred.completeExceptionally(t) // no-op when the engine already completed
                compositionDeferred.completeExceptionally(t)
            }
        }
        return true
    }

    suspend fun reconcileAndRearm() = DirectBootRearm.run(this, runtime.awaitReady(), engineDeferred.await())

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
