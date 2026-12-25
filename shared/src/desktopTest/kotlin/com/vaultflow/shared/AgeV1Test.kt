package com.vaultflow.shared

import com.vaultflow.shared.backup.AgeFormatException
import com.vaultflow.shared.backup.AgeIdentity
import com.vaultflow.shared.backup.AgeRecipient
import com.vaultflow.shared.backup.AgeV1
import com.vaultflow.shared.backup.Bech32
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PushbackInputStream
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** age v1 (C2SP) X25519 implementation: round-trip, tamper / truncation / wrong-key refusal, header grammar. */
class AgeV1Test {
    private val random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(20261225L) }
    private val id = AgeIdentity.generate(random)

    private fun enc(plain: ByteArray, to: List<AgeRecipient> = listOf(id.recipient)): ByteArray =
        ByteArrayOutputStream().also { AgeV1.encrypt(to, ByteArrayInputStream(plain), it, random) }.toByteArray()

    private fun dec(cipher: ByteArray, ids: List<AgeIdentity> = listOf(id)): ByteArray =
        ByteArrayOutputStream().also { AgeV1.decrypt(ids, ByteArrayInputStream(cipher), it) }.toByteArray()

    private fun headerLength(cipher: ByteArray): Int {
        val s = String(cipher, Charsets.ISO_8859_1)
        val i = s.indexOf("\n--- ")
        return s.indexOf('\n', i + 1) + 1
    }

    @Test
    fun roundTripAcrossChunkBoundaries() {
        val sizes = listOf(0, 1, 100, AgeV1.CHUNK - 1, AgeV1.CHUNK, AgeV1.CHUNK + 1, 2 * AgeV1.CHUNK, 3 * AgeV1.CHUNK + 777)
        for (n in sizes) {
            val plain = Random(n).nextBytes(n)
            val c = enc(plain)
            assertContentEquals(plain, dec(c), "size $n")
            val chunks = if (n == 0) 1 else (n + AgeV1.CHUNK - 1) / AgeV1.CHUNK
            assertEquals(headerLength(c) + 16 + n + 16 * chunks, c.size, "ciphertext size for $n")
        }
    }

    @Test
    fun multipleRecipientsEachDecrypt() {
        val other = AgeIdentity.generate(random)
        val c = enc("hello".encodeToByteArray(), listOf(other.recipient, id.recipient))
        assertEquals("hello", dec(c, listOf(id)).decodeToString())
        assertEquals("hello", dec(c, listOf(other)).decodeToString())
    }

    @Test
    fun wrongIdentityIsRefused() {
        val c = enc("secret".encodeToByteArray())
        val e = assertFailsWith<AgeFormatException> { dec(c, listOf(AgeIdentity.generate(random))) }
        assertTrue(e.message!!.contains("no identity"))
    }

    @Test
    fun flippedHeaderByteIsRefused() {
        val c = enc(Random(1).nextBytes(5000))
        val hl = headerLength(c)
        for (pos in listOf(0, 10, 25, hl - 30, hl - 5)) {
            val t = c.copyOf()
            t[pos] = (t[pos].toInt() xor 0x01).toByte()
            assertFailsWith<AgeFormatException>("flip at $pos") { dec(t) }
        }
    }

    @Test
    fun flippedPayloadByteIsRefused() {
        val c = enc(Random(2).nextBytes(3 * AgeV1.CHUNK))
        val hl = headerLength(c)
        for (pos in listOf(hl, hl + 15, hl + 16, hl + 16 + AgeV1.CHUNK + 3, c.size - 1)) {
            val t = c.copyOf()
            t[pos] = (t[pos].toInt() xor 0x80).toByte()
            assertFailsWith<AgeFormatException>("flip at $pos") { dec(t) }
        }
    }

    @Test
    fun truncatedOrExtendedPayloadIsRefused() {
        val c = enc(Random(3).nextBytes(2 * AgeV1.CHUNK + 10))
        assertFailsWith<AgeFormatException>("truncated last chunk") { dec(c.copyOf(c.size - 5)) }
        assertFailsWith<AgeFormatException>("last chunk dropped") { dec(c.copyOf(c.size - (10 + 16))) }
        assertFailsWith<AgeFormatException>("trailing data") { dec(c + byteArrayOf(0)) }
        assertFailsWith<AgeFormatException>("header only") { dec(c.copyOf(headerLength(c))) }
        // Exactly one full chunk: dropping nothing works, but cutting a whole final chunk must fail.
        val full = enc(Random(4).nextBytes(2 * AgeV1.CHUNK))
        assertFailsWith<AgeFormatException>("full final chunk removed") { dec(full.copyOf(full.size - (AgeV1.CHUNK + 16))) }
    }

    @Test
    fun headerGrammarEncodeDecode() {
        val bodies = listOf(ByteArray(0), ByteArray(32) { it.toByte() }, ByteArray(48) { 7 }, ByteArray(100) { 3 })
        val stanzas = bodies.mapIndexed { i, b -> AgeV1.Stanza("grease-$i", listOf("a$i", "b+/="), b) }
        val text = AgeV1.encodeHeaderNoMac(stanzas)
        val s = text.decodeToString()
        assertTrue(s.startsWith("age-encryption.org/v1\n-> grease-0 a0 b+/=\n\n"), s)
        // 48-byte body = 64 base64 chars → a full line followed by an EMPTY final line.
        val lines = s.lines()
        val i48 = lines.indexOf("-> grease-2 a2 b+/=")
        assertEquals(64, lines[i48 + 1].length)
        assertEquals("", lines[i48 + 2])
        assertTrue(s.endsWith("\n---"))
        val withMac = text + (" " + java.util.Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32)) + "\n").encodeToByteArray()
        val parsed = AgeV1.parseHeader(PushbackInputStream(ByteArrayInputStream(withMac), 1))
        assertEquals(stanzas.map { it.type to it.args }, parsed.stanzas.map { it.type to it.args })
        for ((a, b) in stanzas.zip(parsed.stanzas)) assertContentEquals(a.body, b.body)
        assertContentEquals(text, parsed.macInput)
    }

    @Test
    fun malformedHeadersAreRefused() {
        val good = enc("x".encodeToByteArray())
        val s = String(good, Charsets.ISO_8859_1)
        fun bad(t: String) = assertFailsWith<AgeFormatException>(t.take(60)) { dec(t.toByteArray(Charsets.ISO_8859_1)) }
        bad(s.replace("age-encryption.org/v1", "age-encryption.org/v2"))
        bad(s.replaceFirst("-> X25519 ", "-> X25519  ")) // empty argument
        bad(s.replaceFirst("\n--- ", "\n---  ")) // bad MAC encoding
        // Non-canonical base64 (padding) in the share.
        val share = Regex("-> X25519 (\\S+)").find(s)!!.groupValues[1]
        bad(s.replace(share, "$share="))
    }

    @Test
    fun unknownStanzasAreIgnoredButMacStillCovered() {
        val greased = ByteArrayOutputStream().also {
            AgeV1.encrypt(
                listOf(id.recipient), ByteArrayInputStream("grease".encodeToByteArray()), it, random,
                grease = listOf(AgeV1.Stanza("x-grease", listOf("1", "two"), ByteArray(40) { 9 })),
            )
        }.toByteArray()
        assertTrue(String(greased, Charsets.ISO_8859_1).contains("-> x-grease 1 two\n"))
        assertEquals("grease", dec(greased).decodeToString())
        val fileKeyHolder = enc("grease".encodeToByteArray())
        val s = String(fileKeyHolder, Charsets.ISO_8859_1)
        // Inserting a stanza changes the MAC input → must be refused (header is authenticated).
        val injected = s.replaceFirst("\n-> X25519", "\n-> grease x\n\n-> X25519")
        assertFailsWith<AgeFormatException> { dec(injected.toByteArray(Charsets.ISO_8859_1)) }
    }

    @Test
    fun bech32KeysRoundTrip() {
        val r = id.recipient.encode()
        assertTrue(r.startsWith("age1") && r == r.lowercase())
        assertContentEquals(id.recipient.publicKey, AgeRecipient.parse(r).publicKey)
        val k = id.encode()
        assertTrue(k.startsWith("AGE-SECRET-KEY-1") && k == k.uppercase())
        assertEquals(r, AgeIdentity.parse(k).recipient.encode())
        val file = id.toIdentityFile("2026-12-25T00:00:00Z")
        assertEquals(r, AgeIdentity.parseFile(file).single().recipient.encode())
        assertFailsWith<AgeFormatException> { AgeRecipient.parse(r.dropLast(1) + if (r.last() == 'q') 'p' else 'q') }
        assertFailsWith<AgeFormatException> { Bech32.decode("age1MixedCase") }
        // BIP-173 valid test vector.
        assertEquals("a", Bech32.decode("A12UEL5L").first)
    }
}
