package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Hot-tier signals (ARCHITECTURE §2.2 `signals`, §10 SignalBus, §17 Desk work sensor; Slice 6).
 * - `signal.recorded` is Irreversible: a sensed observation is a fact about the past, never undone.
 * - [data] is a minimised JSON object (for `work.activity`: [WorkActivityData]). Private-app window
 *   titles are hashed BEFORE the payload is built, so the event log never holds them in plaintext.
 * - [ttlUntil] (UTC ms) bounds how long read queries show the row (hot tier, default 14 days).
 */
@Serializable
@SerialName("signal.recorded")
data class SignalRecordedPayload(
    val source: String,
    val kind: String,
    val at: Long,
    val data: JsonObject,
    val ttlUntil: Long,
    val sensitivity: String = "normal",
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "signal.recorded"
        const val KIND_WORK_ACTIVITY = "work.activity"
        const val SOURCE_DESK_WORK_SENSOR = "desk.work_sensor"
    }
}

/**
 * `work.activity` signal body: one (app, title-or-hash, repo) slice of one 5-minute bucket.
 * Exactly one of [title] / [titleHash] is non-null (the hash for apps on the private list).
 */
@Serializable
data class WorkActivityData(
    val app: String,
    val title: String? = null,
    val titleHash: String? = null,
    val repo: String? = null,
    val branch: String? = null,
    val seconds: Int,
    val minutes: Double,
)
