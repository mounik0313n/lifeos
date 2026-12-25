package com.vaultflow.shared

import com.vaultflow.shared.brain.install.InstalledModelState
import com.vaultflow.shared.brain.install.ModelByteSource
import com.vaultflow.shared.brain.install.ModelFileStore
import com.vaultflow.shared.brain.install.ModelInstallResult
import com.vaultflow.shared.brain.install.ModelWriter
import com.vaultflow.shared.brain.install.PhoneModelText
import com.vaultflow.shared.brain.install.PinnedModel
import com.vaultflow.shared.brain.install.PinnedModelInstaller
import com.vaultflow.shared.brain.install.PinnedModelManifest
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.ui.AskMessages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kotlincrypto.hash.sha2.SHA256

/** §20 model installer cases on synthetic bytes: wrong hash, truncated, wrong version → refused; correct → loaded. */
class PinnedModelInstallerTest {
    private val bytes = ByteArray(2_500_000) { (it * 31 + 7).toByte() }
    private val sha = PinnedModelInstaller.hex(SHA256().digest(bytes))

    private fun entry(version: String = "v1", hash: String = sha, size: Long = bytes.size.toLong()) =
        PinnedModel("phone-test", "phone-test.litertlm", size, hash, version)

    /** In-memory app-private store: committed files by path, partial files tracked for leak checks. */
    private class MemStore : ModelFileStore {
        val files = mutableMapOf<String, ByteArray>()
        var openPartials = 0
        var failBegin = false

        override fun begin(entry: PinnedModel): ModelWriter {
            if (failBegin) throw IllegalStateException("disk full")
            openPartials++
            val path = "models/${entry.localModelId}/${entry.file}"
            val parts = mutableListOf<ByteArray>()
            return object : ModelWriter {
                override fun write(buf: ByteArray, len: Int) {
                    parts.add(buf.copyOf(len))
                }

                override fun commit(): String {
                    val out = ByteArray(parts.sumOf { it.size })
                    var at = 0
                    for (p in parts) {
                        p.copyInto(out, at)
                        at += p.size
                    }
                    files[path] = out
                    openPartials--
                    return path
                }

                override fun abort() {
                    openPartials--
                }
            }
        }

        override fun sizeOf(path: String): Long? = files[path]?.size?.toLong()
    }

    private fun source(data: ByteArray, chunk: Int = 7_919): ModelByteSource {
        var pos = 0
        return ModelByteSource { buf ->
            if (pos >= data.size) {
                -1
            } else {
                val n = minOf(chunk, buf.size, data.size - pos)
                data.copyInto(buf, 0, pos, pos + n)
                pos += n
                n
            }
        }
    }

    private fun installer(store: MemStore, vararg entries: PinnedModel, db: VaultFlowDatabase, now: Long = 1_000L) =
        PinnedModelInstaller(PinnedModelManifest(entries.toList()), store, db.brainQueries) { now }

