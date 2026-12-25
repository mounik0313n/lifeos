package com.vaultflow.shared.brain.reflex

import com.vaultflow.shared.model.IstTime
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Reflex heads (ARCHITECTURE §13). `needs_llm`, `risky`, `auto_file_ok`, `nudge_now` are not built yet. */
object ReflexHeads {
    const val KIND = "kind"
    const val AREA = "area"
    const val URGENT = "urgent"

    val CLASSES: Map<String, List<String>> = linkedMapOf(
        KIND to listOf("task", "note", "reminder"),
        AREA to listOf("work", "health", "money", "home", "learning", "social", "personal"),
        URGENT to listOf("no", "yes"),
    )

    val QUESTIONS: Map<String, String> = mapOf(
        KIND to "Is this a task, a note or a reminder?",
        AREA to "Which area is this?",
    )
}

/**
 * Feature vector x = text part ⊕ context part (ARCHITECTURE §13).
 * Text part: either the 256-d EmbeddingGemma vector (space `emb:<model>`), or, when no embedder is
 * available (always at capture time, and on Android today), a 1024-bucket hashed char-3-gram + word-unigram
 * vector (space [HASH_SPACE], FNV-1a, sqrt-tf, L2-normalised). Heads are trained per space; vectors of
 * different spaces never mix.
 * Context part (13): hour sin/cos, weekday sin/cos (IST), source one-hot (7), log length, word count.
 */
object ReflexFeatures {
    const val HASH_SPACE = "hash1024"
    /** Hashed-text buckets. 1024, not 256: at 256 the area head collapsed to ~chance on validation. */
    const val TEXT_DIMS = 1024
    val SOURCES = listOf("app", "widget", "tile", "share", "voice", "desk", "other")
    val CONTEXT_DIMS = 4 + SOURCES.size + 2
    val DIMS = TEXT_DIMS + CONTEXT_DIMS

    fun embedSpace(modelId: String) = "emb:$modelId"

    fun hashText(text: String): FloatArray {
        val v = FloatArray(TEXT_DIMS)
        val lower = text.lowercase()
        val padded = " ${lower.trim()} "
        for (i in 0..padded.length - 3) bump(v, padded.substring(i, i + 3), 1f)
        val words = lower.split(' ', ',', '.', ':', ';', '!', '?', '\n', '\t').filter { it.isNotBlank() }
        for (w in words) bump(v, "w:$w", 2f)
        for (i in v.indices) v[i] = sqrt(v[i])
        return normalize(v)
    }

    fun context(atMs: Long, source: String, text: String): FloatArray {
        val dt = IstTime.toLocalDateTime(atMs)
        val out = FloatArray(CONTEXT_DIMS)
        val h = 2.0 * kotlin.math.PI * dt.hour / 24.0
        val d = 2.0 * kotlin.math.PI * dt.dayOfWeek.ordinal / 7.0
        out[0] = (sin(h) * 0.25).toFloat()
        out[1] = (cos(h) * 0.25).toFloat()
        out[2] = (sin(d) * 0.25).toFloat()
        out[3] = (cos(d) * 0.25).toFloat()
        val si = SOURCES.indexOf(normalizeSource(source)).let { if (it < 0) SOURCES.lastIndex else it }
        out[4 + si] = 0.25f
        out[4 + SOURCES.size] = (ln(1.0 + text.length) / 6.0).toFloat()
        out[5 + SOURCES.size] = (min(text.trim().split(' ').size, 30) / 30.0).toFloat()
        return out
    }

    fun build(textPart: FloatArray, context: FloatArray): FloatArray = textPart + context

    fun normalizeSource(source: String): String = when {
        source in SOURCES -> source
        source.startsWith("desk") -> "desk"
        source.contains("widget") -> "widget"
        source.contains("tile") -> "tile"
        else -> "other"
    }

