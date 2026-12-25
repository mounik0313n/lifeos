package com.vaultflow.shared.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519

class AgeFormatException(message: String) : Exception(message)

/** BIP-173 bech32 (not bech32m), without the 90-character limit, as used by age keys. */
object Bech32 {
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GEN = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    private fun polymod(values: IntArray): Int {
        var chk = 1
        for (v in values) {
            val b = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if (((b ushr i) and 1) == 1) chk = chk xor GEN[i]
        }
        return chk
    }

    private fun hrpExpand(hrp: String): IntArray =
        IntArray(hrp.length * 2 + 1).also { out ->
            hrp.forEachIndexed { i, c -> out[i] = c.code ushr 5; out[i + hrp.length + 1] = c.code and 31 }
            out[hrp.length] = 0
        }

    private fun convertBits(data: ByteArray, from: Int, to: Int, pad: Boolean): IntArray {
        var acc = 0
        var bits = 0
        val out = ArrayList<Int>()
        val maxv = (1 shl to) - 1
        for (b in data) {
            val v = b.toInt() and ((1 shl from) - 1)
            acc = (acc shl from) or v
            bits += from
            while (bits >= to) {
                bits -= to
                out += (acc ushr bits) and maxv
            }
        }
        if (pad) {
            if (bits > 0) out += (acc shl (to - bits)) and maxv
        } else if (bits >= from || ((acc shl (to - bits)) and maxv) != 0) {
            throw AgeFormatException("bech32: invalid padding")
        }
        return out.toIntArray()
    }

    fun encode(hrp: String, data: ByteArray): String {
        val values = convertBits(data, 8, 5, true)
        val chk = polymod(hrpExpand(hrp) + values + IntArray(6)) xor 1
        val sb = StringBuilder(hrp).append('1')
        for (v in values) sb.append(CHARSET[v])
        for (i in 0 until 6) sb.append(CHARSET[(chk ushr (5 * (5 - i))) and 31])
        return sb.toString()
    }

    fun decode(s: String): Pair<String, ByteArray> {
        if (s.lowercase() != s && s.uppercase() != s) throw AgeFormatException("bech32: mixed case")
        val lower = s.lowercase()
        val pos = lower.lastIndexOf('1')
        if (pos < 1 || pos + 7 > lower.length) throw AgeFormatException("bech32: bad separator")
        val hrp = lower.substring(0, pos)
        if (hrp.any { it.code < 33 || it.code > 126 }) throw AgeFormatException("bech32: bad hrp")
        val values = lower.substring(pos + 1).map { c ->
            val v = CHARSET.indexOf(c)
            if (v < 0) throw AgeFormatException("bech32: bad character")
            v
        }.toIntArray()
        if (polymod(hrpExpand(hrp) + values) != 1) throw AgeFormatException("bech32: bad checksum")
        val data5 = values.copyOfRange(0, values.size - 6)
        val bytes = convertBits(ByteArray(data5.size) { data5[it].toByte() }, 5, 8, false)
        return hrp to ByteArray(bytes.size) { bytes[it].toByte() }
    }
}

/** An age X25519 recipient (`age1…`). */
class AgeRecipient(val publicKey: ByteArray) {
    init {
        require(publicKey.size == 32) { "X25519 public key must be 32 bytes" }
    }

    fun encode(): String = Bech32.encode(HRP, publicKey)

    override fun toString(): String = encode()

    companion object {
        const val HRP = "age"

        fun parse(s: String): AgeRecipient {
            if (s != s.lowercase()) throw AgeFormatException("recipient must be lowercase")
            val (hrp, data) = Bech32.decode(s.trim())
            if (hrp != HRP || data.size != 32) throw AgeFormatException("not an age X25519 recipient")
            return AgeRecipient(data)
        }
    }
}

/** An age X25519 identity (`AGE-SECRET-KEY-1…`). The 32-byte secret is clamped by X25519 at use. */
class AgeIdentity(private val secret: ByteArray) {
    init {
        require(secret.size == 32) { "X25519 secret must be 32 bytes" }
    }

    val recipient: AgeRecipient by lazy {
        val pub = ByteArray(32)
        X25519.scalarMultBase(secret, 0, pub, 0)
        AgeRecipient(pub)
    }

