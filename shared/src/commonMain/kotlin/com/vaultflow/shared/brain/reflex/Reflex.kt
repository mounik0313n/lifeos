package com.vaultflow.shared.brain.reflex

import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.events.ClarifyResolvedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.UpcasterRegistry
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.Events
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.kotlincrypto.hash.sha2.SHA256

enum class ReflexDecision(val code: String) {
    AUTO("auto"),
    ASK("ask"),
    FALLBACK("fallback"),
    RULE_OVERRIDE("rule_override"),
}

data class HeadPrediction(
    val head: String,
    val label: String,
    val p: Double,
    /** All classes, best first, with calibrated probabilities. */
    val ranked: List<Pair<String, Double>>,
    val tauAuto: Double,
    val tauAsk: Double,
    val version: Long,
) {
    val decision: ReflexDecision get() = when {
        p >= tauAuto -> ReflexDecision.AUTO
        p >= tauAsk -> ReflexDecision.ASK
        else -> ReflexDecision.FALLBACK
    }
}

data class ReflexPrediction(val xHash: String, val heads: Map<String, HeadPrediction>, val featureSpace: String)

@Serializable
data class HeadMetrics(
    val train: Int,
    val validation: Int,
    val userLabels: Int,
    val negatives: Int,
    val temperature: Double,
    val validationAccuracy: Double,
    val tauAuto: Double,
    val tauAsk: Double,
    val precisionAtAuto: Double? = null,
    val coverageAtAuto: Double,
    val precisionAtAsk: Double? = null,
    val coverageAtAsk: Double,
)

data class HeadReport(val head: String, val featureSpace: String, val version: Long, val metrics: HeadMetrics)

data class ReflexTrainReport(val heads: List<HeadReport>, val seedExamples: Int, val userLabels: Int, val negatives: Int)

/** Labels mined from the event log (ARCHITECTURE §13 "labels come from: your edits, approvals/rejections, undo, explicit corrections"). */
data class ReflexLabel(val itemId: String, val head: String, val label: String, val negative: Boolean, val text: String, val source: String, val atMs: Long)

/**
 * Reads Reflex training labels out of the event log. Only items whose creation carried USER-only caps
 * are used (untrusted text never trains the heads). Raw text is held in memory only while training.
 * - USER `item.updated` of `kind` / `area` (latest by HLC wins) → positive label;
 * - USER `item.updated` of `priority` → `urgent` = yes for 3, no otherwise;
 * - `clarify.resolved` with a choice → positive label for that head;
 * - undo of a Reflex-filed `item.created` (actor `reflex:<heads>@<ver>`, not redone) → NEGATIVE label
 *   for every head Reflex auto-applied.
 */
class ReflexLabelMiner(private val database: VaultFlowDatabase) {
    private val upcasters = UpcasterRegistry()

