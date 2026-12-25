package com.vaultflow.desk.security

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.security.AppLock
import com.vaultflow.shared.security.CredentialResult
import com.vaultflow.shared.security.DeviceCredentialPrompt
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DbKeyMigration
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SqlCipherKeys
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --profile <temp dir> --phase security` (H1). Never runs on the real profile.
 * 1. seed a dev-passphrase DB with synthetic events · 2. time dev-passphrase opens · 3. real H1 start path
 * ([DeskSecurity.databaseKey]: real DPAPI + in-place rekey) · 4. reopen with the raw key, counts / hash heads equal,
 * dev passphrase refused · 5. time raw-key opens · 6. second start = already migrated · 7. lock state machine with a
 * fake credential prompt and a fake clock. The real Windows Security dialog is OWNER-PENDING (manual check).
 */
internal object SecuritySelfTest {
    fun run(profileDir: File, realProfile: File): Int {
        if (profileDir.canonicalFile == realProfile.canonicalFile) {
            println("DESK_SELFTEST_SECURITY=FAIL refusing to run on the real profile; pass --profile <temp dir>")
            return 1
        }
        if (!WindowsDpapi.available) {
            println("DESK_SELFTEST_SECURITY=SKIP DPAPI is Windows-only")
            return 0
        }
        val dbFile = File(profileDir, DeskSecurity.DB_NAME)
        if (dbFile.exists() || File(profileDir, "keys").exists()) {
            println("DESK_SELFTEST_SECURITY=FAIL profile is not empty; use a fresh temp dir")
            return 1
        }
        val checks = linkedMapOf<String, Boolean>()

        // 1. seed with the Slice 2 dev passphrase
        val captures = 40
        val seed = DesktopDbFactory(profileDir).createDriver(DeskSecurity.DB_NAME)
        try {
            runBlocking {
                val store = EventStore(VaultFlowDatabase(seed), node = "n_h1selftest", clockNowMs = { System.currentTimeMillis() }, ioDispatcher = Dispatchers.IO)
                val h = CaptureHandler(store, clockNowMs = { System.currentTimeMillis() })
                repeat(captures) { h.capture("h1 selftest synthetic $it tomorrow", source = "desk_selftest", caps = listOf(CapSource.USER)) }
            }
        } finally {
            seed.close()
        }
        val before = DbKeyMigration.fingerprint(dbFile, DbKey.DEV)

        // 2. dev passphrase open time (KDF on every connection)
        val devMs = medianOpenMs(dbFile, DbKey.DEV)

        // 3. the real start path
        val security = DeskSecurity(profileDir, noLockFlag = false, prompt = DeviceCredentialPrompt { CredentialResult.Rejected })
        val key = security.databaseKey()
        val st = security.status.value
        checks["migrated"] = key is DbKey.Raw && st.migration.startsWith("migrated")
        checks["key_file_dpapi"] = File(profileDir, "keys/${DpapiKeyProvider.KEY_FILE}").isFile
        checks["backup_deleted"] = !File(profileDir, DeskSecurity.DB_NAME + DbKeyMigration.BACKUP_SUFFIX).exists()

        // 4. reopen + compare
        val after = DbKeyMigration.fingerprint(dbFile, key)
        checks["counts_equal"] = after == before
        checks["dev_refused"] = runCatching { DbKeyMigration.fingerprint(dbFile, DbKey.DEV) }.isFailure
        val driver = DesktopDbFactory(profileDir).createDriver(DeskSecurity.DB_NAME, key)
        val items = try {
            VaultFlowDatabase(driver).vaultFlowQueries.selectActiveItems().executeAsList().size
        } finally {
            driver.close()
        }
        checks["items_readable"] = items == captures

        // 5. raw key open time
        val rawMs = medianOpenMs(dbFile, key)
        checks["raw_faster"] = rawMs * 5 < devMs

        // 6. second start
        val second = DeskSecurity(profileDir, noLockFlag = false, prompt = DeviceCredentialPrompt { CredentialResult.Rejected })
        second.databaseKey()
        checks["second_start_idempotent"] = second.status.value.migration.startsWith("already migrated")

        // 7. lock state machine (fake prompt + fake clock)
        checks["lock_state_machine"] = runBlocking { lockStateMachine() }

        println(
            "DESK_SELFTEST_SECURITY_DETAIL events=${before.events} rows=${before.totalRows} items=$items " +
                "migration_ms=${st.migrationMs} open_dev_median_ms=${"%.1f".format(devMs)} open_raw_median_ms=${"%.1f".format(rawMs)} " +
                "key_mode=\"${key.mode}\" protection=\"${st.keyProtection}\"",
        )
        checks.forEach { (k, v) -> println("DESK_SELFTEST_SECURITY_$k=${if (v) "PASS" else "FAIL"}") }
        val ok = checks.values.all { it }
        println("DESK_SELFTEST_SECURITY=${if (ok) "PASS" else "FAIL"} (real CredUI dialog: OWNER-PENDING manual check)")
        return if (ok) 0 else 1
    }

    private fun medianOpenMs(file: File, key: DbKey): Double {
        val samples = (1..7).map {
            val t0 = System.nanoTime()
            SqlCipherKeys.connect(file, key).use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM events").next() } }
            (System.nanoTime() - t0) / 1e6
        }
        return samples.sorted()[3]
    }

    private suspend fun lockStateMachine(): Boolean {
        var now = 0L
        var answer: CredentialResult = CredentialResult.Rejected
        var prompts = 0
        val lock = AppLock({ now }, { prompts++; answer }, requireUnlock = true) // opt-in path (lock is OFF by default)
        val startsLocked = lock.isLocked
        lock.unlock()
        val wrongStaysLocked = lock.isLocked
        answer = CredentialResult.Verified
        lock.unlock()
        val unlocked = !lock.isLocked
        now += 14 * 60_000L
        lock.tick()
        val stillUnlocked = !lock.isLocked
        val sensitiveReauthed = lock.authorizeSensitive("health") && prompts == 3 // last credential 14 min old > 5 → asks
        now += 4 * 60_000L
        val sensitiveNoPrompt = lock.authorizeSensitive("money") && prompts == 3 // 4 min old → no prompt
        now += 15 * 60_000L
        lock.tick()
        val idleLocked = lock.isLocked
        return startsLocked && wrongStaysLocked && unlocked && stillUnlocked && sensitiveReauthed && sensitiveNoPrompt && idleLocked
    }
}
