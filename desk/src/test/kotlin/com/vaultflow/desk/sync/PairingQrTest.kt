package com.vaultflow.desk.sync

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.SyncKeyring
import com.vaultflow.shared.sync.SyncSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The pairing QR rendered by ZXing core decodes back to the exact payload (what the phone will scan). */
class PairingQrTest {
    @Test
    fun qrRoundTripsTheExactPairingPayload() {
        val payload = PairingQrPayload(
            nodeId = "n_0123456789ab",
            pubkeyHex = SyncSession.bytesToHex(SyncKeyring.randomPsk()),
            pskHex = SyncSession.bytesToHex(SyncKeyring.randomPsk()),
            lanHint = "192.168.1.23:47811",
        )
        val code = payload.encode()
        val m = QrMatrix.encode(code)
        val scale = 4
        val side = m.size * scale
        val pixels = IntArray(side * side) { i ->
            val x = (i % side) / scale
            val y = (i / side) / scale
            if (m[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))
        val decoded = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true)).text
        assertEquals(code, decoded)
        assertEquals(payload, PairingQrPayload.decode(decoded))
        assertFalse(payload.toString().contains(payload.pskHex), "toString never prints the PSK")
    }
}