    fun mine(): List<ReflexLabel> {
        val q = database.retrievalQueries
        val rows = q.selectEventsOfTypes(
            listOf(ItemCreatedPayload.TYPE_NAME, ItemUpdatedPayload.TYPE_NAME, ItemDeletedPayload.TYPE_NAME, ClarifyResolvedPayload.TYPE_NAME),
        ).executeAsList()

        data class Origin(val text: String, val source: String, val atMs: Long, val created: Events, val snapshotKind: String, val area: String?, val priority: Int)
        val origins = HashMap<String, Origin>()
        val undoTargets = HashMap<String, MutableList<String>>() // target event id -> undo event ids
        for (e in rows) if (e.undo_of != null) undoTargets.getOrPut(e.undo_of) { mutableListOf() } += e.id
        for (e in rows) {
            if (e.type != ItemCreatedPayload.TYPE_NAME || e.undo_of != null) continue
            if (!CapSource.isTrustedOnly(EventCodec.decodeCaps(e.caps))) continue
            val capture = q.selectEventByNodeSeq(e.node, e.seq - 1).executeAsOneOrNull() ?: continue
            if (capture.type != CaptureReceivedPayload.TYPE_NAME) continue
            val cp = decode(capture) as? CaptureReceivedPayload ?: continue
            val ip = decode(e) as? ItemCreatedPayload ?: continue
            origins[e.entity_id] = Origin(cp.raw, cp.source, Hlc0.wall(capture.hlc), e, ip.snapshot.kind, ip.snapshot.area, ip.snapshot.priority)
        }

        val latest = LinkedHashMap<Pair<String, String>, String>() // (item, head) -> label, hlc-ordered input so last wins
        for (e in rows) {
            val itemId = e.entity_id
            when (e.type) {
                ItemUpdatedPayload.TYPE_NAME -> {
                    if (e.actor != Actor.USER.value || itemId !in origins) continue
                    val p = decode(e) as? ItemUpdatedPayload ?: continue
                    p.changes["kind"]?.after?.str()?.let { latest[itemId to ReflexHeads.KIND] = it }
                    p.changes["area"]?.after?.str()?.let { latest[itemId to ReflexHeads.AREA] = it }
                    p.changes["priority"]?.after?.let { a ->
                        val v = (a as? JsonPrimitive)?.longOrNull
                        if (v != null) latest[itemId to ReflexHeads.URGENT] = if (v >= 3L) "yes" else "no"
                    }
                }
                ClarifyResolvedPayload.TYPE_NAME -> {
                    val p = decode(e) as? ClarifyResolvedPayload ?: continue
                    if (p.choice != null && p.itemId in origins) latest[p.itemId to p.head] = p.choice
                }
            }
        }

        val out = mutableListOf<ReflexLabel>()
        for ((key, label) in latest) {
            val o = origins[key.first] ?: continue
            out += ReflexLabel(key.first, key.second, label, negative = false, text = o.text, source = o.source, atMs = o.atMs)
        }
        for ((itemId, o) in origins) {
            val actor = o.created.actor
            if (!actor.startsWith(REFLEX_ACTOR_PREFIX)) continue
            val undos = undoTargets[o.created.id].orEmpty()
            val undone = undos.any { u -> undoTargets[u].isNullOrEmpty() }
            if (!undone) continue
            val heads = actor.removePrefix(REFLEX_ACTOR_PREFIX).substringBefore('@').split('+')
            for (h in heads) {
                if ((itemId to h) in latest) continue // an explicit correction beats the implicit negative
                val wrong = when (h) {
                    ReflexHeads.KIND -> o.snapshotKind
                    ReflexHeads.AREA -> o.area
                    ReflexHeads.URGENT -> if (o.priority >= 3) "yes" else null
                    else -> null
                } ?: continue
                out += ReflexLabel(itemId, h, wrong, negative = true, text = o.text, source = o.source, atMs = o.atMs)
            }
        }
        return out
    }

    private fun decode(e: Events) = upcasters.upcastToLatest(e.type, e.v.toInt(), e.payload).second

    private fun kotlinx.serialization.json.JsonElement.str(): String? = (this as? JsonPrimitive)?.contentOrNull

    private object Hlc0 {
        fun wall(hlc: String): Long = hlc.substringBefore('-').toLong()
    }

    companion object {
        const val REFLEX_ACTOR_PREFIX = "reflex:"
    }
}

/**
 * Nightly / on-demand trainer (ARCHITECTURE §13, Night Mind step "G retrain Reflex heads").
 * Deterministic: same seed + same event log → same weights, temperatures and thresholds.
 * Heads live in device-local `local_reflex_heads` (see Retrieval.sq for why they are not event-sourced).
 */
