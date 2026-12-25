package com.vaultflow.shared

import com.vaultflow.shared.security.AppLock
import com.vaultflow.shared.security.CredentialResult
import com.vaultflow.shared.security.DeviceCredentialPrompt
import com.vaultflow.shared.security.LockState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppLockTest {
    private class FakePrompt(var next: CredentialResult = CredentialResult.Verified) : DeviceCredentialPrompt {
        var calls = 0
        override suspend fun verify(reason: String): CredentialResult {
            calls++
            return next
        }
    }

    private var now = 1_000_000L
    private val minute = 60_000L

    @Test
    fun startsLockedUnlocksAndAutoLocksAfter15MinIdle() = runBlockingTest {
        val prompt = FakePrompt()
        val lock = AppLock({ now }, prompt, requireUnlock = true)
        assertEquals(LockState.Locked, lock.state.value)
        assertTrue(lock.isLocked)
        assertFalse(lock.tick(), "already locked")

        assertEquals(CredentialResult.Verified, lock.unlock())
        assertIs<LockState.Unlocked>(lock.state.value)
        assertEquals(1, prompt.calls)

        now += 14 * minute
        assertFalse(lock.tick(), "14 min idle: still unlocked")
        lock.onUserActivity() // activity resets the idle timer
        now += 14 * minute
        assertFalse(lock.tick(), "14 min after the last activity: still unlocked")
        now += 1 * minute
        assertTrue(lock.tick(), "15 min idle: locks")
        assertEquals(LockState.Locked, lock.state.value)
        lock.onUserActivity() // input while locked does not unlock
        assertTrue(lock.isLocked)
    }

    @Test
    fun failedOrCancelledPromptStaysLocked() = runBlockingTest {
        val prompt = FakePrompt(CredentialResult.Rejected)
        val lock = AppLock({ now }, prompt, requireUnlock = true)
        assertEquals(CredentialResult.Rejected, lock.unlock())
        assertEquals(LockState.Locked, lock.state.value)
        assertEquals("Wrong password", lock.message.value)
        prompt.next = CredentialResult.Cancelled
        lock.unlock()
        assertTrue(lock.isLocked)
        prompt.next = CredentialResult.Unsupported("choose your Windows password")
        lock.unlock()
        assertTrue(lock.isLocked)
        assertEquals("choose your Windows password", lock.message.value)
        val throwing = AppLock({ now }, { error("boom") }, requireUnlock = true)
        assertIs<CredentialResult.Error>(throwing.unlock())
        assertTrue(throwing.isLocked)
    }

    @Test
    fun sensitiveItemsNeedFreshCredentialAfter5Min() = runBlockingTest {
        val prompt = FakePrompt()
        val lock = AppLock({ now }, prompt, requireUnlock = true)
        lock.unlock()
        assertEquals(1, prompt.calls)
        now += 4 * minute
        assertTrue(lock.authorizeSensitive("health"), "within 5 min: no new prompt")
        assertTrue(lock.authorizeSensitive("normal"))
        assertEquals(1, prompt.calls)

        now += 2 * minute // 6 min since the last credential
        assertTrue(lock.needsReauth("money"))
        assertFalse(lock.needsReauth("normal"))
        prompt.next = CredentialResult.Rejected
        assertFalse(lock.authorizeSensitive("money"), "wrong password: refused")
        assertEquals(2, prompt.calls)
        assertIs<LockState.Unlocked>(lock.state.value, "a failed sensitive re-auth does not lock the app")
        prompt.next = CredentialResult.Verified
        assertTrue(lock.authorizeSensitive("money"))
        assertEquals(3, prompt.calls)
        assertTrue(lock.authorizeSensitive("health"), "fresh again")
        assertEquals(3, prompt.calls)
        assertTrue(lock.authorizeSensitive("normal"))

        lock.lockNow()
        assertFalse(lock.authorizeSensitive("normal"), "nothing opens while locked")
    }

    @Test
    fun offByDefaultNeverLocksNeverPrompts() = runBlockingTest {
        val prompt = FakePrompt()
        val lock = AppLock({ now }, prompt) // owner decision 2026-12-25: default OFF
        assertFalse(lock.requireUnlock.value)
        assertIs<LockState.Unlocked>(lock.state.value)
        now += 60 * minute
        assertFalse(lock.tick(), "no auto-lock while off")
        assertTrue(lock.authorizeSensitive("health"))
        assertTrue(lock.authorizeSensitive("money"))
        assertFalse(lock.needsReauth("money"))
        lock.lockNow()
        assertFalse(lock.isLocked, "lockNow is a no-op while the lock is off")
        assertEquals(0, prompt.calls)
    }

    @Test
    fun turningTheLockOnRestoresTheOldBehaviour() = runBlockingTest {
        val prompt = FakePrompt()
        val lock = AppLock({ now }, prompt)
        lock.setRequireUnlock(true)
        now += 15 * minute
        assertTrue(lock.tick(), "turning the setting on re-enables the 15 min auto-lock")
        assertFalse(lock.authorizeSensitive("normal"), "nothing opens while locked")
        assertEquals(CredentialResult.Verified, lock.unlock())
        assertEquals(1, prompt.calls)
        now += 6 * minute
        assertTrue(lock.needsReauth("health"), "sensitive re-auth is back")
        assertTrue(lock.authorizeSensitive("health"))
        assertEquals(2, prompt.calls)
        lock.lockNow()
        assertTrue(lock.isLocked, "lockNow works again")
        lock.setRequireUnlock(false)
        assertTrue(lock.authorizeSensitive("money"), "off again: sensitive opens without a prompt")
        assertEquals(2, prompt.calls)
    }
}
