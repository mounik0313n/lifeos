package com.vaultflow.shared

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.NoiseXXpsk3Handshake
import com.vaultflow.shared.crypto.platformNoiseCrypto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Official test vector from `mcginty/snow/main/tests/vectors/cacophony.txt` for
 * `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`.
 */
class NoiseXXpsk3VectorTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private fun toHex(b: ByteArray): String = buildString(b.size * 2) {
        val chars = "0123456789abcdef"
        for (x in b) {
            val v = x.toInt() and 0xFF
            append(chars[v ushr 4])
            append(chars[v and 0x0F])
        }
    }

    @Test
    fun matchesOfficialCacophonyVectorByteForByte() {
        val crypto = platformNoiseCrypto()
        val prologue = hex("4a6f686e2047616c74")
        val psk = hex("54686973206973206d7920417573747269616e20706572737065637469766521")

        val initSPriv = hex("e61ef9919cde45dd5f82166404bd08e38bceb5dfdfded0a34c8df7ed542214d1")
        val initEPriv = hex("893e28b9dc6ca8d611ab664754b8ceb7bac5117349a4439a6b0569da977c464a")
        val respSPriv = hex("4a3acbfdb163dec651dfa3194dece676d437029c62a408b4c5ea9114246e4893")
        val respEPriv = hex("bbdb4cdbd309f1a1f2e1456967fe288cadd6f712d65dc7b7793d5e63da6b375b")

        val init = NoiseXXpsk3Handshake(
            crypto = crypto,
            initiator = true,
            prologue = prologue,
            localStatic = NoiseKeyPair(initSPriv, crypto.x25519PublicKey(initSPriv)),
            localEphemeral = NoiseKeyPair(initEPriv, crypto.x25519PublicKey(initEPriv)),
            psk = psk,
        )
        val resp = NoiseXXpsk3Handshake(
            crypto = crypto,
            initiator = false,
            prologue = prologue,
            localStatic = NoiseKeyPair(respSPriv, crypto.x25519PublicKey(respSPriv)),
            localEphemeral = NoiseKeyPair(respEPriv, crypto.x25519PublicKey(respEPriv)),
            psk = psk,
        )

        val msgs = listOf(
            "4c756477696720766f6e204d69736573" to "ca35def5ae56cec33dc2036731ab14896bc4c75dbb07a61f879f8e3afa4c7944325ea71699951ece20f284b6ad9604a029eb335bf84564c308b6ade90ae45078",
            "4d757272617920526f746862617264" to "95ebc60d2b1fa672c1f46a8aa265ef51bfe38e7ccb39ec5be34069f1448088432645535233ffe1432564d66a85227b677ced6fc2730ae0998ff49aa1dc56b8186e31b16e416f5d9c03c71f6c34fd37ec013105020070a8b00c000ce7ed56629c119795f96463274bc05519d5c24dc1",
            "462e20412e20486179656b" to "adf16c5375ec4172576783fd59f2bfa5c7a320d0a13b759592e1a2ddf5524cce59ccbb92ff5d321fced3bdb2840596df562c0e68aad41b090abd285f6d300130072e06964a6ba494e58d47",
            "4361726c204d656e676572" to "dcdc045c8e9ec36c8ea4078552e5849f87cb9bdfbd2a4eee3baaf6",
            "4a65616e2d426170746973746520536179" to "4d11ed1f242e199dbcbc9773495834a95e8a6109e2b555aeb50780e69b152821e4",
            "457567656e2042f6686d20766f6e2042617765726b" to "4d1e6873ffcc88490be6914928590f63253c2db434f1f206f083f89ca559a3e60a8dcc4f12",
        )

        // Handshake messages 0, 1, 2
        val m0 = init.writeMessage(hex(msgs[0].first))
        assertEquals(msgs[0].second, toHex(m0), "msg0 mismatch")
        assertContentEquals(hex(msgs[0].first), resp.readMessage(m0))

        val m1 = resp.writeMessage(hex(msgs[1].first))
        assertEquals(msgs[1].second, toHex(m1), "msg1 mismatch")
        assertContentEquals(hex(msgs[1].first), init.readMessage(m1))

        val m2 = init.writeMessage(hex(msgs[2].first))
        assertEquals(msgs[2].second, toHex(m2), "msg2 mismatch")
        assertContentEquals(hex(msgs[2].first), resp.readMessage(m2))

        val initT = init.split()
        val respT = resp.split()
        val expectedHash = "fc0819f08aebc23de9a783653d8d7d6395b7d243d9deec12f5d6fe2f4c206673"
        assertEquals(expectedHash, toHex(initT.handshakeHash), "init handshake hash mismatch")
        assertEquals(expectedHash, toHex(respT.handshakeHash), "resp handshake hash mismatch")

        // Transport messages 3, 4, 5
        val m3 = respT.sendCipher.encryptWithAd(ByteArray(0), hex(msgs[3].first))
        assertEquals(msgs[3].second, toHex(m3), "msg3 mismatch")
        assertContentEquals(hex(msgs[3].first), initT.recvCipher.decryptWithAd(ByteArray(0), m3))

        val m4 = initT.sendCipher.encryptWithAd(ByteArray(0), hex(msgs[4].first))
        assertEquals(msgs[4].second, toHex(m4), "msg4 mismatch")
        assertContentEquals(hex(msgs[4].first), respT.recvCipher.decryptWithAd(ByteArray(0), m4))

        val m5 = respT.sendCipher.encryptWithAd(ByteArray(0), hex(msgs[5].first))
        assertEquals(msgs[5].second, toHex(m5), "msg5 mismatch")
        assertContentEquals(hex(msgs[5].first), initT.recvCipher.decryptWithAd(ByteArray(0), m5))
    }
}