class ReflexTrainer(
    private val database: VaultFlowDatabase,
    private val clockNowMs: () -> Long,
    private val iterations: Int = 250,
) {
    private val lock = Mutex()

    /** Slice 9c: one trained (not yet installed) head. Weights are `classes × (DIMS + 1)` f32. */
    class TrainedHead(
        val head: String,
        val classes: List<String>,
        val weights: FloatArray,
        val temp: Double,
        val tauAuto: Double,
        val tauAsk: Double,
        val metrics: HeadMetrics,
        val version: Long,
    ) {
        val weightBytes: ByteArray get() = VectorMath.encodeF32Le(weights)
    }

    /** Retrains every head in the hashed feature space AND installs it (cold start). Returns the per-head report. */
    suspend fun trainAll(): ReflexTrainReport {
        val (heads, report) = train()
        install(heads)
        return report
    }

    /**
     * Slice 9c: trains every head WITHOUT installing it, so a retrain becomes a candidate that must pass
     * the eval gates (ARCHITECTURE §15) before it can serve. Same determinism as [trainAll].
     */
    suspend fun train(minVersion: Long = 0L): Pair<List<TrainedHead>, ReflexTrainReport> = lock.withLock {
        val seeds = ReflexSeedData.parse()
        val labels = ReflexLabelMiner(database).mine()
        val q = database.retrievalQueries
        val prev = q.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList().associateBy { it.name }
        val reports = mutableListOf<HeadReport>()
        val trained = mutableListOf<TrainedHead>()
        for ((head, classes) in ReflexHeads.CLASSES) {
            val built = examplesFor(head, classes, seeds, labels)
            val examples = built.examples
            val userLabels = built.userLabels
            val negatives = built.negatives
            val (validation, train) = examples.partition { isValidation(it.key) }
            val raw = SoftmaxModel.train(classes, ReflexFeatures.DIMS, train, iterations = iterations)
            val temp = ReflexCalibration.fitTemperature(raw, validation.distinctBy { it.key })
            val model = raw.withTemperature(temp)
            val dedupValidation = validation.distinctBy { it.key }
            val preds = ReflexCalibration.predictions(model, dedupValidation)
            val th = ReflexCalibration.thresholds(preds, userLabels)
            val metrics = HeadMetrics(
                train = train.size,
                validation = dedupValidation.size,
                userLabels = userLabels,
                negatives = negatives,
                temperature = temp,
                validationAccuracy = if (preds.isEmpty()) 0.0 else preds.count { it.second }.toDouble() / preds.size,
                tauAuto = th.tauAuto,
                tauAsk = th.tauAsk,
                precisionAtAuto = ReflexCalibration.precisionAt(preds, th.tauAuto),
                coverageAtAuto = ReflexCalibration.coverageAt(preds, th.tauAuto),
                precisionAtAsk = ReflexCalibration.precisionAt(preds, th.tauAsk),
                coverageAtAsk = ReflexCalibration.coverageAt(preds, th.tauAsk),
            )
            val version = maxOf((prev[head]?.version ?: 0L) + 1, minVersion)
            trained += TrainedHead(head, classes, FloatArray(model.w.size) { model.w[it].toFloat() }, temp, th.tauAuto, th.tauAsk, metrics, version)
            reports += HeadReport(head, ReflexFeatures.HASH_SPACE, version, metrics)
        }
        trained to ReflexTrainReport(reports, seeds.size, labels.count { !it.negative }, labels.count { it.negative })
    }

    /** Writes heads into device-local `local_reflex_heads` (cold start, or a promoted / rolled-back version). */
    fun install(heads: List<TrainedHead>) {
        val q = database.retrievalQueries
        database.transaction {
            for (h in heads) {
                q.upsertReflexHead(
                    h.head, ReflexFeatures.HASH_SPACE, h.version, EventCodec.json.encodeToString(h.classes), h.weightBytes,
                    h.temp, h.tauAuto, h.tauAsk, EventCodec.json.encodeToString(h.metrics), clockNowMs(),
                )
            }
        }
    }

    /** Slice 9c gate input: the deduplicated held-out 20% for [head] under the current event log. */
    fun validationExamples(head: String): List<ReflexExample> {
        val classes = ReflexHeads.CLASSES[head] ?: return emptyList()
        val built = examplesFor(head, classes, ReflexSeedData.parse(), ReflexLabelMiner(database).mine())
        return built.examples.filter { isValidation(it.key) }.distinctBy { it.key }
    }

    private class Built(val examples: List<ReflexExample>, val userLabels: Int, val negatives: Int)

    private fun examplesFor(head: String, classes: List<String>, seeds: List<ReflexSeedData.Seed>, labels: List<ReflexLabel>): Built {
        val examples = mutableListOf<ReflexExample>()
        for ((i, s) in seeds.withIndex()) {
            val label = when (head) {
                ReflexHeads.KIND -> s.kind
                ReflexHeads.AREA -> s.area
                else -> s.urgent
            }
            // Seeds carry no real capture time: neutral context (noon, app source) so they teach text only.
            examples += ReflexExample("seed:$i", features(s.text, "app", SEED_CONTEXT_MS), classes.indexOf(label))
        }
        var userLabels = 0
        var negatives = 0
        for (l in labels) {
            if (l.head != head) continue
            val idx = classes.indexOf(l.label)
            if (idx < 0) continue
            val x = features(l.text, l.source, l.atMs)
            if (l.negative) negatives++ else userLabels++
            // Owner labels weigh 3× a synthetic seed.
            repeat(USER_WEIGHT) { examples += ReflexExample("user:${l.itemId}", x, idx, l.negative, fromUser = true) }
        }
        return Built(examples, userLabels, negatives)
    }

    companion object {
        const val USER_WEIGHT = 3

        /** 2026-01-01 06:30 UTC = 12:00 IST, a Thursday. Fixed so seed features are deterministic. */
        const val SEED_CONTEXT_MS = 1_767_249_000_000L

        fun features(text: String, source: String, atMs: Long): FloatArray =
            ReflexFeatures.build(ReflexFeatures.hashText(text), ReflexFeatures.context(atMs, source, text))

        /** Stable 80/20 split by FNV-1a of the example key. */
        fun isValidation(key: String): Boolean {
            var h = 0x811C9DC5.toInt()
            for (b in key.encodeToByteArray()) {
                h = h xor (b.toInt() and 0xFF)
                h *= 0x01000193
            }
            return (h.toLong() and 0xFFFFFFFFL) % 5L == 0L
        }
    }
}

