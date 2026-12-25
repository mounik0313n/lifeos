package com.vaultflow.shared.events

import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id

sealed interface Event {
    val id: Id
    val hlc: Hlc
    val node: String
    val seq: Long
    val v: Int
    val entity: String
    val entityId: Id
    val actor: Actor
    val caps: List<CapSource>
    val undoOf: Id?
    val sagaId: Id?
    val payload: EventPayload
    val hash: String
    val prevHash: String?

    data class Undoable(
        override val id: Id,
        override val hlc: Hlc,
        override val node: String,
        override val seq: Long,
        override val v: Int,
        override val entity: String,
        override val entityId: Id,
        override val actor: Actor,
        override val caps: List<CapSource>,
        override val undoOf: Id? = null,
        override val sagaId: Id? = null,
        override val payload: UndoablePayload,
        override val hash: String,
        override val prevHash: String?,
    ) : Event

    data class Irreversible(
        override val id: Id,
        override val hlc: Hlc,
        override val node: String,
        override val seq: Long,
        override val v: Int,
        override val entity: String,
        override val entityId: Id,
        override val actor: Actor,
        override val caps: List<CapSource>,
        override val undoOf: Id? = null,
        override val sagaId: Id? = null,
        override val payload: IrreversiblePayload,
        override val hash: String,
        override val prevHash: String?,
    ) : Event
}

/** Exact raw row representation used for hash verification without re-serializing JSON. */
data class RawEventRecord(
    val id: String,
    val hlc: String,
    val node: String,
    val seq: Long,
    val v: Int,
    val type: String,
    val entity: String,
    val entityId: String,
    val payloadBytes: ByteArray,
    val actor: String,
    val caps: String?,
    val undoOf: String?,
    val sagaId: String?,
    val hash: String,
    val prevHash: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawEventRecord) return false
        return id == other.id &&
            hlc == other.hlc &&
            node == other.node &&
            seq == other.seq &&
            v == other.v &&
            type == other.type &&
            entity == other.entity &&
            entityId == other.entityId &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            actor == other.actor &&
            caps == other.caps &&
            undoOf == other.undoOf &&
            sagaId == other.sagaId &&
            hash == other.hash &&
            prevHash == other.prevHash
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + hlc.hashCode()
        result = 31 * result + node.hashCode()
        result = 31 * result + seq.hashCode()
        result = 31 * result + v
        result = 31 * result + type.hashCode()
        result = 31 * result + entity.hashCode()
        result = 31 * result + entityId.hashCode()
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + actor.hashCode()
        result = 31 * result + (caps?.hashCode() ?: 0)
        result = 31 * result + (undoOf?.hashCode() ?: 0)
        result = 31 * result + (sagaId?.hashCode() ?: 0)
        result = 31 * result + hash.hashCode()
        result = 31 * result + (prevHash?.hashCode() ?: 0)
        return result
    }
}