    private fun bump(v: FloatArray, gram: String, w: Float) {
        var h = 0x811C9DC5.toInt()
        for (b in gram.encodeToByteArray()) {
            h = h xor (b.toInt() and 0xFF)
            h *= 0x01000193
        }
        v[(h.toLong() and 0xFFFFFFFFL).rem(TEXT_DIMS).toInt()] += w
    }

    private fun normalize(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        val n = sqrt(s)
        if (n < 1e-12) return v
        for (i in v.indices) v[i] = (v[i] / n).toFloat()
        return v
    }
}

/** One labelled example. A [negative] example says "the class [label] is WRONG" (undo of an auto-file). */
data class ReflexExample(val key: String, val x: FloatArray, val label: Int, val negative: Boolean = false, val fromUser: Boolean = false)

/**
 * Multinomial logistic regression with L2 (ARCHITECTURE §13), pure Kotlin, deterministic (full-batch
 * gradient descent with momentum, fixed iterations, no randomness). Weights are `classes × (dims + 1)`,
 * the last column is the bias. Negative examples use the complementary-label loss `-log(1 - p_label)`.
 */
class SoftmaxModel(val classes: List<String>, val dims: Int, val w: DoubleArray, val temperature: Double = 1.0) {
    init {
        require(w.size == classes.size * (dims + 1)) { "weight size mismatch" }
    }

    fun logits(x: FloatArray): DoubleArray {
        val k = classes.size
        val z = DoubleArray(k)
        val stride = dims + 1
        for (c in 0 until k) {
            var s = w[c * stride + dims]
            val base = c * stride
            for (i in 0 until dims) s += w[base + i] * x[i]
            z[c] = s
        }
        return z
    }

    fun probs(x: FloatArray, temp: Double = temperature): DoubleArray = softmax(logits(x), temp)

    fun withTemperature(t: Double) = SoftmaxModel(classes, dims, w, t)

    companion object {
        fun softmax(z: DoubleArray, temp: Double): DoubleArray {
            var m = Double.NEGATIVE_INFINITY
            for (v in z) m = max(m, v / temp)
            val e = DoubleArray(z.size) { exp(z[it] / temp - m) }
            val s = e.sum()
            for (i in e.indices) e[i] /= s
            return e
        }

        fun train(
            classes: List<String>,
            dims: Int,
            examples: List<ReflexExample>,
            l2: Double = 1e-3,
            iterations: Int = 300,
            learningRate: Double = 0.8,
            momentum: Double = 0.9,
        ): SoftmaxModel {
            val k = classes.size
            val stride = dims + 1
            val w = DoubleArray(k * stride)
            val vel = DoubleArray(w.size)
            val g = DoubleArray(w.size)
            if (examples.isEmpty()) return SoftmaxModel(classes, dims, w)
            val n = examples.size.toDouble()
            // Hashed text features are sparse (~50 of 1037 non-zero): iterate non-zeros only.
            val nzIdx = examples.map { ex -> (0 until dims).filter { ex.x[it] != 0f }.toIntArray() }
            val nzVal = examples.mapIndexed { e, ex -> DoubleArray(nzIdx[e].size) { ex.x[nzIdx[e][it]].toDouble() } }
            val z = DoubleArray(k)
            repeat(iterations) {
                g.fill(0.0)
                for ((e, ex) in examples.withIndex()) {
                    val idx = nzIdx[e]
                    val v = nzVal[e]
                    for (c in 0 until k) {
                        val base = c * stride
                        var s = w[base + dims]
                        for (t in idx.indices) s += w[base + idx[t]] * v[t]
                        z[c] = s
                    }
                    val p = softmax(z, 1.0)
                    val c = ex.label
                    for (j in 0 until k) {
                        val dz = if (!ex.negative) {
                            p[j] - (if (j == c) 1.0 else 0.0)
                        } else {
                            val pc = min(p[c], 1.0 - 1e-6)
                            pc * ((if (j == c) 1.0 else 0.0) - p[j]) / (1.0 - pc)
                        }
                        if (dz == 0.0) continue
                        val base = j * stride
                        for (t in idx.indices) g[base + idx[t]] += dz * v[t]
                        g[base + dims] += dz
                    }
                }
                for (i in w.indices) {
                    val isBias = i % stride == dims
                    val grad = g[i] / n + (if (isBias) 0.0 else l2 * w[i])
                    vel[i] = momentum * vel[i] - learningRate * grad
                    w[i] += vel[i]
                }
            }
            return SoftmaxModel(classes, dims, w)
        }
    }
}

