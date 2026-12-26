package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.skills.SkillSignals
import kotlinx.serialization.Serializable
import kotlin.math.ln

/*
 * Work ↔ plan alignment (lane work-plan-sync, owner decision 2026-12-26, docs/plans/work-plan-sync.md).
 * A small DETERMINISTIC model (no LLM) that learns, from the owner's own behaviour, which laptop activity belongs
 * to which task / project:
 *  - positive evidence: buckets seen during a plan block the owner then marked done (block Done or task done);
 *  - strong labels: "This was for X" / "Not work" on a session (`work.label` signals, USER provenance, synced);
 *  - similarity fallback: IDF-weighted token overlap between window title / repo and task / project titles.
 * Everything here is pure (no clock, no I/O); [WorkAlignmentService] feeds it from the read models.
 */

/** One owner label: [target] = `item` | `project` | `not_work` | `clear` (undo of an earlier label). */
@Serializable
data class WorkLabelData(
    val app: String,
    val repo: String? = null,
    /** Window title for normal apps; null for private apps (then [titleHash] is set). */
    val title: String? = null,
    val titleHash: String? = null,
    /** The session the label covers, [fromMs, toMs) UTC ms (bucket starts). */
    val fromMs: Long,
    val toMs: Long,
    val target: String,
    val itemId: String? = null,
    val projectId: String? = null,
) {
    companion object {
        const val ITEM = "item"
        const val PROJECT = "project"
        const val NOT_WORK = "not_work"
        const val CLEAR = "clear"
    }
}

/** A projected label: [atMs] orders labels (the newest one for a session wins). */
data class WorkLabel(val id: String, val atMs: Long, val data: WorkLabelData) {
    /** Title-or-hash key used to match sessions (private titles match by hash only). */
    val titleKey: String get() = AlignmentFeatures.titleKey(data.title, data.titleHash)

    fun covers(a: WorkActivity): Boolean =
        WorkBucketing.normalizeApp(a.app) == WorkBucketing.normalizeApp(data.app) &&
            AlignmentFeatures.titleKey(a.title, a.titleHash) == titleKey &&
            a.bucketStartMs >= data.fromMs && a.bucketStartMs < data.toMs
}

/** A task the owner could have been working on (today's planned tasks first, then other open tasks). */
data class AlignTask(
    val id: String,
    val title: String,
    val projectId: String? = null,
    val projectTitle: String? = null,
    val planned: Boolean = false,
)

enum class MatchStatus { MATCHED, PROJECT, UNRELATED, NOT_WORK }
enum class MatchSource { LABEL, LEARNED, SIMILAR, NONE }

/** What the model thinks one activity was. [itemId] null + [projectId] set = project-level match. */
data class BucketMatch(
    val status: MatchStatus,
    val itemId: String? = null,
    val projectId: String? = null,
    val score: Double = 0.0,
    val source: MatchSource = MatchSource.NONE,
) {
    val isWork: Boolean get() = status == MatchStatus.MATCHED || status == MatchStatus.PROJECT

    /** True when this activity belongs to the block's task (or the block task's project). */
    fun alignedWith(block: CurrentBlock): Boolean = isWork &&
        ((block.itemId != null && itemId == block.itemId) || (block.projectId != null && projectId == block.projectId))

    companion object {
        val UNRELATED = BucketMatch(MatchStatus.UNRELATED)
    }
}

/** Feature extraction (pure). Weights: repo and exact private hash are strong, app is weak, hour is a hint. */
object AlignmentFeatures {
    const val W_APP = 0.6
    const val W_REPO = 1.5
    const val W_TOKEN = 1.0
    const val W_HASH = 1.5
    const val W_HOUR = 0.3