    fun encode(): String = Bech32.encode(HRP, secret).uppercase()

    internal fun sharedSecret(share: ByteArray): ByteArray {
        val out = ByteArray(32)
        X25519.scalarMult(secret, 0, share, 0, out, 0)
        return out
    }

    /** age-keygen compatible identity file. */
    fun toIdentityFile(createdIso: String): String =
        "# created: $createdIso\n# public key: ${recipient.encode()}\n${encode()}\n"

    companion object {
        const val HRP = "age-secret-key-"

        fun generate(random: SecureRandom = SecureRandom()): AgeIdentity = AgeIdentity(ByteArray(32).also(random::nextBytes))

        fun parse(s: String): AgeIdentity {
            val t = s.trim()
            if (t != t.uppercase()) throw AgeFormatException("identity must be uppercase")
            val (hrp, data) = Bech32.decode(t)
            if (hrp != HRP || data.size != 32) throw AgeFormatException("not an age X25519 identity")
            return AgeIdentity(data)
        }

        /** Parses an identity file: `#` comments and blank lines ignored, every other line one identity. */
        fun parseFile(text: String): List<AgeIdentity> {
            val out = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map(::parse)
            if (out.isEmpty()) throw AgeFormatException("no identities in file")
            return out
        }
    }
}

/**
 * age v1 (C2SP age spec, https://c2sp.org/age) with X25519 recipients only, on BouncyCastle:
 * header `age-encryption.org/v1`, one `-> X25519 <share>` stanza per recipient (ChaCha20-Poly1305 wrap
 * of a 16-byte file key under HKDF-SHA256(shared, share‖pub, "age-encryption.org/v1/X25519")), a header
 * HMAC-SHA256 under HKDF(file key, "", "header"), then a 16-byte nonce and the STREAM payload:
 * 64 KiB ChaCha20-Poly1305 chunks under HKDF(file key, nonce, "payload") with an 11-byte big-endian
 * counter + last-chunk flag nonce. Unknown stanza types are ignored (grease); truncation, trailing data,
 * non-canonical base64 and a bad MAC are refused.
 */
object AgeV1 {
    const val VERSION_LINE = "age-encryption.org/v1"
    const val X25519_TYPE = "X25519"
    private const val X25519_INFO = "age-encryption.org/v1/X25519"
    const val CHUNK = 64 * 1024
    private const val TAG = 16
    private const val FILE_KEY = 16
    private const val MAX_LINE = 4096
    private const val MAX_STANZAS = 64
    private val b64enc = Base64.getEncoder().withoutPadding()
    private val b64dec = Base64.getDecoder()

    class Stanza(val type: String, val args: List<String>, val body: ByteArray)

    class Header(val stanzas: List<Stanza>, val mac: ByteArray, /** bytes up to and including `---` */ val macInput: ByteArray)

    fun encrypt(
        recipients: List<AgeRecipient>,
        input: InputStream,
        output: OutputStream,
        random: SecureRandom = SecureRandom(),
        /** Extra unknown-type stanzas (grease) a reader must ignore; tests only. */
        grease: List<Stanza> = emptyList(),
    ) {
        require(recipients.isNotEmpty()) { "at least one recipient" }
        val fileKey = ByteArray(FILE_KEY).also(random::nextBytes)
        val stanzas = grease + recipients.map { wrap(it, fileKey, random) }
        val macInput = encodeHeaderNoMac(stanzas)
        val mac = hmac(hkdf(fileKey, ByteArray(0), "header", 32), macInput)
        output.write(macInput)
        output.write((" " + b64enc.encodeToString(mac) + "\n").toByteArray(Charsets.US_ASCII))
        val nonce = ByteArray(16).also(random::nextBytes)
        output.write(nonce)
        val payloadKey = hkdf(fileKey, nonce, "payload", 32)
        val src = PushbackInputStream(input, 1)
        var counter = 0L
        val buf = ByteArray(CHUNK)
        while (true) {
            val n = readFully(src, buf, CHUNK)
            val last = if (n < CHUNK) true else src.read().let { b -> if (b < 0) true else { src.unread(b); false } }
            output.write(seal(payloadKey, counter, last, buf, n))
            counter++
            if (last) break
        }
        output.flush()
    }

