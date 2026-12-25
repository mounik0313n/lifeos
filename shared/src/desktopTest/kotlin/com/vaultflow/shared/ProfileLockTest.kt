package com.vaultflow.shared

import com.vaultflow.shared.store.ProfileLock
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Child process for [ProfileLockTest]: tries the lock on args[0], prints the outcome, exits. */
object ProfileLockChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args[0])
        val lock = ProfileLock.tryAcquire(dir)
        if (lock == null) {
            ProfileLock.requestFocus(dir)
            println("CHILD_LOCKED")
        } else {
            println("CHILD_ACQUIRED")
            lock.close()
        }
    }
}

/** QA-05: one Desk process per profile (fresh and existing profiles; same JVM and a real second process). */
class ProfileLockTest {
    private fun runChild(dir: File): String {
        val java = ProcessHandle.current().info().command().orElse("java")
        val p = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ProfileLockChild::class.java.name, dir.absolutePath)
            .redirectErrorStream(true).start()
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "child timed out")
        return p.inputStream.bufferedReader().readText()
    }

    @Test
    fun freshProfileSecondAcquireIsRefusedUntilReleased() {
        val dir = Files.createTempDirectory("vf-lock-fresh").toFile()
        val first = assertNotNull(ProfileLock.tryAcquire(dir))
        assertNull(ProfileLock.tryAcquire(dir), "same JVM, same profile")
        assertTrue(runChild(dir).contains("CHILD_LOCKED"), "second process is refused")
        first.close()
        assertTrue(runChild(dir).contains("CHILD_ACQUIRED"), "free again once released")
        val again = assertNotNull(ProfileLock.tryAcquire(dir))
        again.close()
    }

    @Test
    fun existingProfileWithDataIsLockedTheSameWay() {
        val dir = Files.createTempDirectory("vf-lock-existing").toFile()
        File(dir, "node_id.txt").writeText("synthetic-node")
        File(dir, ProfileLock.LOCK_FILE).writeText("stale 12345\n") // a stale lock FILE from a killed run is not a lock
        val first = assertNotNull(ProfileLock.tryAcquire(dir), "a leftover .lock file must not block the next launch")
        assertTrue(runChild(dir).contains("CHILD_LOCKED"))
        first.close()
        assertEquals("synthetic-node", File(dir, "node_id.txt").readText())
    }

    @Test
    fun secondLaunchAsksTheFirstToComeToFront() {
        val dir = Files.createTempDirectory("vf-lock-focus").toFile()
        val first = assertNotNull(ProfileLock.tryAcquire(dir))
        val got = java.util.concurrent.CountDownLatch(1)
        first.watchFocusRequests(intervalMs = 50) { got.countDown() }
        assertTrue(runChild(dir).contains("CHILD_LOCKED"))
        assertTrue(got.await(5, TimeUnit.SECONDS), "focus request delivered")
        first.close()
    }
}