    /** Words that say nothing about the work (browser / editor chrome, filler words). */
    private val STOP = setOf(
        "the", "and", "for", "with", "from", "your", "you", "new", "tab", "page", "untitled", "window", "home",
        "google", "chrome", "microsoft", "edge", "brave", "mozilla", "firefox", "opera", "vivaldi", "visual", "studio",
        "code", "intellij", "idea", "explorer", "file", "files", "edit", "view", "help", "app", "main", "local",
        "http", "https", "www", "com", "org", "net", "html", "index",
    )

    fun titleKey(title: String?, titleHash: String?): String = titleHash?.let { "#$it" } ?: (title ?: "").trim().lowercase()

    /** Light stemming so "onboarding" ~ "onboard", "tests" ~ "test". */
    fun stem(t: String): String = when {
        t.length > 6 && t.endsWith("ing") -> t.dropLast(3)
        t.length > 5 && t.endsWith("ed") -> t.dropLast(2)
        t.length > 5 && t.endsWith("es") -> t.dropLast(2)
        t.length > 4 && t.endsWith("s") && !t.endsWith("ss") -> t.dropLast(1)
        else -> t
    }

    /** Lower-case word tokens (letters / digits, any script), ≥ 3 chars, no stop words, not all digits. */
    fun tokens(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        val out = LinkedHashSet<String>()
        val sb = StringBuilder()
        fun flush() {
            if (sb.length >= 3) {
                val w = sb.toString()
                if (w !in STOP && !w.all { it.isDigit() }) out += stem(w)
            }
            sb.clear()
        }
        var prev = ' '
        for (ch in text) {
            // Split on anything that is not a letter/digit, and on camelCase humps ("SyncRetry" → sync, retry).
            if (!ch.isLetterOrDigit()) flush()
            else {
                if (ch.isUpperCase() && prev.isLowerCase()) flush()
                sb.append(ch.lowercaseChar())
            }
            prev = ch
        }
        flush()
        return out
    }

    /**
     * The repo of a bucket: the configured repo root's name, else the project the IDE / terminal title names
     * ([WorkContext], lane skills-work-real). Private apps have no title, so never an inferred one.
     */
    fun repoOf(a: WorkActivity): String? = a.repo?.takeIf { it.isNotBlank() } ?: if (a.isPrivate) null else WorkContext.projectOf(a.app, a.title)

    /** Tokens of a bucket: title words (never for private apps) + repo / project name parts. */
    fun bucketTokens(a: WorkActivity): Set<String> =
        (if (a.isPrivate) emptySet() else tokens(a.title)) + tokens(repoOf(a)?.replace('-', ' ')?.replace('_', ' '))

    /** Skill domains of a bucket (Kotlin, Android, Git …) from the app, repo and non-private title. */
    fun skillKeys(a: WorkActivity): Set<String> = SkillSignals.workKeys(a.app, if (a.isPrivate) null else a.title, repoOf(a))

    /** Weighted feature map of one activity. Private apps contribute app + exact title hash only. */
    fun of(a: WorkActivity): Map<String, Double> {
        val f = LinkedHashMap<String, Double>()
        f["app:" + WorkBucketing.normalizeApp(a.app)] = W_APP
        repoOf(a)?.let { f["repo:" + it.lowercase()] = W_REPO }
        if (a.titleHash != null) f["hash:" + a.titleHash.take(16)] = W_HASH
        else for (t in tokens(a.title)) f["tok:$t"] = W_TOKEN
        f["hour:" + IstTime.toLocalDateTime(a.bucketStartMs).hour] = W_HOUR
        return f
    }

    fun ofLabel(l: WorkLabelData, atMs: Long): Map<String, Double> =
        of(WorkActivity(l.fromMs.takeIf { it > 0 } ?: atMs, l.app, l.title, l.titleHash, l.repo, null, 0))
}

/** Target keys of the model. */
object AlignTargets {
    fun item(id: String) = "i:$id"
    fun project(id: String) = "p:$id"
    const val NOT_WORK = "none"
}

/** One training example: [features] → every key in [targets], with [weight] (labels are strong). */
data class AlignmentExample(val features: Map<String, Double>, val targets: List<String>, val weight: Double)

