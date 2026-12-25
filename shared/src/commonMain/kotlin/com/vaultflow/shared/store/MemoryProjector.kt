package com.vaultflow.shared.store

import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.FactSupersededPayload
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString

/**
 * Pure projection of `memory.*` events into `episodes` / `facts` (ARCHITECTURE §2.3, §12):
 * - scalar fields are per-field last-writer-wins by event HLC (`field_hlc`);
 * - `source_ids` and `caps` are set unions; `first_seen` / `recorded_at` = min, `last_seen` = max;
 * - every value comes from the payload or the event HLC, never `now()`;
 * so any replay order (shuffled, duplicated sync batches) converges to the same rows.
 * A placeholder row (an archive / reinforce event that arrived before its record) has no `day` /
 * `subject` and is hidden by every visible-row query.
 */
internal class MemoryProjector(private val q: MemoryQueries) {

    fun apply(event: Event) {
        val id = event.entityId.value
        when (val p = event.payload) {
            is EpisodeRecordedPayload -> applyEpisode(id, event.hlc, event.caps, p, null)
            is FactAssertedPayload -> applyFact(id, event.hlc, event.caps) { f ->
                f.lww("subject") { subject = p.subject }
                f.lww("predicate") { predicate = p.predicate }
                f.lww("object") { obj = p.obj }
                f.lww("confidence") { confidence = p.confidence }
                f.lww("sensitivity") { sensitivity = p.sensitivity }
                f.lww("status") { status = p.status }
                sources += p.sourceIds
                seen(p.seenAt)
            }
            is FactReinforcedPayload -> applyFact(id, event.hlc, event.caps) { f ->
                f.lww("confidence") { confidence = p.confidenceAfter }
                sources += p.sourceIds
                seen(p.seenAt)
            }
            is FactSupersededPayload -> applyFact(id, event.hlc, event.caps) { f ->
                f.lww("superseded_by") { supersededBy = p.supersededBy }
            }
            is MemoryArchiveSetPayload -> if (p.target == MEMORY_TARGET_EPISODE) {
                applyEpisode(id, event.hlc, event.caps, null, p)
            } else {
                applyFact(id, event.hlc, event.caps) { f ->
                    f.lww("archived") { archived = if (p.after) 1L else 0L }
                    f.lww("archive_reason") { archiveReason = p.reason }
                }
            }
            else -> error("MemoryProjector cannot project ${p.typeName}")
        }
    }

    fun clear() {
        q.deleteAllEpisodes()
        q.deleteAllFacts()
    }

    /** Current `archived` flag (undo conflict check for `memory.archive.set`). */
    fun currentArchived(target: String, entityId: String): Boolean = if (target == MEMORY_TARGET_EPISODE) {
        q.selectEpisodeById(entityId).executeAsOneOrNull()?.archived == 1L
    } else {
        q.selectFactById(entityId).executeAsOneOrNull()?.archived == 1L
    }

    private class FieldClock(raw: String?, private val hlc: String) {
        val map: MutableMap<String, String> = decode(raw).toMutableMap()

        /** Applies [set] only if this event's HLC is newer than the field's last writer. */
        fun lww(field: String, set: () -> Unit) {
            val prev = map[field]
            if (prev == null || hlc > prev) {
                set()
                map[field] = hlc
            }
        }

        fun encoded(): String = EventCodec.json.encodeToString(map.entries.sortedBy { it.key }.associate { it.key to it.value })

        private companion object {
            fun decode(raw: String?): Map<String, String> =
                if (raw.isNullOrBlank()) emptyMap() else EventCodec.json.decodeFromString(raw)
        }
    }

