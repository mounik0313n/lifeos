package com.vaultflow.shared.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook

/**
 * H1 phone half (§2.4): a random 256-bit SQLCipher raw key, wrapped by an AES-256-GCM key that lives in
 * Android Keystore (StrongBox when the device has it, else TEE). The wrapped blob (`iv || ciphertext`)
 * is in `noBackupFilesDir`; the raw key is never written unwrapped and never logged. A stored blob that
 * cannot be unwrapped throws [DbKeyUnavailableException] and is NEVER replaced. No user auth is bound to
 * the key (owner decision 2026-12-25: app lock OFF by default).
 */
class AndroidKeystoreDbKeyProvider(context: Context) : DbKeyProvider {
    private val blob = File(context.noBackupFilesDir, BLOB)

    @Volatile var strongBox: Boolean? = null
        private set

    override val protection: String get() = "Android Keystore AES-GCM (${when (strongBox) { true -> "StrongBox"; false -> "TEE"; null -> "existing key" }})"

    override fun hasKey(): Boolean = blob.exists()

    override fun loadOrCreateKey(): ByteArray {
        if (blob.exists()) {
            val b = blob.readBytes()
            val wrap = existingWrapKey() ?: throw DbKeyUnavailableException("wrapping key missing from Android Keystore")
            return try {
                Cipher.getInstance(AES_GCM).run {
                    init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, b, 0, IV))
                    doFinal(b, IV, b.size - IV)
                }
            } catch (t: Exception) {
                throw DbKeyUnavailableException("wrapped database key cannot be unwrapped (${t::class.simpleName})", t)
            }
        }
        val raw = ByteArray(DbKey.RAW_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val wrap = existingWrapKey() ?: createWrapKey()
        val c = Cipher.getInstance(AES_GCM).apply { init(Cipher.ENCRYPT_MODE, wrap) }
        val out = c.iv + c.doFinal(raw)
        val tmp = File(blob.parentFile, "$BLOB.tmp")
        FileOutputStream(tmp).use { it.write(out); it.fd.sync() }
        check(tmp.renameTo(blob)) { "could not store the wrapped key" }
        return raw
    }

    private fun keyStore() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun existingWrapKey(): SecretKey? = (keyStore().getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun createWrapKey(): SecretKey {
        fun spec(sb: Boolean) = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setIsStrongBoxBacked(sb)
            .build()
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        return try {
            gen.init(spec(true))
            gen.generateKey().also { strongBox = true }
        } catch (_: StrongBoxUnavailableException) {
            gen.init(spec(false))
            gen.generateKey().also { strongBox = false }
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "vaultflow_db_wrap_v1"
        const val BLOB = "db-key.wrapped"
        const val AES_GCM = "AES/GCM/NoPadding"
        const val IV = 12
    }
}

/**
 * In-place rekey of the phone DB from the public dev passphrase to the Keystore-wrapped raw key, keeping
 * all data (same step order as Desk `DbKeyMigration`): key durably stored → byte backup `<db>.h1-backup`
 * verified with the dev key → `PRAGMA rekey` → reopen with the raw key and compare the fingerprint
 * (event count + max HLC) → delete the backup. Any failure restores the backup and keeps the dev key
 * (`FAILED_KEPT_DEV`); a DB that opens with neither key is recovered from a verified backup.
 */
object AndroidDbKeyMigration {
    class Outcome(val passphrase: ByteArray, val status: String, val detail: String, val events: Long?) {
        override fun toString() = "status=$status events=${events ?: "-"} detail=$detail"
    }

    fun run(context: Context, dbName: String, keys: DbKeyProvider): Outcome {
        System.loadLibrary("sqlcipher")
        val db = context.getDatabasePath(dbName)
        val backup = File(db.parentFile, db.name + ".h1-backup")
        val dev = DEV_DB_PASSPHRASE.encodeToByteArray()
        if (!db.exists() && backup.exists() && fingerprint(backup, dev) != null) restore(backup, db)
        if (!db.exists()) return Outcome(rawPass(keys.loadOrCreateKey()), "FRESH_RAW_KEY", "new database", null)
        if (keys.hasKey()) {
            val raw = try {
                rawPass(keys.loadOrCreateKey())
            } catch (t: DbKeyUnavailableException) {
                // Never replace an unreadable wrapped key; a DB still on the dev key keeps working on it.
                fingerprint(db, dev)?.let { fp -> return Outcome(dev, "FAILED_KEPT_DEV", "wrapped key unreadable (${t.cause?.javaClass?.simpleName})", fp.first) }
                throw t
            }
            fingerprint(db, raw)?.let { fp ->
                backup.delete()
                return Outcome(raw, "ALREADY_MIGRATED", "raw key", fp.first)
            }
        }
        val before = fingerprint(db, dev)
            ?: if (backup.exists() && fingerprint(backup, dev) != null) {
                restore(backup, db)
                return run(context, dbName, keys).let { Outcome(it.passphrase, "RECOVERED_FROM_BACKUP", it.detail, it.events) }
            } else {
                throw DbKeyUnavailableException("$dbName opens with neither the wrapped key nor the dev passphrase")
            }
        val rawKey = try {
            keys.loadOrCreateKey()
        } catch (t: Exception) {
            return Outcome(dev, "FAILED_KEPT_DEV", "cannot create the wrapped key (${t::class.simpleName})", before.first)
        }
        val raw = rawPass(rawKey)
        // Fold any WAL into the main file and leave WAL mode, so the byte copy is complete and rekey is safe.
        runCatching { open(db, dev).use { d -> pragma(d, "PRAGMA wal_checkpoint(TRUNCATE)"); pragma(d, "PRAGMA journal_mode = DELETE") } }
        db.copyTo(backup, overwrite = true)
        if (fingerprint(backup, dev) != before) {
            backup.delete()
            return Outcome(dev, "FAILED_KEPT_DEV", "backup copy did not verify", before.first)
        }
        val ok = runCatching {
            open(db, dev).use { it.execSQL("PRAGMA rekey = \"${String(raw)}\"") }
        }.isSuccess && fingerprint(db, raw) == before
        if (!ok) {
            restore(backup, db)
            return Outcome(dev, "FAILED_KEPT_DEV", "rekey did not verify; backup restored", before.first)
        }
        backup.delete()
        return Outcome(raw, "MIGRATED", "rekeyed from the dev passphrase", before.first)
    }

    private fun restore(backup: File, db: File) {
        File(db.path + "-wal").delete()
        File(db.path + "-shm").delete()
        backup.copyTo(db, overwrite = true)
    }

    private fun pragma(d: SQLiteDatabase, sql: String) = d.rawQuery(sql, null).use { c -> while (c.moveToNext()) { /* drain */ } }

    /** SQLCipher raw-key passphrase `x'<64 hex>'` (no KDF). */
    private fun rawPass(key: ByteArray): ByteArray = DbKey.Raw(key).let { k -> "x'${k.hex()}'".encodeToByteArray() }.also { key.fill(0) }

    private fun open(f: File, pass: ByteArray): SQLiteDatabase =
        SQLiteDatabase.openDatabase(f.path, pass, null, SQLiteDatabase.OPEN_READWRITE, null as SQLiteDatabaseHook?)

    /** (event count, max hlc) or null when [pass] does not open [f]. Contains no content. */
    private fun fingerprint(f: File, pass: ByteArray): Pair<Long, String>? = runCatching {
        open(f, pass).use { d ->
            d.rawQuery("SELECT count(*), coalesce(max(hlc), '') FROM events", null).use { c ->
                c.moveToFirst()
                c.getLong(0) to c.getString(1)
            }
        }
    }.getOrNull()
}