    /** Decrypts with the first identity whose X25519 stanza unwraps. Throws [AgeFormatException] on any failure. */
    fun decrypt(identities: List<AgeIdentity>, input: InputStream, output: OutputStream) {
        val src = PushbackInputStream(input, 1)
        val header = parseHeader(src)
        val fileKey = unwrap(header, identities) ?: throw AgeFormatException("no identity matched any recipient")
        val expected = hmac(hkdf(fileKey, ByteArray(0), "header", 32), header.macInput)
        if (!MessageDigest.isEqual(expected, header.mac)) throw AgeFormatException("header MAC mismatch")
        val nonce = ByteArray(16)
        if (readFully(src, nonce, 16) != 16) throw AgeFormatException("truncated payload nonce")
        val payloadKey = hkdf(fileKey, nonce, "payload", 32)
        val buf = ByteArray(CHUNK + TAG)
        var counter = 0L
        while (true) {
            val n = readFully(src, buf, CHUNK + TAG)
            val last = if (n < CHUNK + TAG) true else src.read().let { b -> if (b < 0) true else { src.unread(b); false } }
            if (n < TAG) throw AgeFormatException("truncated chunk")
            if (last && n == TAG && counter > 0) throw AgeFormatException("empty final chunk")
            val plain = open(payloadKey, counter, last, buf, n) ?: throw AgeFormatException("payload chunk $counter failed authentication")
            output.write(plain)
            counter++
            if (last) break
        }
        output.flush()
    }

    /** Header bytes from the version line through the `---` mark (the HMAC input). */
    fun encodeHeaderNoMac(stanzas: List<Stanza>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("$VERSION_LINE\n".toByteArray(Charsets.US_ASCII))
        for (s in stanzas) {
            require(s.args.all { a -> a.isNotEmpty() && a.all { it.code in 0x21..0x7E } }) { "bad stanza arg" }
            out.write(("-> " + (listOf(s.type) + s.args).joinToString(" ") + "\n").toByteArray(Charsets.US_ASCII))
            val b = b64enc.encodeToString(s.body)
            var i = 0
            while (b.length - i >= 64) {
                out.write((b.substring(i, i + 64) + "\n").toByteArray(Charsets.US_ASCII))
                i += 64
            }
            out.write((b.substring(i) + "\n").toByteArray(Charsets.US_ASCII))
        }
        out.write("---".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    fun parseHeader(src: PushbackInputStream): Header {
        val macInput = ByteArrayOutputStream()
        fun line(): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val b = src.read()
                if (b < 0) throw AgeFormatException("truncated header")
                if (b == '\n'.code) break
                if (b < 0x20 || b > 0x7E) throw AgeFormatException("non-printable header byte")
                bytes.write(b)
                if (bytes.size() > MAX_LINE) throw AgeFormatException("header line too long")
            }
            return bytes.toString(Charsets.US_ASCII)
        }
        val version = line()
        if (version != VERSION_LINE) throw AgeFormatException("unsupported version line")
        macInput.write("$version\n".toByteArray(Charsets.US_ASCII))
        val stanzas = mutableListOf<Stanza>()
        while (true) {
            val l = line()
            if (l.startsWith("--- ")) {
                macInput.write("---".toByteArray(Charsets.US_ASCII))
                val mac = decodeB64(l.substring(4))
                if (mac.size != 32) throw AgeFormatException("bad MAC length")
                return Header(stanzas, mac, macInput.toByteArray())
            }
            if (!l.startsWith("-> ")) throw AgeFormatException("expected stanza or MAC line")
            macInput.write("$l\n".toByteArray(Charsets.US_ASCII))
            val parts = l.substring(3).split(' ')
            if (parts.isEmpty() || parts.any { it.isEmpty() }) throw AgeFormatException("bad stanza arguments")
            val body = ByteArrayOutputStream()
            while (true) {
                val bl = line()
                macInput.write("$bl\n".toByteArray(Charsets.US_ASCII))
                if (bl.length > 64) throw AgeFormatException("stanza body line too long")
                body.write(decodeB64(bl))
                if (bl.length < 64) break
            }
            stanzas += Stanza(parts[0], parts.drop(1), body.toByteArray())
            if (stanzas.size > MAX_STANZAS) throw AgeFormatException("too many stanzas")
        }
    }

