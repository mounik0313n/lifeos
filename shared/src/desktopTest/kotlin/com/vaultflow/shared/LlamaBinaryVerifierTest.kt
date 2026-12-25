package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.LlamaBinaryManifest
import com.vaultflow.shared.brain.desk.LlamaBinaryState
import com.vaultflow.shared.brain.desk.LlamaBinaryVerifier
import com.vaultflow.shared.brain.desk.ModelInstaller
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** T21: llama-server.exe + every DLL next to it must match the pinned SHA-256 before any launch. */
class LlamaBinaryVerifierTest {
    private fun <T> withDir(block: (File) -> T): T {
        val d = createTempDirectory("vf-llama-bin-").toFile()
        try { return block(d) } finally { d.deleteRecursively() }
    }

    /** Synthetic folder: required files with synthetic bytes, manifest pinned to exactly those bytes. */
    private fun folder(dir: File): ModelManifest {
        val entries = (LlamaBinaryManifest.REQUIRED + "ggml-cuda.dll").map { name ->
            val f = File(dir, name).apply { writeBytes("synthetic $name".toByteArray()) }
            ModelManifestEntry("bin/$name", name, f.length(), ModelInstaller.sha256(f), "test")
        }
        return ModelManifest(entries)
    }

    @Test
    fun pinnedFolderVerifiesAndIsCachedUntilAFileChanges() = withDir { d ->
        val v = LlamaBinaryVerifier(folder(d))
        val exe = File(d, LlamaBinaryManifest.SERVER_EXE)
        val first = v.verify(exe)
        assertEquals(LlamaBinaryState.VERIFIED, first.state, first.detail)
        assertEquals(7, first.files)
        assertEquals(first, v.verify(exe), "cached")
        // Same-size tamper with a new mtime: re-hashed and refused.
        val impl = File(d, "llama-server-impl.dll")
        val bytes = impl.readBytes().also { it[0] = (it[0] + 1).toByte() }
        impl.writeBytes(bytes)
        impl.setLastModified(impl.lastModified() + 5_000)
        val tampered = v.verify(exe)
        assertEquals(LlamaBinaryState.HASH_MISMATCH, tampered.state)
        assertTrue(tampered.detail.startsWith("llama-server-impl.dll"))
        assertEquals("llama_binary_untrusted:hash_mismatch", tampered.code)
    }

    @Test
    fun swappedExeForeignDllMissingDllAndWrongNameAreRefused() = withDir { d ->
        val manifest = folder(d)
        val exe = File(d, LlamaBinaryManifest.SERVER_EXE)
        exe.writeBytes("evil server".toByteArray())
        assertTrue(LlamaBinaryVerifier(manifest).verify(exe).state in setOf(LlamaBinaryState.HASH_MISMATCH, LlamaBinaryState.SIZE_MISMATCH))
        withDir { d2 ->
            val m2 = folder(d2)
            File(d2, "version.dll").writeBytes("side-loaded".toByteArray())
            val s = LlamaBinaryVerifier(m2).verify(File(d2, LlamaBinaryManifest.SERVER_EXE))
            assertEquals(LlamaBinaryState.FOREIGN_DLL, s.state)
            assertTrue(s.detail.contains("version.dll"))
        }
        withDir { d3 ->
            val m3 = folder(d3)
            File(d3, "llama.dll").delete()
            assertEquals(LlamaBinaryState.MISSING, LlamaBinaryVerifier(m3).verify(File(d3, LlamaBinaryManifest.SERVER_EXE)).state)
            assertEquals(LlamaBinaryState.MISSING, LlamaBinaryVerifier(m3).verify(File(File(d3, "absent"), "llama-server.exe")).state)
            val renamed = File(d3, "server.exe").apply { writeText("x") }
            assertEquals(LlamaBinaryState.UNPINNED, LlamaBinaryVerifier(m3).verify(renamed).state)
        }
    }

    @Test
    fun bundledManifestIsFullyPinnedAndCoversTheRequiredFiles() {
        val m = LlamaBinaryManifest.bundled()
        assertTrue(m.models.isNotEmpty() && m.models.all { it.isPinned && it.size > 0 && it.id == "bin/${it.file}" })
        val files = m.models.map { it.file }.toSet()
        assertTrue(files.containsAll(LlamaBinaryManifest.REQUIRED + listOf("ggml-cuda.dll", "cudart64_13.dll")), files.toString())
    }

    /** Owner machine only: the bundled pins match the installed llama folder (skipped where it does not exist). */
    @Test
    fun bundledPinsMatchTheOwnersInstalledLlamaFolderWhenPresent() {
        val exe = File("C:\\Dev\\lifeos-models\\llama\\llama-server.exe")
        if (!exe.isFile) return
        val s = LlamaBinaryVerifier(LlamaBinaryManifest.bundled()).verify(exe)
        assertEquals(LlamaBinaryState.VERIFIED, s.state, s.detail)
        println("VF_T21 llama binaries verified files=${s.files} hash_ms=${s.hashMs}")
    }
}
