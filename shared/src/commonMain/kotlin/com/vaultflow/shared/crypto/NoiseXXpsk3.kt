package com.vaultflow.shared.crypto

/**
 * Platform crypto backend for `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`.
 * Uses vetted BouncyCastle primitives on Android and Desk JVM.
 */
interface NoiseCrypto {
    fun x25519PublicKey(privateKey: ByteArray): ByteArray
    fun x25519Dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray
    fun blake2s(data: ByteArray): ByteArray
    fun aeadEncrypt(key: ByteArray, nonce64: Long, ad: ByteArray, plaintext: ByteArray): ByteArray
    fun aeadDecrypt(key: ByteArray, nonce64: Long, ad: ByteArray, ciphertext: ByteArray): ByteArray
}

expect fun platformNoiseCrypto(): NoiseCrypto

data class NoiseKeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
)

class NoiseCipherState(
    private val crypto: NoiseCrypto,
) {
    private var key: ByteArray? = null
    private var nonce: Long = 0L

    fun hasKey(): Boolean = key != null

    fun initializeKey(newKey: ByteArray?) {
        key = newKey?.copyOf()
        nonce = 0L
    }

    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext.copyOf()
        val ct = crypto.aeadEncrypt(k, nonce, ad, plaintext)
        nonce++
        return ct
    }

    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext.copyOf()
        val pt = crypto.aeadDecrypt(k, nonce, ad, ciphertext)
        nonce++
        return pt
    }
}

class NoiseSymmetricState(
    private val crypto: NoiseCrypto,
    protocolName: String,
) {
    var h: ByteArray
        private set
    private var ck: ByteArray
    private val cipher = NoiseCipherState(crypto)

    init {
        val nameBytes = protocolName.encodeToByteArray()
        h = if (nameBytes.size <= 32) {
            nameBytes.copyOf(32)
        } else {
            crypto.blake2s(nameBytes)
        }
        ck = h.copyOf()
    }

    fun mixKey(ikm: ByteArray) {
        val out = hkdf2(ck, ikm)
        ck = out.first
        cipher.initializeKey(out.second)
    }

    fun mixHash(data: ByteArray) {
        h = crypto.blake2s(h + data)
    }

    fun mixKeyAndHash(ikm: ByteArray) {
        val out = hkdf3(ck, ikm)
        ck = out.first
        mixHash(out.second)
        cipher.initializeKey(out.third)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(h, plaintext)
        mixHash(ct)
        return ct
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        val c1 = NoiseCipherState(crypto).apply { initializeKey(k1) }
        val c2 = NoiseCipherState(crypto).apply { initializeKey(k2) }
        return c1 to c2
    }

    private fun hmacBlake2s(key: ByteArray, data: ByteArray): ByteArray {
        val blockSize = 64
        val k = if (key.size > blockSize) crypto.blake2s(key).copyOf(blockSize) else key.copyOf(blockSize)
        val ipad = ByteArray(blockSize) { i -> (k[i].toInt() xor 0x36).toByte() }
        val opad = ByteArray(blockSize) { i -> (k[i].toInt() xor 0x5c).toByte() }
        val inner = crypto.blake2s(ipad + data)
        return crypto.blake2s(opad + inner)
    }

    private fun hkdf2(chainingKey: ByteArray, inputKeyMaterial: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacBlake2s(chainingKey, inputKeyMaterial)
        val out1 = hmacBlake2s(tempKey, byteArrayOf(0x01))
        val out2 = hmacBlake2s(tempKey, out1 + byteArrayOf(0x02))
        return out1 to out2
    }

    private fun hkdf3(chainingKey: ByteArray, inputKeyMaterial: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val tempKey = hmacBlake2s(chainingKey, inputKeyMaterial)
        val out1 = hmacBlake2s(tempKey, byteArrayOf(0x01))
        val out2 = hmacBlake2s(tempKey, out1 + byteArrayOf(0x02))
        val out3 = hmacBlake2s(tempKey, out2 + byteArrayOf(0x03))
        return Triple(out1, out2, out3)
    }
}

/** Responder had no PSK for the initiator's static key (unpaired / unpaired-since / no pairing offer). */
class NoisePeerRefusedException : Exception("no PSK for this peer")

data class NoiseTransport(
    val sendCipher: NoiseCipherState,
    val recvCipher: NoiseCipherState,
    val handshakeHash: ByteArray,
    val remoteStaticPublicKey: ByteArray,
)

/**
 * Exact Noise Protocol Framework rev. 34 handshake for `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`:
 *   -> e
 *   <- e, ee, s, es
 *   -> s, se, psk
 *
 * Includes mandatory PSK modifier rule (section 9.2): `mixKey(e.pub)` after every `e` token.
 */