/**
 * Capture-time Reflex inference (ARCHITECTURE §4 step 3, §13). Pure CPU on the hashed feature space,
 * microseconds per call, so capture never waits on a model. Every inference is logged to device-local
 * `local_reflex_log` as `(x_hash, head, p, decision)`: never the text.
 */
class ReflexClassifier(
    private val database: VaultFlowDatabase,
    private val clockNowMs: () -> Long,
) {
    private class Loaded(val model: SoftmaxModel, val tauAuto: Double, val tauAsk: Double, val version: Long)

    private var cache: Map<String, Loaded>? = null
    private val lock = Mutex()

    suspend fun reload() = lock.withLock { cache = null }

    suspend fun isReady(): Boolean = lock.withLock { loaded().isNotEmpty() }

    /**
     * Slice 9c (ARCHITECTURE §15): a candidate head served beside the active one. SHADOW: computed and
     * compared on every capture, never used. CANARY: used instead of the active head for 20% of captures,
     * chosen deterministically by the feature hash.
     */
    class Overlay(
        val versionId: String,
        val head: String,
        val model: SoftmaxModel,
        val tauAuto: Double,
        val tauAsk: Double,
        val version: Long,
        val canary: Boolean,
    )

    private var overlays: Map<String, Overlay> = emptyMap()

    /** Receives `(versionId, xHash, agree)` for each shadow comparison (device-local log only, never text). */
    var shadowSink: (String, String, Boolean) -> Unit = { _, _, _ -> }

    /** Canary share (percent of captures), FNV-1a of the feature hash. */
    var canaryPercent: Int = 20

    var canarySelector: (String, Int) -> Boolean = { _, _ -> false }

    suspend fun setOverlays(list: List<Overlay>) = lock.withLock { overlays = list.associateBy { it.head } }

    /** Null when no heads are trained yet (cold device before the first `trainAll()`). */
    suspend fun classify(text: String, source: String, atMs: Long): ReflexPrediction? = lock.withLock {
        val heads = loaded()
        if (heads.isEmpty()) return@withLock null
        val x = ReflexTrainer.features(text, source, atMs)
        val xh = xHash(x)
        val inCanary = canarySelector(xh, canaryPercent)
        val out = LinkedHashMap<String, HeadPrediction>()
        for ((name, active) in heads) {
            val activePred = predict(name, active.model, x, active.tauAuto, active.tauAsk, active.version)
            val ov = overlays[name]
            out[name] = when {
                ov == null -> activePred
                ov.canary && inCanary -> predict(name, ov.model, x, ov.tauAuto, ov.tauAsk, ov.version)
                ov.canary -> activePred
                else -> {
                    val s = predict(name, ov.model, x, ov.tauAuto, ov.tauAsk, ov.version)
                    shadowSink(ov.versionId, xh, s.label == activePred.label && s.decision == activePred.decision)
                    activePred
                }
            }
        }
        ReflexPrediction(xh, out, ReflexFeatures.HASH_SPACE)
    }

    private fun predict(name: String, model: SoftmaxModel, x: FloatArray, tauAuto: Double, tauAsk: Double, version: Long): HeadPrediction {
        val p = model.probs(x)
        val ranked = model.classes.indices.sortedWith(compareByDescending<Int> { p[it] }.thenBy { it }).map { model.classes[it] to p[it] }
        return HeadPrediction(name, ranked[0].first, ranked[0].second, ranked, tauAuto, tauAsk, version)
    }

    /** Logs one decision per head. `decisions` may override a head's decision (e.g. RULE_OVERRIDE). */
    fun log(prediction: ReflexPrediction, decisions: Map<String, ReflexDecision> = emptyMap()) {
        val now = clockNowMs()
        val q = database.retrievalQueries
        database.transaction {
            for ((name, h) in prediction.heads) {
                q.insertReflexLog(prediction.xHash, name, h.p, (decisions[name] ?: h.decision).code, h.version, now)
            }
        }
    }

    private fun loaded(): Map<String, Loaded> {
        cache?.let { return it }
        val rows = database.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
        val m = LinkedHashMap<String, Loaded>()
        // Canonical head order (kind, area, urgent) so actors / logs are stable.
        for (r in rows.sortedBy { ReflexHeads.CLASSES.keys.indexOf(it.name) }) {
            val classes = EventCodec.json.decodeFromString<List<String>>(r.classes)
            val w = VectorMath.decodeF32Le(r.weights)
            if (w.size != classes.size * (ReflexFeatures.DIMS + 1)) continue // stale feature layout: ignore until retrained
            m[r.name] = Loaded(SoftmaxModel(classes, ReflexFeatures.DIMS, DoubleArray(w.size) { w[it].toDouble() }, r.temp), r.tau_auto, r.tau_ask, r.version)
        }
        cache = m
        return m
    }

    companion object {
        fun xHash(x: FloatArray): String {
            val d = SHA256().digest(VectorMath.encodeF32Le(x))
            val hex = "0123456789abcdef"
            return buildString(16) {
                for (i in 0 until 8) {
                    val b = d[i].toInt() and 0xFF
                    append(hex[b ushr 4]).append(hex[b and 0x0F])
                }
            }
        }

        /** Actor for an item Reflex auto-filed, e.g. `reflex:kind+area@3`. */
        fun actorFor(autoHeads: List<String>, version: Long): Actor =
            Actor("${ReflexLabelMiner.REFLEX_ACTOR_PREFIX}${autoHeads.joinToString("+")}@$version")
    }
}
