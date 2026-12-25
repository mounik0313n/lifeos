package com.vaultflow.shared.crypto

import org.bouncycastle.crypto.digests.Blake2sDigest
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519

private class AndroidNoiseCrypto : NoiseCrypto {
    override fun x25519PublicKey(privateKey: ByteArray): ByteArray {
        val pub = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMultBase(privateKey, 0, pub, 0)
        return pub
    }

    override fun x25519Dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        val out = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMult(privateKey, 0, peerPublicKey, 0, out, 0)
        return out
    }

    override fun blake2s(data: ByteArray): ByteArray {
        val digest = Blake2sDigest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    override fun aeadEncrypt(key: ByteArray, nonce64: Long, ad: ByteArray, plaintext: ByteArray): ByteArray =
        runAead(encrypt = true, key, nonce64, ad, plaintext)

    override fun aeadDecrypt(key: ByteArray, nonce64: Long, ad: ByteArray, ciphertext: ByteArray): ByteArray =
        runAead(encrypt = false, key, nonce64, ad, ciphertext)

    private fun runAead(encrypt: Boolean, key: ByteArray, nonce64: Long, ad: ByteArray, input: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        var n = nonce64
        for (i in 0 until 8) {
            nonce[4 + i] = (n and 0xFFL).toByte()
            n = n ushr 8
        }
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce, ad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        val len = cipher.processBytes(input, 0, input.size, out, 0)
        val total = len + cipher.doFinal(out, len)
        return if (total == out.size) out else out.copyOf(total)
    }
}

actual fun platformNoiseCrypto(): NoiseCrypto = AndroidNoiseCrypto()
