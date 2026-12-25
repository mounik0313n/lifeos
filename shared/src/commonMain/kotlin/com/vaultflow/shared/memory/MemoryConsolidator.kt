package com.vaultflow.shared.memory

import com.vaultflow.shared.brain.Reader
import com.vaultflow.shared.brain.TaggedValue
import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FACT_STATUS_ACTIVE
import com.vaultflow.shared.events.FACT_STATUS_ALT
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.MEMORY_TARGET_EPISODE
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.events.SUMMARIZER_DETERMINISTIC
import com.vaultflow.shared.events.SUMMARIZER_READER
import com.vaultflow.shared.jobs.sha256Hex
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.ActivityRecord
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.MemoryCommand
import com.vaultflow.shared.store.MemoryProjector
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/** Groups a day's activities into episodes: shared entity AND time proximity ≤ 2 h (ARCHITECTURE §12 step 1). */
object EpisodeGrouper {
    const val MAX_GAP_MS = 2 * 3_600_000L

    fun group(records: List<ActivityRecord>): List<List<ActivityRecord>> {
        val rs = records.sortedWith(compareBy<ActivityRecord> { it.at }.thenBy { it.sourceId })
        val parent = IntArray(rs.size) { it }
        fun find(i: Int): Int {
            var x = i
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        for (i in rs.indices) for (j in i + 1 until rs.size) {
            if (rs[j].at - rs[i].at > MAX_GAP_MS) break
            if (rs[i].entities.any { it in rs[j].entities }) {
                val a = find(i)
                val b = find(j)
                if (a != b) parent[maxOf(a, b)] = minOf(a, b)
            }
        }
        return rs.indices.groupBy { find(it) }.values.map { idx -> idx.map { rs[it] } }.sortedBy { it.first().at }
    }

    fun episodeId(day: String, group: List<ActivityRecord>): String =
        "ep:$day:" + sha256Hex(group.map { it.sourceId }.sorted().joinToString(",")).take(16)
}

/** Current state of one fact row, as the merge rules need it. */
data class FactState(
    val id: String,
    val obj: String,
    val confidence: Double,
    val lastSeen: Long,
    val sourceIds: Set<String>,
    val archived: Boolean,
    val superseded: Boolean,
)

sealed interface FactDecision {
    data class Assert(val status: String, val supersede: String?) : FactDecision
    data class Reinforce(val before: Double, val after: Double) : FactDecision
    data class Skip(val reason: String) : FactDecision
}

/** §12 step 3 merge rules, pure. */
object FactMerge {
    fun noisyOr(old: Double, new: Double): Double = 1.0 - (1.0 - old) * (1.0 - new)

    /**
     * @param sameTriple the existing row for the candidate's own (subject, predicate, object) id, if any.
     * @param current active, non-superseded, non-archived facts with the same (subject, predicate).
     */
    fun decide(confidence: Double, seenAt: Long, sourceIds: Set<String>, sameTriple: FactState?, current: List<FactState>): FactDecision {
        if (sameTriple != null) {
            if (sameTriple.archived) return FactDecision.Skip("archived")
            if (sameTriple.superseded) return FactDecision.Skip("superseded")
            if (sourceIds.all { it in sameTriple.sourceIds }) return FactDecision.Skip("already_seen")
            return FactDecision.Reinforce(sameTriple.confidence, noisyOr(sameTriple.confidence, confidence))
        }
        val cur = current.maxByOrNull { it.lastSeen } ?: return FactDecision.Assert(FACT_STATUS_ACTIVE, null)
        return if (confidence >= cur.confidence - 0.1 && seenAt > cur.lastSeen) {
            FactDecision.Assert(FACT_STATUS_ACTIVE, cur.id)
        } else {
            FactDecision.Assert(FACT_STATUS_ALT, null)
        }
    }
}

/** §12 step 5 decay: `importance · e^(−Δdays/30) · (1 + ln(1 + accessCount))`. */
object MemoryDecay {
    const val HALF_LIFE_DAYS = 30.0
    const val ARCHIVE_SCORE = 0.05
    const val ARCHIVE_MIN_AGE_DAYS = 60
    const val SENSITIVE_MAX_DAYS = 30
    val SENSITIVE: Set<String> = setOf("health", "money", "intimate")

