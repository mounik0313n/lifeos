package com.vaultflow.shared

import com.vaultflow.shared.backup.AgeIdentity
import com.vaultflow.shared.backup.AgeV1
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.Assume.assumeTrue

/**
 * Interop with the official age CLI (tests only; the app never runs it). Skipped unless `VF_AGE_CLI`
 * points at `age(.exe)`; `age-keygen` is looked up next to it.
 *   1. ours encrypt → `age -d -i <identity> -o <out> <in>`
 *   2. `age -r <recipient> -o <out> <in>` → ours decrypt
 *   3. `age-keygen -pq=false -o <key>` → our parser → ours encrypt → `age -d -i <key>`; `age-keygen -y <our identity>`
 * Note: age v1.4 `age-keygen` defaults to post-quantum hybrid keys; VaultFlow uses classic X25519 (`-pq=false`).
 */
class AgeCliInteropTest {
    private val cli: File? = System.getenv("VF_AGE_CLI")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }

    private fun run(vararg cmd: String): String {
        println("AgeCliInteropTest$ " + cmd.joinToString(" "))
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor(60, TimeUnit.SECONDS)) { "timeout" }
        assertEquals(0, p.exitValue(), "exit code; output: $out")
        return out
    }

    @Test
    fun ourEncryptDecryptsWithAgeCliAndBack() {
        assumeTrue("VF_AGE_CLI not set: age CLI interop skipped", cli != null)
        val age = cli!!
        val dir = Files.createTempDirectory("vf-age-interop").toFile()
        try {
            val random = SecureRandom()
            val id = AgeIdentity.generate(random)
            val idFile = File(dir, "identity.txt").apply { writeText(id.toIdentityFile("2026-12-25T00:00:00Z")) }
            for (size in listOf(0, 1, 70_000, 3 * AgeV1.CHUNK)) {
                val plain = Random(size).nextBytes(size)
                // 1. ours → age CLI
                val ours = File(dir, "ours-$size.age")
                ours.outputStream().use { AgeV1.encrypt(listOf(id.recipient), plain.inputStream(), it, random) }
                val out1 = File(dir, "out1-$size.bin")
                run(age.absolutePath, "-d", "-i", idFile.absolutePath, "-o", out1.absolutePath, ours.absolutePath)
                assertContentEquals(plain, out1.readBytes(), "age -d of ours ($size)")
                // 2. age CLI → ours
                val inFile = File(dir, "plain-$size.bin").apply { writeBytes(plain) }
                val theirs = File(dir, "theirs-$size.age")
                run(age.absolutePath, "-r", id.recipient.encode(), "-o", theirs.absolutePath, inFile.absolutePath)
                val out2 = java.io.ByteArrayOutputStream()
                theirs.inputStream().use { AgeV1.decrypt(listOf(id), it, out2) }
                assertContentEquals(plain, out2.toByteArray(), "ours decrypt of age -r ($size)")
            }
            // 3. age-keygen identity file parsed by us.
            val keygen = File(age.parentFile, if (age.name.endsWith(".exe")) "age-keygen.exe" else "age-keygen")
            if (keygen.isFile) {
                val keyFile = File(dir, "keygen.txt")
                run(keygen.absolutePath, "-pq=false", "-o", keyFile.absolutePath)
                // age-keygen -y derives the recipient of OUR identity file.
                val derived = run(keygen.absolutePath, "-y", idFile.absolutePath).lines().map { it.trim() }.first { it.startsWith("age1") }
                assertEquals(id.recipient.encode(), derived, "age-keygen -y on our identity")
                val theirId = AgeIdentity.parseFile(keyFile.readText()).single()
                val pubLine = keyFile.readLines().first { it.startsWith("# public key: ") }.removePrefix("# public key: ")
                assertEquals(pubLine, theirId.recipient.encode(), "our X25519 derivation matches age-keygen")
                val c = File(dir, "kg.age")
                c.outputStream().use { AgeV1.encrypt(listOf(theirId.recipient), "keygen".byteInputStream(), it, random) }
                val o = File(dir, "kg.out")
                run(age.absolutePath, "-d", "-i", keyFile.absolutePath, "-o", o.absolutePath, c.absolutePath)
                assertEquals("keygen", o.readText())
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
