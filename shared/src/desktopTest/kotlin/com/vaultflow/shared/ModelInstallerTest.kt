package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.BrainSettings
import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.ModelCheck
import com.vaultflow.shared.brain.desk.ModelInstaller
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §3.1 installer on synthetic files under a TEST manifest (the real 5 GB model is checked by selftest). */
class ModelInstallerTest {
    private val bytes = ByteArray(3_000_000) { (it * 31 + 7).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifest(size: Long = bytes.size.toLong(), hash: String = sha, version: String = "v1") =
        ModelManifest(listOf(ModelManifestEntry("test-model", "test.gguf", size, hash, version)))

    private fun withFile(content: ByteArray, block: (File) -> Unit) {
        val dir = createTempDirectory("vf-model-").toFile()
        try {
            val f = File(dir, "test.gguf").apply { writeBytes(content) }
            block(f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun matchingFileIsVerifiedRecordedAndPreviousKept() = runBlockingTest {
        val db = createTestDatabase()
        withFile(bytes) { f ->
            val c1 = ModelInstaller(manifest(version = "v1"), { 1_000L }).install("test-model", f, db.brainQueries)
            assertIs<ModelCheck.Verified>(c1)
            assertEquals(ModelInstaller.sha256(f), sha)
            val c2 = ModelInstaller(manifest(version = "v2"), { 2_000L }).install("test-model", f, db.brainQueries)
            assertIs<ModelCheck.Verified>(c2)
            val rows = db.brainQueries.selectLocalModels().executeAsList()
            assertEquals(2, rows.size, "previous version kept for rollback")
            assertEquals("test-model@v2", db.brainQueries.selectActiveLocalModel().executeAsOne().id)
            assertEquals(1, rows.count { it.active == 1L })
            // Fast check trusts the recorded active row (no re-hash) only for the same file + size.
            assertIs<ModelCheck.Verified>(ModelInstaller(manifest(version = "v2")).fastCheck("test-model", f, db.brainQueries))
            assertNull(ModelInstaller(manifest(version = "v1")).fastCheck("test-model", f, db.brainQueries))
        }
    }

    @Test
    fun wrongHashIsRefusedAndNotRecorded() = runBlockingTest {
        val db = createTestDatabase()
        val tampered = bytes.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
        withFile(tampered) { f ->
            assertIs<ModelCheck.HashMismatch>(ModelInstaller(manifest()).install("test-model", f, db.brainQueries))
        }
        assertEquals(0, db.brainQueries.selectLocalModels().executeAsList().size)
    }

    @Test
    fun truncatedAndOversizedFilesAreRefusedBeforeHashing() = runBlockingTest {
        val db = createTestDatabase()
        withFile(bytes.copyOf(bytes.size - 1)) { f ->
            assertEquals(ModelCheck.SizeMismatch(bytes.size.toLong(), bytes.size - 1L), ModelInstaller(manifest()).install("test-model", f, db.brainQueries))
        }
        withFile(bytes + byteArrayOf(0)) { f ->
            assertIs<ModelCheck.SizeMismatch>(ModelInstaller(manifest()).install("test-model", f, db.brainQueries))
        }
        assertEquals(0, db.brainQueries.selectLocalModels().executeAsList().size)
    }

    @Test
    fun wrongManifestSizeMissingFileUnknownIdAndUnpinnedAreRefused() {
        withFile(bytes) { f ->
            assertIs<ModelCheck.SizeMismatch>(ModelInstaller(manifest(size = 42)).verify("test-model", f))
            assertIs<ModelCheck.UnknownModel>(ModelInstaller(manifest()).verify("other", f))
            assertIs<ModelCheck.Unpinned>(ModelInstaller(manifest(hash = "TODO")).verify("test-model", f))
        }
        assertIs<ModelCheck.Missing>(ModelInstaller(manifest()).verify("test-model", File("does-not-exist.gguf")))
    }

    @Test
    fun bundledManifestPinsTheQwenModel() {
        val e = ModelManifest.bundled().entry(BrainSettings().modelId)!!
        assertTrue(e.isPinned)
        assertEquals(5_027_783_488L, e.size)
        assertEquals("Qwen3-8B-Q4_K_M.gguf", e.file)
    }

    @Test
    fun brainSettingsDefaultsAreWrittenOnceAndRead() {
        val dir = createTempDirectory("vf-brain-settings-").toFile()
        try {
            val s = BrainSettingsStore.loadOrCreate(dir)
            assertEquals(BrainSettings(), s)
            assertEquals("http://127.0.0.1:18089", s.baseUrl)
            File(dir, BrainSettingsStore.FILE_NAME).writeText("""{"port":19000,"autoStart":true}""")
            val s2 = BrainSettingsStore.loadOrCreate(dir)
            assertEquals(19000, s2.port)
            assertTrue(s2.autoStart)
            File(dir, BrainSettingsStore.FILE_NAME).writeText("{corrupt")
            assertEquals(BrainSettings(), BrainSettingsStore.loadOrCreate(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** brain-quality-fix (QA P0): Ask works on launch; old files that pinned `autoStart:false` are migrated once. */
    @Test
    fun autoStartIsOnByDefaultAndOldFilesMigrateOnce() {
        val dir = createTempDirectory("vf-brain-auto-").toFile()
        try {
            assertTrue(BrainSettings().autoStart)
            File(dir, BrainSettingsStore.FILE_NAME).writeText("""{"port":19001,"autoStart":false}""")
            val s = BrainSettingsStore.loadOrCreate(dir)
            assertTrue(s.autoStart)
            assertEquals(19001, s.port)
            assertTrue(File(dir, BrainSettingsStore.FILE_NAME).readText().contains("settingsVersion"))
            // An owner who turns it off after the migration keeps it off.
            File(dir, BrainSettingsStore.FILE_NAME).writeText("""{"port":19001,"autoStart":false,"settingsVersion":2}""")
            assertEquals(false, BrainSettingsStore.loadOrCreate(dir).autoStart)
        } finally {
            dir.deleteRecursively()
        }
    }
}
