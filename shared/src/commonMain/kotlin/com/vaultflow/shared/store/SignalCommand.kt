package com.vaultflow.shared.store

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import kotlinx.serialization.json.JsonObject

/**
 * Records one hot-tier signal (`signal.recorded`, Irreversible). Lives in its own file so the
 * Slice 6 addition to the sealed [Command] hierarchy does not touch `Command.kt`.
 *
 * [caps] defaults to [SENSOR_DESK_WORK]: window titles are external text, so signals are never
 * USER provenance and can never reach the planner context.
 */
data class RecordSignalCommand(
    val signalId: Id,
    val source: String,
    val kind: String,
    val at: Long,
    val data: JsonObject,
    val ttlUntil: Long,
    val sensitivity: String = "normal",
    val caps: List<CapSource> = listOf(SENSOR_DESK_WORK),
) : Command {
    companion object {
        val SENSOR_DESK_WORK: CapSource = CapSource("SENSOR:desk.work")
    }
}