    private fun applyEpisode(id: String, hlc: Hlc, caps: List<CapSource>, rec: EpisodeRecordedPayload?, arch: MemoryArchiveSetPayload?) {
        val r = q.selectEpisodeById(id).executeAsOneOrNull()
        val f = FieldClock(r?.field_hlc, hlc.toFixedWidth())
        var day = r?.day ?: ""
        var summary = r?.summary ?: ""
        var entities = r?.entities ?: "[]"
        var importance = r?.importance ?: 0.0
        var sensitivity = r?.sensitivity ?: "normal"
        var summarizer = r?.summarizer ?: ""
        var archived = r?.archived ?: 0L
        var archiveReason = r?.archive_reason
        val sources = decodeList(r?.source_ids).toMutableSet()
        var recordedAt = r?.recorded_at ?: 0L
        if (rec != null) {
            f.lww("day") { day = rec.day }
            f.lww("summary") { summary = rec.summary }
            f.lww("entities") { entities = encodeList(rec.entities.toSet()) }
            f.lww("importance") { importance = rec.importance }
            f.lww("sensitivity") { sensitivity = rec.sensitivity }
            f.lww("summarizer") { summarizer = rec.summarizer }
            sources += rec.sourceIds
            recordedAt = if (recordedAt == 0L) hlc.wallMs else minOf(recordedAt, hlc.wallMs)
        }
        if (arch != null) {
            f.lww("archived") { archived = if (arch.after) 1L else 0L }
            f.lww("archive_reason") { archiveReason = arch.reason }
        }
        val mergedCaps = CapSource.merge(r?.let { EventCodec.decodeCaps(it.caps) }.orEmpty(), caps)
        q.upsertEpisode(
            id = id, day = day, summary = summary, entities = entities, source_ids = encodeList(sources),
            caps = EventCodec.encodeCaps(mergedCaps), emb_id = r?.emb_id, importance = importance,
            sensitivity = sensitivity, summarizer = summarizer, recorded_at = recordedAt, archived = archived,
            archive_reason = archiveReason, field_hlc = f.encoded(),
        )
    }

    /** Mutable working copy of one `facts` row. */
    private class FactRow(
        var subject: String,
        var predicate: String,
        var obj: String,
        var confidence: Double,
        val sources: MutableSet<String>,
        var firstSeen: Long,
        var lastSeen: Long,
        var supersededBy: String?,
        var sensitivity: String,
        var status: String,
        var archived: Long,
        var archiveReason: String?,
    ) {
        fun seen(at: Long) {
            firstSeen = if (firstSeen == 0L) at else minOf(firstSeen, at)
            lastSeen = maxOf(lastSeen, at)
        }
    }

    private fun applyFact(id: String, hlc: Hlc, caps: List<CapSource>, mutate: FactRow.(FieldClock) -> Unit) {
        val r = q.selectFactById(id).executeAsOneOrNull()
        val f = FieldClock(r?.field_hlc, hlc.toFixedWidth())
        val row = FactRow(
            subject = r?.subject ?: "", predicate = r?.predicate ?: "", obj = r?.object_ ?: "",
            confidence = r?.confidence ?: 0.0, sources = decodeList(r?.source_ids).toMutableSet(),
            firstSeen = r?.first_seen ?: 0L, lastSeen = r?.last_seen ?: 0L, supersededBy = r?.superseded_by,
            sensitivity = r?.sensitivity ?: "normal", status = r?.status ?: "active", archived = r?.archived ?: 0L,
            archiveReason = r?.archive_reason,
        )
        row.mutate(f)
        val mergedCaps = CapSource.merge(r?.let { EventCodec.decodeCaps(it.caps) }.orEmpty(), caps)
        q.upsertFact(
            id = id, subject = row.subject, predicate = row.predicate, object_ = row.obj, confidence = row.confidence,
            source_ids = encodeList(row.sources), caps = EventCodec.encodeCaps(mergedCaps), first_seen = row.firstSeen,
            last_seen = row.lastSeen, superseded_by = row.supersededBy, sensitivity = row.sensitivity, status = row.status,
            archived = row.archived, archive_reason = row.archiveReason, field_hlc = f.encoded(),
        )
    }

    companion object {
        fun decodeList(raw: String?): List<String> =
            if (raw.isNullOrBlank()) emptyList() else EventCodec.json.decodeFromString(raw)

        fun encodeList(values: Collection<String>): String = EventCodec.json.encodeToString(values.distinct().sorted())
    }
}
