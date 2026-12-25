package com.vaultflow.shared

import com.vaultflow.shared.backup.AgeIdentity
import com.vaultflow.shared.backup.BackupIdentityStore
import com.vaultflow.shared.backup.BackupIdentityUnavailableException
import com.vaultflow.shared.backup.BackupSecretWrapper
import com.vaultflow.shared.backup.IdentityMigration
import java.io.File
import java.security.SecureRandom
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Synthetic stand-in for DPAPI (tests only; real DPAPI is exercised by the Desk security selftest):
 * a keyed XOR + tag so the blob never contains the plaintext and a foreign blob fails to unwrap.
 */
class FakeBlobWrapper(private val key: Byte = 0x5A) : BackupSecretWrapper {
    override val name = "fake-wrapper"
    private val tag = "FAKEWRAP:${key}:".encodeToByteArray()
    override fun wrap(plain: ByteArray): ByteArray = tag + plain.map { (it.toInt() xor key.toInt()).toByte() }.toByteArray()
    override fun unwrap(blob: ByteArray): ByteArray {
        require(blob.size >= tag.size && blob.copyOf(tag.size).contentEquals(tag)) { "not our blob" }
        return blob.copyOfRange(tag.size, blob.size).map { (it.toInt() xor key.toInt()).toByte() }.toByteArray()
    }
}

/** H1: the age backup identity is DPAPI-wrapped at rest; legacy plaintext migrates once, crash-safely. */
class BackupIdentityStoreTest {
    private fun <T> withProfile(block: (File) -> T): T {
        val d = createTempDirectory("vf-identity-").toFile()
        try { return block(d) } finally { d.deleteRecursively() }
    }

    /** Synthetic identity (freshly generated, never a real key). */
    private fun syntheticIdentityText(): String = AgeIdentity.generate(SecureRandom()).toIdentityFile("2026-12-25T00:00:00Z")

    @Test
    fun legacyPlaintextIsWrappedThenDeletedAndReadsBackIdentically() = withProfile { p ->
        val text = syntheticIdentityText()
        File(p, BackupIdentityStore.PLAIN_FILE).writeText(text)
        val store = BackupIdentityStore(p, FakeBlobWrapper())
        assertEquals(IdentityMigration.MIGRATED, store.migrate())
        assertFalse(store.plainFile.exists(), "plaintext deleted after the wrapped copy is durable")
        assertTrue(store.wrappedFile.isFile)
        assertFalse(store.wrappedFile.readText().contains("AGE-SECRET-KEY"), "no plaintext secret at rest")
        assertEquals(text, store.read())
        assertEquals(IdentityMigration.NONE, store.migrate(), "idempotent")
        assertFalse(File(store.wrappedFile.parentFile, "${BackupIdentityStore.WRAPPED_FILE}.tmp").exists())
    }

    @Test
    fun crashBetweenRenameAndDeleteIsCleanedUpButADifferentPlaintextIsNeverDeleted() = withProfile { p ->
        val text = syntheticIdentityText()
        val w = FakeBlobWrapper()
        // Simulate the crash: wrapped copy durable, plaintext still there.
        BackupIdentityStore(p, w).create(text)
        File(p, BackupIdentityStore.PLAIN_FILE).writeText(text)
        val store = BackupIdentityStore(p, w)
        assertEquals(IdentityMigration.CLEANED_LEFTOVER, store.migrate())
        assertFalse(store.plainFile.exists())
        // A plaintext that is NOT the wrapped identity is kept (owner decides), and the wrapped one is used.
        val other = syntheticIdentityText()
        store.plainFile.writeText(other)
        assertEquals(IdentityMigration.CONFLICT_KEPT_PLAINTEXT, store.migrate())
        assertTrue(store.plainFile.exists())
        assertEquals(text, store.read())
    }

    @Test
    fun crashBeforeTheWrappedFileExistsKeepsThePlaintextAsTheOnlyCopy() = withProfile { p ->
        val text = syntheticIdentityText()
        File(p, BackupIdentityStore.PLAIN_FILE).writeText(text)
        val failing = object : BackupSecretWrapper {
            override val name = "failing"
            override fun wrap(plain: ByteArray): ByteArray = throw IllegalStateException("DPAPI unavailable")
            override fun unwrap(blob: ByteArray): ByteArray = throw IllegalStateException("DPAPI unavailable")
        }
        assertFailsWith<IllegalStateException> { BackupIdentityStore(p, failing).migrate() }
        assertEquals(text, File(p, BackupIdentityStore.PLAIN_FILE).readText(), "plaintext untouched when wrapping fails")
        // Next start with a working wrapper completes the migration.
        assertEquals(IdentityMigration.MIGRATED, BackupIdentityStore(p, FakeBlobWrapper()).migrate())
    }

    @Test
    fun foreignBlobIsRefusedAndNeverReplaced() = withProfile { p ->
        BackupIdentityStore(p, FakeBlobWrapper(0x11)).create(syntheticIdentityText())
        val before = File(p, "keys/${BackupIdentityStore.WRAPPED_FILE}").readBytes()
        val other = BackupIdentityStore(p, FakeBlobWrapper(0x22))
        assertFailsWith<BackupIdentityUnavailableException> { other.read() }
        assertFailsWith<BackupIdentityUnavailableException> { other.create(syntheticIdentityText()) }
        assertTrue(before.contentEquals(other.wrappedFile.readBytes()))
    }

    @Test
    fun withoutAWrapperTheLegacyPlaintextFileIsUsed() = withProfile { p ->
        val text = syntheticIdentityText()
        val store = BackupIdentityStore(p, null)
        store.create(text)
        assertTrue(store.plainFile.isFile)
        assertFalse(store.wrappedFile.exists())
        assertEquals(text, store.read())
        assertEquals(IdentityMigration.PLAINTEXT_NO_WRAPPER, store.migrate())
    }
}
