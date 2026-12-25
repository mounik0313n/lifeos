package com.vaultflow.desk.security

import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import com.vaultflow.shared.backup.BackupSecretWrapper
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DbKeyProvider
import com.vaultflow.shared.store.DbKeyUnavailableException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/** Wraps / unwraps small secrets. Real: Windows DPAPI. Tests may swap in a fake. */
internal interface SecretWrapper {
    val name: String
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(blob: ByteArray): ByteArray
}

/** Windows DPAPI, CurrentUser scope (no LOCAL_MACHINE flag), UI forbidden, fixed app entropy. */
internal object WindowsDpapi : SecretWrapper {
    override val name: String = "Windows DPAPI (CurrentUser)"
    private val ENTROPY = "VaultFlow/H1/db-key/v1".toByteArray(Charsets.UTF_8)

    override fun wrap(plain: ByteArray): ByteArray =
        Crypt32Util.cryptProtectData(plain, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, "VaultFlow DB key", null)

    override fun unwrap(blob: ByteArray): ByteArray =
        Crypt32Util.cryptUnprotectData(blob, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null)

    val available: Boolean get() = System.getProperty("os.name").orEmpty().lowercase().contains("win")
}

/**
 * H1: DPAPI (CurrentUser, UI forbidden) for the age backup identity, with its OWN entropy so a DB-key blob
 * can never be unwrapped as an identity (or the reverse). Null on non-Windows (legacy plaintext file).
 */
internal object BackupIdentityDpapi : BackupSecretWrapper {
    override val name: String = "Windows DPAPI (CurrentUser)"
    private val ENTROPY = "VaultFlow/H1/backup-identity/v1".toByteArray(Charsets.UTF_8)

    override fun wrap(plain: ByteArray): ByteArray =
        Crypt32Util.cryptProtectData(plain, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, "VaultFlow backup identity", null)

    override fun unwrap(blob: ByteArray): ByteArray =
        Crypt32Util.cryptUnprotectData(blob, ENTROPY, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null)

    fun orNull(): BackupSecretWrapper? = if (WindowsDpapi.available) this else null
}

/**
 * H1 Desk key store: a random 256-bit SQLCipher raw key, stored ONLY as a DPAPI blob in
 * `<profile>/keys/db.key.dpapi` (never the raw key). Creation is durable before the key is returned
 * (temp file + fsync + atomic rename, then read back and unwrapped to verify), so a rekey never uses a key
 * that is not on disk. An existing blob that fails to unwrap is never replaced.
 */
internal class DpapiKeyProvider(
    profileDir: File,
    private val wrapper: SecretWrapper = WindowsDpapi,
    private val random: SecureRandom = SecureRandom(),
) : DbKeyProvider {
    val keyFile: File = File(File(profileDir, KEYS_DIR), KEY_FILE)

    override val protection: String get() = wrapper.name

    override fun hasKey(): Boolean = keyFile.isFile && keyFile.length() > 0

    @Synchronized
    override fun loadOrCreateKey(): ByteArray {
        if (hasKey()) return unwrapStored()
        val key = ByteArray(DbKey.RAW_KEY_BYTES).also(random::nextBytes)
        try {
            val blob = wrapper.wrap(key)
            keyFile.parentFile.mkdirs()
            if (keyFile.exists() && keyFile.length() == 0L) keyFile.delete() // empty leftover, no key in it
            val tmp = File(keyFile.parentFile, "$KEY_FILE.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(blob)
                out.fd.sync()
            }
            Files.move(tmp.toPath(), keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            val back = unwrapStored()
            val same = back.contentEquals(key)
            back.fill(0)
            if (!same) throw DbKeyUnavailableException("stored key did not read back")
            return key
        } catch (t: Throwable) {
            key.fill(0)
            if (t is DbKeyUnavailableException) throw t
            throw DbKeyUnavailableException("cannot store the wrapped key (${t::class.simpleName})", t)
        }
    }

    private fun unwrapStored(): ByteArray {
        val plain = try {
            wrapper.unwrap(keyFile.readBytes())
        } catch (t: Throwable) {
            throw DbKeyUnavailableException("cannot unwrap ${keyFile.name} (${t::class.simpleName}); other Windows user or profile?", t)
        }
        if (plain.size != DbKey.RAW_KEY_BYTES) {
            plain.fill(0)
            throw DbKeyUnavailableException("${keyFile.name} holds a key of the wrong size")
        }
        return plain
    }

    companion object {
        const val KEYS_DIR = "keys"
        const val KEY_FILE = "db.key.dpapi"
    }
}