data class Thresholds(val tauAuto: Double, val tauAsk: Double)

/** Temperature scaling + τ thresholds on the held-out split (ARCHITECTURE §13). */
object ReflexCalibration {
    const val AUTO_PRECISION = 0.95
    const val ASK_PRECISION = 0.70
    const val COLD_START_TAU_AUTO = 0.97
    const val TAU_AUTO_FLOOR = 0.95 // §21 reflex.tau_auto_floor
    /** User labels needed before τ_auto may drop below the cold-start 0.97. */
    const val COLD_START_USER_LABELS = 50
    const val MIN_SUPPORT = 5
    /** τ value meaning "never" (p ≤ 1). */
    const val NEVER = 1.01

    /** Grid search of T on validation NLL (positives only). Deterministic. */
    fun fitTemperature(model: SoftmaxModel, validation: List<ReflexExample>): Double {
        val pos = validation.filter { !it.negative }
        if (pos.isEmpty()) return 1.0
        val logits = pos.map { model.logits(it.x) }
        var best = 1.0
        var bestNll = Double.MAX_VALUE
        for (i in 0..80) {
            val t = exp(ln(0.05) + (ln(10.0) - ln(0.05)) * i / 80.0)
            var nll = 0.0
            for ((j, ex) in pos.withIndex()) nll -= ln(max(SoftmaxModel.softmax(logits[j], t)[ex.label], 1e-12))
            if (nll < bestNll - 1e-12) {
                bestNll = nll
                best = t
            }
        }
        return best
    }

    /** (p, correct) of the top class on each positive validation example, after calibration. */
    fun predictions(model: SoftmaxModel, validation: List<ReflexExample>): List<Pair<Double, Boolean>> =
        validation.filter { !it.negative }.map { ex ->
            val p = model.probs(ex.x)
            var top = 0
            for (i in p.indices) if (p[i] > p[top]) top = i
            p[top] to (top == ex.label)
        }

    /** Smallest p whose "≥ p" set has precision ≥ [target] (and ≥ [MIN_SUPPORT] examples); [NEVER] if none. */
    fun smallestThreshold(preds: List<Pair<Double, Boolean>>, target: Double): Double {
        val sorted = preds.sortedByDescending { it.first }
        var correct = 0
        var best = NEVER
        for ((i, pr) in sorted.withIndex()) {
            if (pr.second) correct++
            val count = i + 1
            val nextSame = i + 1 < sorted.size && sorted[i + 1].first == pr.first
            if (nextSame) continue
            if (count >= MIN_SUPPORT && correct.toDouble() / count >= target) best = pr.first
        }
        return best
    }

    fun thresholds(preds: List<Pair<Double, Boolean>>, userLabels: Int): Thresholds {
        val floor = if (userLabels < COLD_START_USER_LABELS) COLD_START_TAU_AUTO else TAU_AUTO_FLOOR
        val auto = max(floor, smallestThreshold(preds, AUTO_PRECISION)).coerceAtMost(NEVER)
        val ask = min(smallestThreshold(preds, ASK_PRECISION), auto)
        return Thresholds(auto, ask)
    }

    fun precisionAt(preds: List<Pair<Double, Boolean>>, tau: Double): Double? {
        val sel = preds.filter { it.first >= tau }
        return if (sel.isEmpty()) null else sel.count { it.second }.toDouble() / sel.size
    }

    fun coverageAt(preds: List<Pair<Double, Boolean>>, tau: Double): Double =
        if (preds.isEmpty()) 0.0 else preds.count { it.first >= tau }.toDouble() / preds.size
}