    private fun decodeB64(s: String): ByteArray {
        if (s.isEmpty()) return ByteArray(0)
        if (s.contains('=') || s.any { !(it.isLetterOrDigit() && it.code < 128) && it != '+' && it != '/' }) {
            throw AgeFormatException("bad base64")
        }
        val out = try {
            b64dec.decode(s)
        } catch (e: IllegalArgumentException) {
            throw AgeFormatException("bad base64")
        }
        if (b64enc.encodeToString(out) != s) throw AgeFormatException("non-canonical base64")
        return out
    }

    private fun wrap(r: AgeRecipient, fileKey: ByteArray, random: SecureRandom): Stanza {
        val eph = ByteArray(32).also(random::nextBytes)
        val share = ByteArray(32).also { X25519.scalarMultBase(eph, 0, it, 0) }
        val shared = ByteArray(32).also { X25519.scalarMult(eph, 0, r.publicKey, 0, it, 0) }
        if (shared.all { it == 0.toByte() }) throw AgeFormatException("low-order recipient key")
        val wrapKey = hkdf(shared, share + r.publicKey, X25519_INFO, 32)
        val body = aead(true, wrapKey, ByteArray(12), fileKey, fileKey.size) ?: error("wrap failed")
        return Stanza(X25519_TYPE, listOf(b64enc.encodeToString(share)), body)
    }

    private fun unwrap(header: Header, identities: List<AgeIdentity>): ByteArray? {
        for (s in header.stanzas) {
            if (s.type != X25519_TYPE) continue // unknown / grease stanzas are ignored
            if (s.args.size != 1) throw AgeFormatException("malformed X25519 stanza")
            val share = decodeB64(s.args[0])
            if (share.size != 32 || s.body.size != FILE_KEY + TAG) throw AgeFormatException("malformed X25519 stanza")
            for (id in identities) {
                val shared = id.sharedSecret(share)
                if (shared.all { it == 0.toByte() }) throw AgeFormatException("low-order X25519 share")
                val wrapKey = hkdf(shared, share + id.recipient.publicKey, X25519_INFO, 32)
                val key = aead(false, wrapKey, ByteArray(12), s.body, s.body.size)
                if (key != null) return key
            }
        }
        return null
    }

    private fun chunkNonce(counter: Long, last: Boolean): ByteArray {
        val n = ByteArray(12)
        var c = counter
        for (i in 10 downTo 3) {
            n[i] = (c and 0xFF).toByte()
            c = c ushr 8
        }
        n[11] = if (last) 1 else 0
        return n
    }

    private fun seal(key: ByteArray, counter: Long, last: Boolean, buf: ByteArray, n: Int): ByteArray =
        aead(true, key, chunkNonce(counter, last), buf, n) ?: error("seal failed")

    private fun open(key: ByteArray, counter: Long, last: Boolean, buf: ByteArray, n: Int): ByteArray? =
        aead(false, key, chunkNonce(counter, last), buf, n)

    private fun aead(encrypt: Boolean, key: ByteArray, nonce: ByteArray, input: ByteArray, len: Int): ByteArray? {
        val c = ChaCha20Poly1305()
        c.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce))
        val out = ByteArray(c.getOutputSize(len))
        return try {
            var o = c.processBytes(input, 0, len, out, 0)
            o += c.doFinal(out, o)
            if (o == out.size) out else out.copyOf(o)
        } catch (e: InvalidCipherTextException) {
            null
        }
    }

    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, len: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info.toByteArray(Charsets.US_ASCII)))
        return ByteArray(len).also { g.generateBytes(it, 0, len) }
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = HMac(SHA256Digest())
        m.init(KeyParameter(key))
        m.update(data, 0, data.size)
        return ByteArray(32).also { m.doFinal(it, 0) }
    }

    private fun readFully(src: InputStream, buf: ByteArray, len: Int): Int {
        var off = 0
        while (off < len) {
            val r = src.read(buf, off, len - off)
            if (r < 0) break
            off += r
        }
        return off
    }
}