class NoiseXXpsk3Handshake(
    private val crypto: NoiseCrypto = platformNoiseCrypto(),
    private val initiator: Boolean,
    prologue: ByteArray,
    private val localStatic: NoiseKeyPair,
    private val localEphemeral: NoiseKeyPair,
    private val psk: ByteArray?,
    /**
     * Responder only (Slice 7b): picks the PSK from the initiator's static key, which `psk3` reveals
     * (encrypted) in message 2 before the PSK is mixed. Null result = unknown peer -> handshake refused.
     */
    private val pskLookup: ((remoteStaticPublicKey: ByteArray) -> ByteArray?)? = null,
) {
    private val sym = NoiseSymmetricState(crypto, PROTOCOL_NAME)
    private var remoteEphemeralPub: ByteArray? = null
    private var remoteStaticPub: ByteArray? = null
    private var messageIndex: Int = 0

    init {
        require(psk != null || (pskLookup != null && !initiator)) { "Noise PSK (or a responder pskLookup) required" }
        require(psk == null || psk.size == 32) { "Noise PSK must be 32 bytes" }
        sym.mixHash(prologue)
    }

    fun writeMessage(payload: ByteArray): ByteArray {
        val out = when (messageIndex) {
            0 -> {
                check(initiator) { "Only initiator sends message 0" }
                val ePub = localEphemeral.publicKey
                sym.mixHash(ePub)
                sym.mixKey(ePub) // PSK modifier rule
                ePub + sym.encryptAndHash(payload)
            }
            1 -> {
                check(!initiator) { "Only responder sends message 1" }
                val ePub = localEphemeral.publicKey
                sym.mixHash(ePub)
                sym.mixKey(ePub) // PSK modifier rule
                val re = checkNotNull(remoteEphemeralPub)
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, re))
                val sEnc = sym.encryptAndHash(localStatic.publicKey)
                sym.mixKey(crypto.x25519Dh(localStatic.privateKey, re))
                ePub + sEnc + sym.encryptAndHash(payload)
            }
            2 -> {
                check(initiator) { "Only initiator sends message 2" }
                val re = checkNotNull(remoteEphemeralPub)
                val sEnc = sym.encryptAndHash(localStatic.publicKey)
                sym.mixKey(crypto.x25519Dh(localStatic.privateKey, re))
                sym.mixKeyAndHash(checkNotNull(psk))
                sEnc + sym.encryptAndHash(payload)
            }
            else -> error("Handshake already complete")
        }
        messageIndex++
        return out
    }

    fun readMessage(message: ByteArray): ByteArray {
        val payload = when (messageIndex) {
            0 -> {
                check(!initiator) { "Only responder reads message 0" }
                val re = message.copyOfRange(0, 32)
                remoteEphemeralPub = re
                sym.mixHash(re)
                sym.mixKey(re) // PSK modifier rule
                sym.decryptAndHash(message.copyOfRange(32, message.size))
            }
            1 -> {
                check(initiator) { "Only initiator reads message 1" }
                val re = message.copyOfRange(0, 32)
                remoteEphemeralPub = re
                sym.mixHash(re)
                sym.mixKey(re) // PSK modifier rule
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, re))
                val rs = sym.decryptAndHash(message.copyOfRange(32, 80))
                remoteStaticPub = rs
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, rs))
                sym.decryptAndHash(message.copyOfRange(80, message.size))
            }
            2 -> {
                check(!initiator) { "Only responder reads message 2" }
                val rs = sym.decryptAndHash(message.copyOfRange(0, 48))
                remoteStaticPub = rs
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, rs))
                val chosen = psk ?: pskLookup?.invoke(rs) ?: throw NoisePeerRefusedException()
                require(chosen.size == 32) { "Noise PSK must be 32 bytes" }
                sym.mixKeyAndHash(chosen)
                sym.decryptAndHash(message.copyOfRange(48, message.size))
            }
            else -> error("Handshake already complete")
        }
        messageIndex++
        return payload
    }

    fun split(): NoiseTransport {
        check(messageIndex == 3) { "Handshake not finished (step=$messageIndex)" }
        val (c1, c2) = sym.split()
        val rs = checkNotNull(remoteStaticPub)
        return if (initiator) {
            NoiseTransport(sendCipher = c1, recvCipher = c2, handshakeHash = sym.h.copyOf(), remoteStaticPublicKey = rs)
        } else {
            NoiseTransport(sendCipher = c2, recvCipher = c1, handshakeHash = sym.h.copyOf(), remoteStaticPublicKey = rs)
        }
    }

    companion object {
        const val PROTOCOL_NAME = "Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s"
    }
}
