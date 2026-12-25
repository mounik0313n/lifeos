package com.vaultflow.shared.events

import kotlinx.serialization.json.JsonObject

/**
 * Transforms old payload JSON versions to the current schema version on read.
 * Stored bytes in SQLite are NEVER rewritten.
 */
fun interface PayloadUpcaster {
    fun upcast(payload: JsonObject): JsonObject
}

class UpcasterRegistry {
    private data class Key(val type: String, val fromVersion: Int)

    private val upcasters = mutableMapOf<Key, Pair<Int, PayloadUpcaster>>()

    fun register(type: String, fromVersion: Int, toVersion: Int, upcaster: PayloadUpcaster) {
        require(toVersion > fromVersion) {
            "Upcaster target version ($toVersion) must exceed source ($fromVersion)"
        }
        upcasters[Key(type, fromVersion)] = toVersion to upcaster
    }

    fun upcastToLatest(type: String, version: Int, rawBytes: ByteArray): Pair<Int, EventPayload> {
        var currentVersion = version
        var step = upcasters[Key(type, currentVersion)]
        if (step == null) {
            return currentVersion to EventCodec.decodePayload(rawBytes)
        }
        var currentObj = EventCodec.decodePayloadObject(rawBytes)
        while (step != null) {
            val (nextVersion, upcaster) = step
            currentObj = upcaster.upcast(currentObj)
            currentVersion = nextVersion
            step = upcasters[Key(type, currentVersion)]
        }
        return currentVersion to EventCodec.json.decodeFromJsonElement(
            EventPayload.serializer(),
            currentObj,
        )
    }

    companion object {
        const val CURRENT_VERSION = 1
    }
}