    fun score(importance: Double, ageDays: Int, accessCount: Int = 0): Double =
        importance * exp(-ageDays / HALF_LIFE_DAYS) * (1.0 + ln(1.0 + accessCount))
}

@Serializable
data class ConsolidationReport(
    val groups: Int = 0,
    val recorded: Int = 0,
    val skippedExisting: Int = 0,
    val readerSummaries: Int = 0,
    val deterministicSummaries: Int = 0,
    val readerFailures: Int = 0,
    val factsAsserted: Int = 0,
    val factsReinforced: Int = 0,
    val factsSuperseded: Int = 0,
    val factsAlt: Int = 0,
    val factsRejected: Int = 0,
    val factsSkipped: Int = 0,
    val sensitiveNotPromoted: Int = 0,
    val archivedDecay: Int = 0,
    val archivedGovernance: Int = 0,
    val llmUsable: Boolean = false,
)

/**
 * Step D (ARCHITECTURE §12 consolidation). Deterministic code drives everything; the quarantined
 * [Reader] only fills typed strings, and every value it produces is turned into events here with caps =
 * union of the sources' caps + `READER:<schema>`. When the LLM is unusable (offline, failed, or the
 * per-night budget is spent) an episode gets a deterministic summary (titles / counts) marked
 * `summarizer = deterministic`, and no facts are extracted for it. Never a fake LLM summary.
 *
 * Not implemented (honest gaps): vector dedup (§12 step 4, needs Slice 9a embeddings) and access
 * counting for decay (accessCount = 0); there is no consent flag yet, so sensitive episodes are never
 * promoted and are archived after 30 days.
 */
class MemoryConsolidator(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val reader: Reader,
    private val clockNowMs: () -> Long,
    private val maxReaderEpisodes: Int = 12,
) {
    private val m = database.memoryQueries

    suspend fun consolidate(day: String, records: List<ActivityRecord>, llmUsable: Boolean): ConsolidationReport {
        var r = ConsolidationReport(llmUsable = llmUsable)
        val groups = EpisodeGrouper.group(records.take(MAX_RECORDS))
        r = r.copy(groups = groups.size)
        // Per-night LLM budget: the largest groups (most activity) get the Reader; the rest deterministic.
        val llmEligible = groups.indices.sortedWith(compareByDescending<Int> { groups[it].size }.thenBy { it }).take(maxReaderEpisodes).toSet()
        var llmBroken = !llmUsable
        for ((index, group) in groups.withIndex()) {
            val id = EpisodeGrouper.episodeId(day, group)
            if (m.selectEpisodeById(id).executeAsOneOrNull()?.day?.isNotEmpty() == true) {
                r = r.copy(skippedExisting = r.skippedExisting + 1)
                continue
            }
            val sourceCaps = group.flatMap { it.caps }.map(::CapSource).distinct().sorted()
            val sensitivity = group.map { it.sensitivity }.firstOrNull { it in MemoryDecay.SENSITIVE } ?: "normal"
            val names = knownNames(group)
            val text = group.joinToString("\n") { "${hhmm(it.at)} ${it.kind}: ${it.text}" }.take(MAX_INPUT)
            val entityIds = group.flatMap { it.entities }.distinct().sorted()

            var summarizer = SUMMARIZER_DETERMINISTIC
            var summary = deterministicSummary(group)
            var importance = minOf(1.0, 0.2 + 0.1 * group.size)
            var entities = entityIds
            var caps = sourceCaps
            if (!llmBroken && index in llmEligible) {
                val out = reader.extract(TaggedValue(text, sourceCaps.toSet()), SCHEMA_EPISODE)
                val s = out.value["summary"].orEmpty().trim()
                if (s.isEmpty()) {
                    llmBroken = true // circuit breaker: one failure stops further LLM calls tonight
                    r = r.copy(readerFailures = r.readerFailures + 1)
                } else {
                    summarizer = SUMMARIZER_READER
                    summary = s.take(MAX_SUMMARY)
                    importance = parseImportance(out.value["importance"]) ?: importance
                    val named = out.value["entities"].orEmpty().split(',', ';').mapNotNull { names[normalizeName(it)] }
                    entities = (entityIds + named).distinct().sorted()
                    caps = out.caps.toList().distinct().sorted() // input caps + READER:Episode
                }
            }
            eventStore.append(
                listOf(
                    MemoryCommand.RecordEpisode(
                        Id(id),
                        EpisodeRecordedPayload(day, summary, entities, group.map { it.sourceId }.sorted(), importance, sensitivity, summarizer),
                        caps,
                    ),
                ),
                Actor.SYSTEM,
            )
            r = r.copy(
                recorded = r.recorded + 1,
                readerSummaries = r.readerSummaries + if (summarizer == SUMMARIZER_READER) 1 else 0,
                deterministicSummaries = r.deterministicSummaries + if (summarizer == SUMMARIZER_DETERMINISTIC) 1 else 0,
            )
            // Facts: only from Reader episodes, never from sensitive ones (governance, no consent flag yet).
            if (summarizer != SUMMARIZER_READER) continue
            if (sensitivity != "normal") {
                r = r.copy(sensitiveNotPromoted = r.sensitiveNotPromoted + 1)
                continue
            }
            if (llmBroken) continue
            val f = reader.extract(TaggedValue(text, sourceCaps.toSet()), SCHEMA_FACT)
            r = mergeFact(r, f.value, f.caps.toList().distinct().sorted(), names, setOf(id), sensitivity)
        }
        return applyDecayAndGovernance(r)
    }

    private suspend fun mergeFact(
        r0: ConsolidationReport,
        v: Map<String, String>,
        caps: List<CapSource>,
        names: Map<String, String>,
        sourceIds: Set<String>,
        sensitivity: String,
    ): ConsolidationReport {
        var r = r0
        val subject = resolveSubject(v["subject"].orEmpty(), names)
        val predicate = normalizePredicate(v["predicate"].orEmpty())
        val obj = v["object"].orEmpty().trim().replace('\n', ' ').take(MAX_OBJECT)
        if (subject == null || predicate.isEmpty() || obj.isEmpty()) return r.copy(factsRejected = r.factsRejected + 1)
        if (isEventNotFact(predicate, obj)) return r.copy(factsRejected = r.factsRejected + 1)
        val confidence = parseConfidence(v["confidence"])
        val factId = factId(subject, predicate, obj)
        val now = clockNowMs()
        val same = m.selectFactById(factId).executeAsOneOrNull()?.takeIf { it.subject.isNotEmpty() }?.let { state(it) }
        val current = m.selectCurrentFacts(subject, predicate).executeAsList().filter { it.id != factId }.map { state(it) }
        val cmds = mutableListOf<MemoryCommand>()
        when (val d = FactMerge.decide(confidence, now, sourceIds, same, current)) {
            is FactDecision.Skip -> return r.copy(factsSkipped = r.factsSkipped + 1)
            is FactDecision.Reinforce -> {
                cmds += MemoryCommand.ReinforceFact(Id(factId), FactReinforcedPayload(d.before, d.after, sourceIds.sorted(), now), caps)
                r = r.copy(factsReinforced = r.factsReinforced + 1)
            }
            is FactDecision.Assert -> {
                cmds += MemoryCommand.AssertFact(
                    Id(factId),
                    FactAssertedPayload(subject, predicate, obj, confidence, sourceIds.sorted(), sensitivity, d.status, now),
                    caps,
                )
                r = if (d.status == FACT_STATUS_ALT) r.copy(factsAlt = r.factsAlt + 1) else r.copy(factsAsserted = r.factsAsserted + 1)
                if (d.supersede != null) {
                    cmds += MemoryCommand.SupersedeFact(Id(d.supersede), factId, caps)
                    r = r.copy(factsSuperseded = r.factsSuperseded + 1)
                }
            }
        }
        eventStore.append(cmds, Actor.SYSTEM)
        return r
    }

    /** §12 steps 5 + 6 over every active episode: archive (never delete) decayed and expired-sensitive ones. */
    private suspend fun applyDecayAndGovernance(r0: ConsolidationReport): ConsolidationReport {
        var r = r0
        val today = IstTime.toLocalDateTime(clockNowMs()).date
        val cmds = mutableListOf<MemoryCommand>()
        for (ep in m.selectActiveEpisodesSinceDay("").executeAsList()) {
            val d = runCatching { LocalDate.parse(ep.day) }.getOrNull() ?: continue
            val age = (today.toEpochDays() - d.toEpochDays()).toInt()
            val reason = when {
                ep.sensitivity in MemoryDecay.SENSITIVE && age > MemoryDecay.SENSITIVE_MAX_DAYS -> MemoryArchiveSetPayload.REASON_GOVERNANCE
                age > MemoryDecay.ARCHIVE_MIN_AGE_DAYS && MemoryDecay.score(ep.importance, age) < MemoryDecay.ARCHIVE_SCORE -> MemoryArchiveSetPayload.REASON_DECAY
                else -> null
            } ?: continue
            cmds += MemoryCommand.SetArchived(
                Id(ep.id),
                MemoryArchiveSetPayload(MEMORY_TARGET_EPISODE, before = false, after = true, reason = reason),
                EventCodec.decodeCaps(ep.caps), // provenance unchanged by a system archive
            )
            r = if (reason == MemoryArchiveSetPayload.REASON_GOVERNANCE) {
                r.copy(archivedGovernance = r.archivedGovernance + 1)
            } else {
                r.copy(archivedDecay = r.archivedDecay + 1)
            }
        }
        if (cmds.isNotEmpty()) eventStore.append(cmds, Actor.SYSTEM)
        return r
    }

    /** Lower-cased title → canonical title for every entity of the group (+ the owner as "user"). */
    private fun knownNames(group: List<ActivityRecord>): Map<String, String> {
        val q = database.vaultFlowQueries
        val g = database.goalsQueries
        val out = linkedMapOf("user" to "user")
        for (id in group.flatMap { it.entities }.distinct()) {
            val title = q.selectItemByIdRaw(id).executeAsOneOrNull()?.title
                ?: g.selectProjectById(id).executeAsOneOrNull()?.title
                ?: g.selectGoalById(id).executeAsOneOrNull()?.title
                ?: g.selectHabitById(id).executeAsOneOrNull()?.title
                ?: continue
            if (title.isNotBlank()) out[normalizeName(title)] = title.trim()
        }
        return out
    }

    private fun resolveSubject(raw: String, names: Map<String, String>): String? {
        val n = normalizeName(raw)
        if (n in OWNER_ALIASES) return "user"
        return names[n]
    }

    private fun state(f: com.vaultflow.shared.store.Facts) = FactState(
        id = f.id, obj = f.object_, confidence = f.confidence, lastSeen = f.last_seen,
        sourceIds = MemoryProjector.decodeList(f.source_ids).toSet(), archived = f.archived == 1L, superseded = f.superseded_by != null,
    )

    private fun deterministicSummary(group: List<ActivityRecord>): String {
        val counts = group.groupingBy { it.kind }.eachCount().entries.sortedBy { it.key }.joinToString(", ") { "${it.value} ${it.key}" }
        val titles = group.map { it.text.substringBefore(": ").trim() }.filter { it.isNotEmpty() }.distinct().take(4).joinToString("; ")
        return ("[auto] $counts" + if (titles.isEmpty()) "" else " — $titles").take(MAX_SUMMARY)
    }

    private fun hhmm(ms: Long): String = IstTime.toLocalDateTime(ms).let {
        it.hour.toString().padStart(2, '0') + ":" + it.minute.toString().padStart(2, '0')
    }

    companion object {
        const val SCHEMA_EPISODE = "Episode"
        const val SCHEMA_FACT = "Fact"
        private const val MAX_RECORDS = 500
        private const val MAX_INPUT = 3_000
        private const val MAX_SUMMARY = 280
        private const val MAX_OBJECT = 120
        private val OWNER_ALIASES = setOf("user", "i", "me", "owner", "myself", "the user")

        fun factId(subject: String, predicate: String, obj: String): String =
            "fact:" + sha256Hex("${normalizeName(subject)}|$predicate|${normalizeName(obj)}").take(24)

        private val EVENT_PREDICATES = setOf(
            "created", "task_created", "was_created", "done", "completed", "marked_done", "marked_as_done", "finished",
            "happened", "occurred", "scheduled", "deleted", "updated", "fired",
        )
        private val TIME_LIKE = Regex("""^(\d{1,2}:\d{2}(:\d{2})?|\d{4}-\d{2}-\d{2}([ T]\d{1,2}:\d{2})?|today|yesterday|tomorrow|task|note|habit)$""")

        /** Deterministic guard: event descriptions and bare times are not durable facts (§12 step 2 validation). */
        fun isEventNotFact(predicate: String, obj: String): Boolean =
            predicate in EVENT_PREDICATES || TIME_LIKE.matches(obj.trim().lowercase())

        fun normalizeName(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

        fun normalizePredicate(s: String): String =
            s.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)

        fun parseConfidence(raw: String?): Double {
            val v = raw?.trim()?.removeSuffix("%")?.toDoubleOrNull() ?: return 0.5
            val scaled = if (v > 1.0) v / 100.0 else v
            return scaled.coerceIn(0.0, 1.0)
        }

        fun parseImportance(raw: String?): Double? {
            val v = raw?.trim()?.toDoubleOrNull() ?: return null
            val scaled = if (v > 1.0) v / 5.0 else v
            return scaled.coerceIn(0.0, 1.0)
        }
    }
}
