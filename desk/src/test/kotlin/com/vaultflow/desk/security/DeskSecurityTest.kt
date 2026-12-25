package com.vaultflow.desk.security

import com.vaultflow.desk.DeskNotice
import com.vaultflow.desk.lockedNotice
import com.vaultflow.shared.security.CredentialResult
import com.vaultflow.shared.security.DeviceCredentialPrompt
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DbKeyMigration
import com.vaultflow.shared.store.DbKeyUnavailableException
import com.vaultflow.shared.store.DesktopDbFactory
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** H1 Desk: real Windows DPAPI key store (skipped off Windows) + DeskSecurity wiring with a fake prompt. */
class DeskSecurityTest {
    private lateinit var profile: File

    @BeforeTest
    fun setUp() {
        profile = createTempDirectory("vf-h1-desk-").toFile()
    }

    @AfterTest
    fun tearDown() {
        profile.deleteRecursively()
    }

    @Test
    fun dpapiRoundTripStoresOnlyTheWrappedKey() {
        if (!WindowsDpapi.available) return // DPAPI is Windows-only
        val provider = DpapiKeyProvider(profile)
        assertFalse(provider.hasKey())
        val key = provider.loadOrCreateKey()
        assertEquals(32, key.size)
        assertTrue(provider.hasKey())
        val blob = provider.keyFile.readBytes()
        assertTrue(blob.size > 32, "DPAPI blob, not a raw key")
        assertFalse((0..blob.size - 32).any { i -> blob.copyOfRange(i, i + 32).contentEquals(key) }, "raw key bytes must not appear in the file")
        val again = DpapiKeyProvider(profile).loadOrCreateKey()
        assertTrue(key.contentEquals(again), "a second provider unwraps the same key")
        assertTrue(WindowsDpapi.unwrap(WindowsDpapi.wrap(byteArrayOf(1, 2, 3))).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun corruptBlobIsNeverReplaced() {
        if (!WindowsDpapi.available) return
        val provider = DpapiKeyProvider(profile)
        provider.loadOrCreateKey()
        val corrupt = provider.keyFile.readBytes().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
        provider.keyFile.writeBytes(corrupt)
        assertFailsWith<DbKeyUnavailableException> { provider.loadOrCreateKey() }
        assertTrue(corrupt.contentEquals(provider.keyFile.readBytes()), "the blob is left as is")
    }

    @Test
    fun deskSecurityMigratesADevProfileAndGatesUnlock() = runBlocking {
        if (!WindowsDpapi.available) return@runBlocking
        DesktopDbFactory(profile).createDriver(DeskSecurity.DB_NAME).also { d ->
            d.execute(null, "INSERT INTO cards(id, kind, ref, severity, created_at) VALUES('c1','k',NULL,'info',1)", 0)
        }.close()
        var answer: CredentialResult = CredentialResult.Rejected
        SecuritySettingsStore(profile).setRequireUnlock(true) // owner opted in
        val security = DeskSecurity(profile, noLockFlag = false, prompt = DeviceCredentialPrompt { answer }, keyProvider = DpapiKeyProvider(profile))
        val key = security.databaseKey()
        assertIs<DbKey.Raw>(key)
        assertTrue(security.status.value.migration.startsWith("migrated"), security.status.value.migration)
        assertTrue(File(profile, "keys/db.key.dpapi").exists())
        assertEquals(1L, DbKeyMigration.fingerprint(File(profile, DeskSecurity.DB_NAME), key).tableRows["cards"])

        assertTrue(security.lock.isLocked, "locked on start")
        security.lock.unlock()
        assertTrue(security.lock.isLocked, "wrong password stays locked")
        answer = CredentialResult.Verified
        security.lock.unlock()
        assertFalse(security.lock.isLocked)

        security.setRequireUnlock(false)
        assertFalse(SecuritySettingsStore(profile).requireUnlock(), "setting persisted")
        val next = DeskSecurity(profile, noLockFlag = false, prompt = DeviceCredentialPrompt { CredentialResult.Rejected }, keyProvider = DpapiKeyProvider(profile))
        assertFalse(next.lock.isLocked, "require-unlock OFF: starts unlocked")
        assertIs<DbKey.Raw>(next.databaseKey())
        assertTrue(next.status.value.migration.startsWith("already migrated"), next.status.value.migration)
    }

    @Test
    fun noLockFlagStartsUnlockedWithoutPersisting() {
        val s = DeskSecurity(profile, noLockFlag = true, prompt = DeskSecurity.NoPrompt, keyProvider = DpapiKeyProvider(profile))
        assertFalse(s.lock.isLocked)
        assertFalse(File(profile, "security.json").exists())
        assertFalse(SecuritySettingsStore(profile).requireUnlock(), "default OFF")
    }

    private class CountingPrompt : DeviceCredentialPrompt {
        var calls = 0
        override suspend fun verify(reason: String): CredentialResult {
            calls++
            return CredentialResult.Verified
        }
    }

    @Test
    fun freshAndUpgradedProfilesStartUnlockedWithoutPrompting() = runBlocking {
        // fresh profile: no security.json
        val freshPrompt = CountingPrompt()
        val fresh = DeskSecurity(profile, noLockFlag = false, prompt = freshPrompt, keyProvider = DpapiKeyProvider(profile))
        assertFalse(fresh.lock.isLocked, "fresh profile: unlocked")
        assertFalse(fresh.status.value.requireUnlock)
        assertFalse(fresh.lock.tick(), "no auto-lock")
        assertTrue(fresh.lock.authorizeSensitive("health") && fresh.lock.authorizeSensitive("money"))
        fresh.lock.lockNow()
        assertFalse(fresh.lock.isLocked)
        assertEquals(0, freshPrompt.calls)

        // upgraded profile: the pre-2026-12-25 file had the lock ON
        val upgraded = createTempDirectory("vf-h1-upgrade-").toFile()
        try {
            File(upgraded, "security.json").writeText("{\"requireUnlock\":true}\n")
            val prompt = CountingPrompt()
            val s = DeskSecurity(upgraded, noLockFlag = false, prompt = prompt, keyProvider = DpapiKeyProvider(upgraded))
            assertFalse(s.lock.isLocked, "upgraded profile: unlocked")
            assertTrue(s.lock.authorizeSensitive("money"))
            assertEquals(0, prompt.calls)
            assertEquals("{\"appLock\":false}", File(upgraded, "security.json").readText().trim(), "flipped once on upgrade")
            assertFalse(SecuritySettingsStore(upgraded).migrateLegacy(), "migration runs only once")
        } finally {
            upgraded.deleteRecursively()
        }
    }

    @Test
    fun turningTheLockOnRestoresTheOldBehaviour() = runBlocking {
        val prompt = CountingPrompt()
        val s = DeskSecurity(profile, noLockFlag = false, prompt = prompt, keyProvider = DpapiKeyProvider(profile))
        s.setRequireUnlock(true)
        assertTrue(SecuritySettingsStore(profile).requireUnlock(), "opt-in persisted")
        assertFalse(SecuritySettingsStore(profile).migrateLegacy(), "an explicit choice is never flipped")
        s.lock.lockNow()
        assertTrue(s.lock.isLocked, "Lock now works once on")

        val next = DeskSecurity(profile, noLockFlag = false, prompt = prompt, keyProvider = DpapiKeyProvider(profile))
        assertTrue(next.lock.isLocked, "opted in: locked on start")
        assertFalse(next.lock.authorizeSensitive("normal"))
        next.lock.unlock()
        assertFalse(next.lock.isLocked)
        assertEquals(1, prompt.calls)

        val noLock = DeskSecurity(profile, noLockFlag = true, prompt = prompt, keyProvider = DpapiKeyProvider(profile))
        assertFalse(noLock.lock.isLocked, "--no-lock still wins")
    }

    @Test
    fun lockedNotificationsCarryNoTitles() {
        val n = lockedNotice(DeskNotice("Reminder", "Pay synthetic invoice", DeskNotice.Kind.REMINDER))
        assertFalse(n.message.contains("invoice"))
        assertEquals("Reminder", n.title)
        val nudge = lockedNotice(DeskNotice("Drift: synthetic-app", "You planned X", DeskNotice.Kind.NUDGE))
        assertFalse(nudge.title.contains("synthetic") || nudge.message.contains("planned"))
    }

    @Test
    fun windowsUserNamesSplitForLogonUser() {
        assertEquals("alice" to "MicrosoftAccount", WindowsCredentialPrompt.splitUser("MicrosoftAccount\\alice", ""))
        assertEquals("bob@example.test" to null, WindowsCredentialPrompt.splitUser("bob@example.test", ""))
        assertEquals("carol" to ".", WindowsCredentialPrompt.splitUser("carol", ""))
        assertEquals("dave" to "HOST", WindowsCredentialPrompt.splitUser("dave", "HOST"))
    }
}
