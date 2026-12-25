package com.vaultflow.shared.store

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * One Desk process per profile (QA-05, docs/plans/desk-ux-fix.md §1). Holds an OS file lock
 * (`FileChannel.tryLock`) on `<profile>/.lock` for the life of the process; the OS drops it on exit or kill -9,
 * so a crash never leaves a stale lock. A second launch gets `null` from [tryAcquire], drops a
 * `<profile>/.focus-request` file (no sockets: Desk opens no listener) and exits; the first instance polls for
 * that file and brings its window to front.
 */
class ProfileLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
    val profileDir: File,
) : AutoCloseable {
    @Volatile private var watcher: Thread? = null

    /** Polls for focus requests from later launches; [onRequest] runs on a daemon thread. */
    fun watchFocusRequests(intervalMs: Long = 500, onRequest: () -> Unit) {
        val f = File(profileDir, FOCUS_FILE)
        watcher = Thread({
            while (!Thread.currentThread().isInterrupted) {
                if (f.exists() && f.delete()) runCatching(onRequest)
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "vf-focus-request").apply {
            isDaemon = true
            start()
        }
    }

    val isValid: Boolean get() = lock.isValid

    override fun close() {
        watcher?.interrupt()
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        const val LOCK_FILE = ".lock"
        const val FOCUS_FILE = ".focus-request"

        /** The lock, or null when another process (or this one) already holds it for [profileDir]. */
        fun tryAcquire(profileDir: File): ProfileLock? {
            profileDir.mkdirs()
            val channel = FileChannel.open(File(profileDir, LOCK_FILE).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null // held by this JVM already
            } catch (_: IOException) {
                null
            }
            if (lock == null) {
                channel.close()
                return null
            }
            // Diagnostics only (pid of the holder); nothing reads it back.
            runCatching {
                channel.truncate(0)
                channel.write(ByteBuffer.wrap("${ProcessHandle.current().pid()}\n".toByteArray(Charsets.US_ASCII)), 0)
            }
            return ProfileLock(channel, lock, profileDir)
        }

        /** Asks the running instance (if any) to come to front. */
        fun requestFocus(profileDir: File) {
            runCatching { File(profileDir, FOCUS_FILE).writeText(System.currentTimeMillis().toString(), Charsets.US_ASCII) }
        }
    }
}
