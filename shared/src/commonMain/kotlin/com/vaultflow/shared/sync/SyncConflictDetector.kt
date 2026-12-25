package com.vaultflow.shared.sync

import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Conflict UX (ARCHITECTURE §9): when a remote field change is applied and THIS node changed the
 * same field of the same entity within [windowMs] (60 s) to a different value, the LWW winner is
 * kept by the Projector as usual and a device-local ConflictNote is recorded in `local_warnings`
 * (`kind = sync_conflict`, scope `entity:entityId:field`, code `sync_conflict:<field>:kept_<local|remote>`),
 * the same place undo conflicts go, so it survives `rebuildProjections()` and is never synced.
 *
 * Works for every payload with per-field `changes{field:{before,after}}` (items, plan blocks, goals,
 * projects, habits, action queue). A remote change whose `before` equals our `after` was made AFTER
 * seeing our value, so it is a deliberate override, not a conflict. Only ids/field names are stored.
 */
class SyncConflictDetector(
    private val database: VaultFlowDatabase,
    private val localNode: String,
    private val clockNowMs: () -> Long,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Returns the number of new conflict notes recorded for [remote]. */
    fun check(remote: RawEventRecord): Int {
        if (remote.node == localNode) return 0
        val remoteChanges = changesOf(remote.payloadBytes) ?: return 0
        if (remoteChanges.isEmpty()) return 0
        val remoteHlc = runCatching { Hlc.parse(remote.hlc) }.getOrNull() ?: return 0
        val locals = database.syncQueries.selectLocalEventsForEntity(remote.entity, remote.entityId, localNode).executeAsList()
        var notes = 0
        for ((field, remoteChange) in remoteChanges) {
            val remoteAfter = remoteChange.after()
            val clash = locals.firstNotNullOfOrNull { row ->
                val localHlc = runCatching { Hlc.parse(row.hlc) }.getOrNull() ?: return@firstNotNullOfOrNull null
                if (kotlin.math.abs(localHlc.wallMs - remoteHlc.wallMs) > windowMs) return@firstNotNullOfOrNull null
                val localChange = changesOf(row.payload)?.get(field) ?: return@firstNotNullOfOrNull null
                val localAfter = localChange.after()
                val differs = localAfter != remoteAfter
                val remoteSawOurs = remoteChange.before() == localAfter
                if (differs && !remoteSawOurs) localHlc else null
            } ?: continue
            val kept = if (remoteHlc > clash) "remote" else "local"
            val nowMs = clockNowMs()
            database.vaultFlowQueries.insertWarningIfAbsent(
                id = Id.uuidv7(nowMs).value,
                kind = WARN_SYNC_CONFLICT,
                scope = "${remote.entity}:${remote.entityId}:$field",
                severity = "info",
                message_code = "sync_conflict:$field:kept_$kept",
                created_at = nowMs,
            )
            notes++
        }
        return notes
    }

    private fun changesOf(payload: ByteArray): Map<String, JsonObject>? = runCatching {
        val root = json.parseToJsonElement(payload.decodeToString()).jsonObject
        val changes = root["changes"] as? JsonObject ?: return@runCatching null
        changes.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap()
    }.getOrNull()

    private fun JsonObject.after(): JsonElement = this["after"] ?: JsonNull
    private fun JsonObject.before(): JsonElement = this["before"] ?: JsonNull

    companion object {
        const val WARN_SYNC_CONFLICT = "sync_conflict"
        const val DEFAULT_WINDOW_MS = 60_000L
    }
}
