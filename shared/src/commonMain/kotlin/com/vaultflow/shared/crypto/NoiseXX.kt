package com.vaultflow.shared.crypto

/**
 * Noise Protocol Framework rev. 34 handshake `Noise_XX_25519_ChaChaPoly_BLAKE2s` (no PSK), used ONLY for
 * 6-digit numeric-comparison pairing (owner decision 2026-12-26, ARCHITECTURE §9):
 *   -> e
 *   <- e, ee, s, es
 *   -> s, se
 * Both static keys are exchanged and authenticated by the short authentication string the owner compares
 * on both screens ([com.vaultflow.shared.sync.SasPairing]); every later session keeps `XXpsk3` with the
 * random 32-byte PSK exchanged inside this channel. Same primitives as [NoiseXXpsk3Handshake].
 */
class NoiseXXHandshake(
    private val crypto: NoiseCrypto = platformNoiseCrypto(),
    private val initiator: Boolean,
    prologue: ByteArray,
    private val localStatic: NoiseKeyPair,
    private val localEphemeral: NoiseKeyPair,
) {
    private val sym = NoiseSymmetricState(crypto, PROTOCOL_NAME)
    private var remoteEphemeralPub: ByteArray? = null
    private var remoteStaticPub: ByteArray? = null
    private var messageIndex: Int = 0

    init {
        sym.mixHash(prologue)
    }

    fun writeMessage(payload: ByteArray): ByteArray {
        val out = when (messageIndex) {
            0 -> {
                check(initiator) { "Only initiator sends message 0" }
                val ePub = localEphemeral.publicKey
                sym.mixHash(ePub)
                ePub + sym.encryptAndHash(payload)
            }
            1 -> {
                check(!initiator) { "Only responder sends message 1" }
                val ePub = localEphemeral.publicKey
                sym.mixHash(ePub)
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
                require(message.size >= 32) { "short Noise message" }
                val re = message.copyOfRange(0, 32)
                remoteEphemeralPub = re
                sym.mixHash(re)
                sym.decryptAndHash(message.copyOfRange(32, message.size))
            }
            1 -> {
                check(initiator) { "Only initiator reads message 1" }
                require(message.size >= 80) { "short Noise message" }
                val re = message.copyOfRange(0, 32)
                remoteEphemeralPub = re
                sym.mixHash(re)
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, re))
                val rs = sym.decryptAndHash(message.copyOfRange(32, 80))
                remoteStaticPub = rs
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, rs))
                sym.decryptAndHash(message.copyOfRange(80, message.size))
            }
            2 -> {
                check(!initiator) { "Only responder reads message 2" }
                require(message.size >= 48) { "short Noise message" }
                val rs = sym.decryptAndHash(message.copyOfRange(0, 48))
                remoteStaticPub = rs
                sym.mixKey(crypto.x25519Dh(localEphemeral.privateKey, rs))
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
        const val PROTOCOL_NAME = "Noise_XX_25519_ChaChaPoly_BLAKE2s"
    }
}