/**
 * Feature → target association table, learned by counting (rebuildable from the read models at any time).
 * score(t | F) = Σ_f w_f · conf_f · P(t | f) / (Σ_seen w_f + ¼ Σ_unseen w_f), conf_f = n_f / (n_f + 1).
 */
class AlignmentModel private constructor(
    private val assoc: Map<String, Map<String, Double>>,
    private val totals: Map<String, Double>,
    /** Number of examples learned from (labels + done-block evidence). */
    val examples: Int,
    val labels: Int,
) {
    fun score(features: Map<String, Double>, target: String): Double {
        var num = 0.0
        var den = 0.0
        for ((f, w) in features) {
            val n = totals[f] ?: 0.0
            if (n <= 0.0) {
                den += w * 0.25
                continue
            }
            den += w
            val p = (assoc[f]?.get(target) ?: 0.0) / n
            num += w * (n / (n + 1.0)) * p
        }
        return if (den <= 0.0) 0.0 else (num / den).coerceIn(0.0, 1.0)
    }

    companion object {
        val EMPTY = AlignmentModel(emptyMap(), emptyMap(), 0, 0)

        fun train(examples: List<AlignmentExample>, labelCount: Int = 0): AlignmentModel {
            val assoc = HashMap<String, HashMap<String, Double>>()
            val totals = HashMap<String, Double>()
            for (ex in examples) {
                if (ex.weight <= 0.0 || ex.targets.isEmpty()) continue
                for (f in ex.features.keys) {
                    totals[f] = (totals[f] ?: 0.0) + ex.weight
                    val m = assoc.getOrPut(f) { HashMap() }
                    for (t in ex.targets.distinct()) m[t] = (m[t] ?: 0.0) + ex.weight
                }
            }
            return AlignmentModel(assoc, totals, examples.size, labelCount)
        }
    }
}

/** Classifies one activity against the candidate tasks (pure). */
object AlignmentClassifier {
    const val MATCH_MIN = 0.3
    const val NOT_WORK_MIN = 0.35
    private const val PROJECT_FACTOR = 0.85
    private const val SIM_FACTOR = 0.9
    private const val BLOCK_BONUS = 1.15
    private const val WORD_HIT = 0.6
    /** Cold-start hint: the bucket and the task name the same skill (an IDE on `.kt` files ~ "Kotlin flow cleanup"). */
    const val DOMAIN_HIT = 0.4

    /** IDF over the candidate tasks' tokens (rarer words weigh more). */
    fun idf(tasks: List<AlignTask>): Map<String, Double> {
        val df = HashMap<String, Int>()
        for (t in tasks) for (tok in taskTokens(t)) df[tok] = (df[tok] ?: 0) + 1
        val n = tasks.size.coerceAtLeast(1)
        return df.mapValues { (_, d) -> ln(1.0 + n.toDouble() / d) }
    }

    fun taskTokens(t: AlignTask): Set<String> = AlignmentFeatures.tokens(t.title) + AlignmentFeatures.tokens(t.projectTitle)

    /** Skill domains each candidate task names (title + project title), computed once per day. */
    fun taskSkills(tasks: List<AlignTask>): Map<String, Set<String>> =
        tasks.associate { it.id to SkillSignals.catalogKeys(listOfNotNull(it.title, it.projectTitle).joinToString(" ")) }

    /**
     * Noisy-OR over the task words that also appear in the bucket's title / repo: each shared word adds
     * [WORD_HIT] scaled by how distinctive it is among today's tasks (IDF relative to the rarest word).
     */
    fun similarity(bucketTokens: Set<String>, task: AlignTask, idf: Map<String, Double>): Double {
        val tt = taskTokens(task)
        if (tt.isEmpty() || bucketTokens.isEmpty()) return 0.0
        val maxIdf = idf.values.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
        var miss = 1.0
        for (t in tt) if (t in bucketTokens) miss *= 1.0 - WORD_HIT * ((idf[t] ?: maxIdf) / maxIdf).coerceIn(0.0, 1.0)
        return (1.0 - miss).coerceIn(0.0, 1.0)
    }

