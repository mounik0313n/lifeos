package com.vaultflow.shared.events

import com.vaultflow.shared.model.CapSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

object EventCodec {
    private val module = SerializersModule {
        polymorphic(EventPayload::class) {
            subclass(ItemCreatedPayload::class)
            subclass(ItemDeletedPayload::class)
            subclass(ItemUpdatedPayload::class)
            subclass(ReminderScheduledPayload::class)
            subclass(ReminderCancelledPayload::class)
            subclass(CaptureReceivedPayload::class)
            subclass(ReminderFiredPayload::class)
            subclass(ActionRejectedPayload::class)
            subclass(SyncAckedPayload::class)
        }
    }

    val json: Json = Json {
        serializersModule = module
        classDiscriminator = "type"
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun encodePayload(payload: EventPayload): ByteArray =
        json.encodeToString<EventPayload>(payload).encodeToByteArray()

    fun decodePayload(bytes: ByteArray): EventPayload =
        json.decodeFromString<EventPayload>(bytes.decodeToString())

    fun decodePayloadObject(bytes: ByteArray): JsonObject =
        json.parseToJsonElement(bytes.decodeToString()).jsonObject

    fun encodeCaps(caps: List<CapSource>): String =
        json.encodeToString(caps.map { it.tag }.distinct().sorted())

    fun decodeCaps(raw: String?): List<CapSource> {
        if (raw.isNullOrBlank()) return emptyList()
        return json.decodeFromString<List<String>>(raw).map { CapSource(it) }.distinct().sorted()
    }
}
