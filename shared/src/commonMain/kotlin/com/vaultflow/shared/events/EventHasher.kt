package com.vaultflow.shared.events

import org.kotlincrypto.hash.sha2.SHA256

/**
 * Canonical SHA-256 hasher:
 *   SHA-256("vf-event-v1" || canonical length-prefixed header || exact stored payloadBytes)
 * Never re-serializes payload JSON during verification.
 */
object EventHasher {
    private val DOMAIN_PREFIX = "vf-event-v1".encodeToByteArray()
    private const val HEX = "0123456789abcdef"

    fun compute(
        id: String,
        hlc: String,
        node: String,
        seq: Long,
        v: Int,
        type: String,
        entity: String,
        entityId: String,
        actor: String,
        caps: String?,
        undoOf: String?,
        sagaId: String?,
        prevHash: String?,
        payloadBytes: ByteArray,
    ): String {
        val digest = SHA256()
        digest.update(DOMAIN_PREFIX)
        digest.updateString(id)
        digest.updateString(hlc)
        digest.updateString(node)
        digest.updateLong(seq)
        digest.updateInt(v)
        digest.updateString(type)
        digest.updateString(entity)
        digest.updateString(entityId)
        digest.updateString(actor)
        digest.updateNullableString(caps)
        digest.updateNullableString(undoOf)
        digest.updateNullableString(sagaId)
        digest.updateNullableString(prevHash)
        digest.updateInt(payloadBytes.size)
        digest.update(payloadBytes)
        return digest.digest().toHex()
    }

    fun compute(record: RawEventRecord): String = compute(
        id = record.id,
        hlc = record.hlc,
        node = record.node,
        seq = record.seq,
        v = record.v,
        type = record.type,
        entity = record.entity,
        entityId = record.entityId,
        actor = record.actor,
        caps = record.caps,
        undoOf = record.undoOf,
        sagaId = record.sagaId,
        prevHash = record.prevHash,
        payloadBytes = record.payloadBytes,
    )

    /** Verifies per-node gapless seq, prev_hash linkage, and hash of every record. */
    fun verifyChain(records: List<RawEventRecord>): ChainVerificationResult {
        val lastSeqByNode = mutableMapOf<String, Long>()
        val lastHashByNode = mutableMapOf<String, String>()

        for ((idx, rec) in records.withIndex()) {
            val expectedSeq = (lastSeqByNode[rec.node] ?: -1L) + 1L
            if (rec.seq != expectedSeq) {
                return ChainVerificationResult.Broken(
                    index = idx,
                    eventId = rec.id,
                    reason = "seq mismatch for node '${rec.node}': expected $expectedSeq, got ${rec.seq}",
                )
            }
            val expectedPrev = lastHashByNode[rec.node]
            if (rec.prevHash != expectedPrev) {
                return ChainVerificationResult.Broken(
                    index = idx,
                    eventId = rec.id,
                    reason = "prev_hash mismatch for node '${rec.node}': expected $expectedPrev, got ${rec.prevHash}",
                )
            }
            val computed = compute(rec)
            if (computed != rec.hash) {
                return ChainVerificationResult.Broken(
                    index = idx,
                    eventId = rec.id,
                    reason = "hash mismatch for event '${rec.id}': expected ${rec.hash}, computed $computed",
                )
            }
            lastSeqByNode[rec.node] = rec.seq
            lastHashByNode[rec.node] = rec.hash
        }
        return ChainVerificationResult.Valid
    }

    private fun SHA256.updateInt(value: Int) {
        val buf = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )
        update(buf)
    }

    private fun SHA256.updateLong(value: Long) {
        val buf = byteArrayOf(
            ((value ushr 56) and 0xFFL).toByte(),
            ((value ushr 48) and 0xFFL).toByte(),
            ((value ushr 40) and 0xFFL).toByte(),
            ((value ushr 32) and 0xFFL).toByte(),
            ((value ushr 24) and 0xFFL).toByte(),
            ((value ushr 16) and 0xFFL).toByte(),
            ((value ushr 8) and 0xFFL).toByte(),
            (value and 0xFFL).toByte(),
        )
        update(buf)
    }

    private fun SHA256.updateString(value: String) {
        val bytes = value.encodeToByteArray()
        updateInt(bytes.size)
        update(bytes)
    }

    private fun SHA256.updateNullableString(value: String?) {
        if (value == null) {
            update(byteArrayOf(0))
        } else {
            update(byteArrayOf(1))
            updateString(value)
        }
    }

    private fun ByteArray.toHex(): String {
        val out = CharArray(size * 2)
        for (i in indices) {
            val b = this[i].toInt() and 0xFF
            out[i * 2] = HEX[b ushr 4]
            out[i * 2 + 1] = HEX[b and 0x0F]
        }
        return out.concatToString()
    }
}

sealed interface ChainVerificationResult {
    data object Valid : ChainVerificationResult
    data class Broken(val index: Int, val eventId: String, val reason: String) : ChainVerificationResult
}
