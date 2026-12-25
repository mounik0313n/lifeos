package com.vaultflow.shared.backup

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Wraps / unwraps a small secret at rest (Desk: Windows DPAPI CurrentUser; tests: a synthetic fake). */
interface BackupSecretWrapper {
    val name: String
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(blob: ByteArray): ByteArray
}

class BackupIdentityUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Outcome of the one-time plaintext → wrapped migration (content-free). */
enum class IdentityMigration { NONE, MIGRATED, CLEANED_LEFTOVER, CONFLICT_KEPT_PLAINTEXT, PLAINTEXT_NO_WRAPPER }

/**
 * H1: the age backup identity (`AGE-SECRET-KEY-1…` file text) at rest.
 *
 * With a [wrapper] it lives ONLY as a wrapped blob in `<profile>/keys/backup-identity.dpapi`. A legacy
 * plaintext `<profile>/backup-identity.txt` is migrated once, crash-safely:
 * 1. wrap → write `…dpapi.tmp` → fsync → atomic rename → read back + unwrap + compare;
 * 2. only then overwrite the plaintext with zeros (best effort, fsync) and delete it.
 * A crash before (1) completes leaves the plaintext as the only copy (retried next start); a crash between
 * (1) and (2) leaves both, and the next start deletes the plaintext after checking it equals the wrapped copy
 * (if it differs, both are kept and [IdentityMigration.CONFLICT_KEPT_PLAINTEXT] is reported, never deleted).
 * A blob that fails to unwrap is never replaced (another Windows user / profile copied over).
 * Without a wrapper (non-Windows) the legacy plaintext file is used, as before H1.
 */
class BackupIdentityStore(profileDir: File, private val wrapper: BackupSecretWrapper?) {
    val plainFile = File(profileDir, PLAIN_FILE)
    val wrappedFile = File(File(profileDir, KEYS_DIR), WRAPPED_FILE)

    val protection: String get() = wrapper?.name ?: "none (plaintext file)"

    /** Where the secret is stored (shown in the recovery-key card). */
    val location: File get() = if (wrapper != null) wrappedFile else plainFile

    @Volatile
    var lastMigration: IdentityMigration = IdentityMigration.NONE
        private set

    @Synchronized
    fun exists(): Boolean = (wrapper != null && wrappedFile.isFile && wrappedFile.length() > 0) || plainFile.isFile

    /** Identity file text, migrating a legacy plaintext copy first. */
    @Synchronized
    fun read(): String {
        val w = wrapper ?: return plainFile.readText().also { lastMigration = IdentityMigration.PLAINTEXT_NO_WRAPPER }
        migrate()
        if (!(wrappedFile.isFile && wrappedFile.length() > 0)) throw BackupIdentityUnavailableException("backup identity missing")
        return unwrap(w)
    }

    /** Stores a NEW identity (refuses to overwrite an existing one). */
    @Synchronized
    fun create(text: String) {
        if (exists()) throw BackupIdentityUnavailableException("backup identity already exists")
        val w = wrapper
        if (w == null) {
            plainFile.parentFile?.mkdirs()
            plainFile.writeText(text)
            return
        }
        writeWrappedDurably(w, text)
    }

    /** One-time migration; safe to call on every start. */
    @Synchronized
    fun migrate(): IdentityMigration {
        val w = wrapper ?: return IdentityMigration.PLAINTEXT_NO_WRAPPER.also { lastMigration = it }
        val hasWrapped = wrappedFile.isFile && wrappedFile.length() > 0
        val result = when {
            !plainFile.exists() -> IdentityMigration.NONE
            hasWrapped -> {
                // Crash between rename and delete: drop the plaintext only if it is the same identity.
                if (unwrap(w) == plainFile.readText()) {
                    shred(plainFile)
                    IdentityMigration.CLEANED_LEFTOVER
                } else {
                    IdentityMigration.CONFLICT_KEPT_PLAINTEXT
                }
            }
            else -> {
                val text = plainFile.readText()
                writeWrappedDurably(w, text)
                shred(plainFile)
                IdentityMigration.MIGRATED
            }
        }
        if (result != IdentityMigration.NONE || lastMigration == IdentityMigration.NONE) lastMigration = result
        return result
    }

    private fun unwrap(w: BackupSecretWrapper): String {
        val plain = try {
            w.unwrap(wrappedFile.readBytes())
        } catch (t: Throwable) {
            throw BackupIdentityUnavailableException("cannot unwrap ${wrappedFile.name} (${t::class.simpleName}); other Windows user or profile?", t)
        }
        return try {
            plain.decodeToString()
        } finally {
            plain.fill(0)
        }
    }

    private fun writeWrappedDurably(w: BackupSecretWrapper, text: String) {
        val plain = text.encodeToByteArray()
        try {
            val blob = w.wrap(plain)
            wrappedFile.parentFile.mkdirs()
            if (wrappedFile.exists() && wrappedFile.length() == 0L) wrappedFile.delete()
            val tmp = File(wrappedFile.parentFile, "$WRAPPED_FILE.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(blob)
                out.fd.sync()
            }
            Files.move(tmp.toPath(), wrappedFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            if (unwrap(w) != text) throw BackupIdentityUnavailableException("wrapped backup identity did not read back")
        } finally {
            plain.fill(0)
        }
    }

    /** Overwrite with zeros + fsync, then delete (best effort on SSDs / journaling filesystems). */
    private fun shred(f: File) {
        runCatching {
            RandomAccessFile(f, "rw").use { raf ->
                val len = raf.length()
                val zeros = ByteArray(4096)
                var pos = 0L
                while (pos < len) {
                    val n = minOf(zeros.size.toLong(), len - pos).toInt()
                    raf.write(zeros, 0, n)
                    pos += n
                }
                raf.fd.sync()
            }
        }
        if (!f.delete() && f.exists()) throw BackupIdentityUnavailableException("cannot delete plaintext ${f.name}")
    }

    companion object {
        const val PLAIN_FILE = "backup-identity.txt"
        const val KEYS_DIR = "keys"
        const val WRAPPED_FILE = "backup-identity.dpapi"
    }
}