    @Test
    fun correctFileIsCopiedRecordedAndActive() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        val inst = installer(store, entry(), db = db)
        assertEquals(InstalledModelState.NOT_INSTALLED, inst.state("phone-test"))
        val r = inst.install("phone-test.litertlm", source(bytes))
        assertIs<ModelInstallResult.Installed>(r)
        assertTrue(store.files.getValue(r.path).contentEquals(bytes))
        assertEquals(0, store.openPartials)
        assertEquals(InstalledModelState.INSTALLED, inst.state("phone-test"))
        assertEquals(r.path, inst.activePath("phone-test"))
        val row = db.brainQueries.selectLocalModelById("phone-test@v1").executeAsOne()
        assertEquals(1L, row.active)
        assertEquals(sha, row.sha256)
    }

    @Test
    fun wrongHashIsRefusedAndNothingRecorded() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        val tampered = bytes.copyOf().also { it[1_234_567] = (it[1_234_567] + 1).toByte() }
        val r = installer(store, entry(), db = db).install("phone-test.litertlm", source(tampered))
        assertIs<ModelInstallResult.HashMismatch>(r)
        assertEquals("hash_mismatch", r.code)
        assertTrue(store.files.isEmpty())
        assertEquals(0, store.openPartials)
        assertTrue(db.brainQueries.selectLocalModels().executeAsList().isEmpty())
    }

    @Test
    fun truncatedAndOversizedFilesAreRefused() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        val inst = installer(store, entry(), db = db)
        val short = inst.install("phone-test.litertlm", source(bytes.copyOf(bytes.size - 1)))
        assertEquals("truncated", short.code)
        val long = inst.install("phone-test.litertlm", source(bytes + byteArrayOf(1)))
        assertEquals("oversized", long.code)
        assertTrue(store.files.isEmpty())
        assertEquals(0, store.openPartials)
        assertEquals(InstalledModelState.NOT_INSTALLED, inst.state("phone-test"))
    }

    @Test
    fun wrongVersionUnknownNameAndPlaceholderAreRefusedBeforeCopy() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        val placeholder = PinnedModel("phone-todo", "todo.litertlm", 0, "OWNER_PINS_SHA256", "TODO")
        val inst = installer(store, entry(version = "v2"), placeholder, db = db)
        assertIs<ModelInstallResult.VersionMismatch>(inst.install("phone-test.litertlm", source(bytes), expectedVersion = "v1"))
        assertIs<ModelInstallResult.UnknownModel>(inst.install("other.litertlm", source(bytes)))
        assertIs<ModelInstallResult.Unpinned>(inst.install("todo.litertlm", source(bytes)))
        assertEquals(InstalledModelState.UNPINNED, inst.state("phone-todo"))
        assertEquals(0, store.openPartials)
        assertTrue(store.files.isEmpty())
    }

    @Test
    fun newVersionActivatesAndPreviousVersionIsKept() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        assertIs<ModelInstallResult.Installed>(installer(store, entry("v1"), db = db, now = 1_000L).install("phone-test.litertlm", source(bytes)))
        val v2 = installer(store, entry("v2"), db = db, now = 2_000L)
        assertIs<ModelInstallResult.Installed>(v2.install("phone-test.litertlm", source(bytes)))
        assertEquals("models/phone-test@v2/phone-test.litertlm", v2.activePath("phone-test"))
        assertEquals(listOf("v1"), v2.previousVersions("phone-test"))
        assertTrue("models/phone-test@v1/phone-test.litertlm" in store.files) // old file kept for rollback
        // A refused v3 never disturbs the active v2.
        val v3 = installer(store, entry("v3", hash = "0".repeat(64)), db = db, now = 3_000L)
        assertIs<ModelInstallResult.HashMismatch>(v3.install("phone-test.litertlm", source(bytes)))
        assertEquals(1L, db.brainQueries.selectLocalModelById("phone-test@v2").executeAsOne().active)
    }

    @Test
    fun missingFileAfterInstallIsNotActiveAndIoErrorsAreCodes() = runBlockingTest {
        val db = createTestDatabase()
        val store = MemStore()
        val inst = installer(store, entry(), db = db)
        inst.install("phone-test.litertlm", source(bytes))
        store.files.clear() // owner cleared app storage
        assertNull(inst.activePath("phone-test"))
        assertEquals(InstalledModelState.NOT_INSTALLED, inst.state("phone-test"))
        store.failBegin = true
        assertEquals("io_error:begin", inst.install("phone-test.litertlm", source(bytes)).code)
    }

    @Test
    fun phoneAskStateSaysNotInstalledOnlyForPhoneStatuses() {
        val notInstalled = BrainStatus(modelId = "phone-test", model = ModelStatus.MISSING, detail = PhoneModelText.NOT_INSTALLED)
        assertEquals(PhoneModelText.ASK_NOT_INSTALLED, AskMessages.unavailable(notInstalled))
        assertEquals(PhoneModelText.ASK_NOT_INSTALLED, AskMessages.unavailable(notInstalled.copy(detail = PhoneModelText.refused("hash_mismatch"))))
        assertEquals(PhoneModelText.ASK_NO_RUNTIME, AskMessages.unavailable(notInstalled.copy(model = ModelStatus.VERIFIED, detail = PhoneModelText.INSTALLED_NO_RUNTIME)))
        // Desk statuses keep their own messages.
        assertEquals(AskMessages.MODEL_MISSING, AskMessages.unavailable(BrainStatus(modelId = "qwen3-8b-q4", model = ModelStatus.MISSING)))
        assertNull(PhoneModelText.askMessage("server_exit:1"))
        // The phone banner carries "Install model" only for the not-installed message (Brain rail is hidden < 600 dp).
        assertTrue(PhoneModelText.offersInstall(AskMessages.unavailable(notInstalled)))
        assertEquals(false, PhoneModelText.offersInstall(AskMessages.MODEL_MISSING))
    }
}