    /** The newest label covering [a] that is not a `clear`, or null. */
    fun labelFor(a: WorkActivity, labels: List<WorkLabel>): WorkLabel? =
        labels.filter { it.covers(a) }.maxWithOrNull(compareBy<WorkLabel>({ it.atMs }, { it.id }))?.takeIf { it.data.target != WorkLabelData.CLEAR }

    fun classify(
        a: WorkActivity,
        tasks: List<AlignTask>,
        model: AlignmentModel,
        labels: List<WorkLabel>,
        idf: Map<String, Double> = idf(tasks),
        /** The plan block this bucket lies in (breaks ties toward the planned task). */
        context: CurrentBlock? = null,
        skills: Map<String, Set<String>> = taskSkills(tasks),
    ): BucketMatch {
        labelFor(a, labels)?.let { l ->
            val d = l.data
            return when (d.target) {
                WorkLabelData.NOT_WORK -> BucketMatch(MatchStatus.NOT_WORK, score = 1.0, source = MatchSource.LABEL)
                WorkLabelData.ITEM -> BucketMatch(
                    MatchStatus.MATCHED, d.itemId, d.projectId ?: tasks.firstOrNull { it.id == d.itemId }?.projectId, 1.0, MatchSource.LABEL,
                )
                else -> BucketMatch(MatchStatus.PROJECT, null, d.projectId, 1.0, MatchSource.LABEL)
            }
        }
        val (best, bestScore, bestSource) = rank(a, tasks, model, idf, context, skills)
        val features = AlignmentFeatures.of(a)
        val notWork = model.score(features, AlignTargets.NOT_WORK)
        return when {
            notWork >= NOT_WORK_MIN && notWork > bestScore -> BucketMatch(MatchStatus.NOT_WORK, score = notWork, source = MatchSource.LEARNED)
            best != null && bestScore >= MATCH_MIN -> BucketMatch(MatchStatus.MATCHED, best.id, best.projectId, bestScore, bestSource)
            else -> BucketMatch(MatchStatus.UNRELATED, score = bestScore)
        }
    }

    /** The best candidate task for [a] and its score, whatever the threshold (also the Work screen's one-tap question). */
    fun rank(
        a: WorkActivity,
        tasks: List<AlignTask>,
        model: AlignmentModel,
        idf: Map<String, Double> = idf(tasks),
        context: CurrentBlock? = null,
        skills: Map<String, Set<String>> = taskSkills(tasks),
    ): Triple<AlignTask?, Double, MatchSource> {
        val features = AlignmentFeatures.of(a)
        val tokens = AlignmentFeatures.bucketTokens(a)
        val bucketSkills = if (skills.values.any { it.isNotEmpty() }) AlignmentFeatures.skillKeys(a) else emptySet()
        var best: AlignTask? = null
        var bestScore = 0.0
        var bestSource = MatchSource.NONE
        for (t in tasks) {
            val learned = maxOf(
                model.score(features, AlignTargets.item(t.id)),
                t.projectId?.let { PROJECT_FACTOR * model.score(features, AlignTargets.project(it)) } ?: 0.0,
            )
            val domain = if (bucketSkills.isNotEmpty() && skills[t.id].orEmpty().any { it in bucketSkills }) DOMAIN_HIT else 0.0
            val sim = SIM_FACTOR * maxOf(similarity(tokens, t, idf), domain)
            var combined = 1.0 - (1.0 - learned) * (1.0 - sim)
            if (context != null && context.itemId == t.id) combined = (combined * BLOCK_BONUS).coerceAtMost(1.0)
            if (combined > bestScore + 1e-9) {
                best = t
                bestScore = combined
                bestSource = if (learned >= sim) MatchSource.LEARNED else MatchSource.SIMILAR
            }
        }
        return Triple(best, bestScore, bestSource)
    }
}
