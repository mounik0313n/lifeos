package com.vaultflow.shared.brain.selfupdate

import com.vaultflow.shared.brain.FewShotExample
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.store.Brain_versions
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256

/**
 * ARCHITECTURE §15 "What can change: prompts, few-shot examples, Reflex weights, thresholds and model files.
 * Code, tools, gates and policies can't." Enforced BY TYPE: these four are the only components, and
 * [BrainArtifact] (sealed) has exactly one subtype per component. There is no artifact type that can carry
 * code, a tool, a gate or a policy, so the pipeline has nothing to apply them with.
 */
enum class BrainComponent(val code: String) {
    PLANNER_PROMPT("planner_prompt"),
    FEW_SHOT("few_shot"),
    REFLEX_HEAD("reflex_head"),
    MODEL_FILE("model_file"),
    ;

    /** Prompt and few-shot candidates need an owner approval card before shadow (§15). */
    val needsOwnerApproval: Boolean get() = this == PLANNER_PROMPT || this == FEW_SHOT

    /** Prompt / few-shot apply to every device; Reflex heads and model files are device-specific. */
    val isShared: Boolean get() = this == PLANNER_PROMPT || this == FEW_SHOT

    companion object {
        fun of(code: String): BrainComponent? = entries.firstOrNull { it.code == code }
    }
}

enum class VersionStage(val code: String) {
    CANDIDATE("candidate"),
    SHADOW("shadow"),
    CANARY("canary"),
    ACTIVE("active"),
    RETIRED("retired"),
    REJECTED("rejected"),
    ROLLED_BACK("rolled_back"),
    ;

    companion object {
        fun of(code: String): VersionStage = entries.firstOrNull { it.code == code } ?: CANDIDATE

        /** The only transitions the pipeline will emit. */
        val ALLOWED: Map<VersionStage, Set<VersionStage>> = mapOf(
            CANDIDATE to setOf(CANDIDATE, SHADOW, REJECTED, ACTIVE),
            SHADOW to setOf(CANARY, REJECTED, ROLLED_BACK),
            CANARY to setOf(ACTIVE, ROLLED_BACK),
            ACTIVE to setOf(RETIRED, ROLLED_BACK),
            RETIRED to setOf(ACTIVE),
            REJECTED to emptySet(),
            ROLLED_BACK to emptySet(),
        )
    }
}

@Serializable
sealed interface BrainArtifact {
    val component: BrainComponent
    val key: String
}

/** Planner instructions (the TOOLS block is always appended from code). */
@Serializable
@SerialName("planner_prompt")
data class PromptArtifact(val instructions: String) : BrainArtifact {
    override val component: BrainComponent get() = BrainComponent.PLANNER_PROMPT
    override val key: String get() = BrainArtifacts.PLANNER_KEY
}

@Serializable
@SerialName("few_shot")
data class FewShotArtifact(val examples: List<FewShotExample>) : BrainArtifact {
    override val component: BrainComponent get() = BrainComponent.FEW_SHOT
    override val key: String get() = BrainArtifacts.PLANNER_KEY
}

/** Reflex head metadata; the weights (f32 LE) live in `local_brain_blobs` under [weightsHash]. */
@Serializable
@SerialName("reflex_head")
data class ReflexHeadArtifact(
    val head: String,
    val featureSpace: String,
    val headVersion: Long,
    val classes: List<String>,
    val weightsHash: String,
    val temp: Double,
    val tauAuto: Double,
    val tauAsk: Double,
    val metricsJson: String,
) : BrainArtifact {
    override val component: BrainComponent get() = BrainComponent.REFLEX_HEAD
    override val key: String get() = head
}

/** A model file verified by the installer against the pinned manifest (by id + sha256). */
@Serializable
@SerialName("model_file")
data class ModelFileArtifact(
    val modelId: String,
    val version: String,
    val sha256: String,
    val size: Long,
    val file: String,
) : BrainArtifact {
    override val component: BrainComponent get() = BrainComponent.MODEL_FILE
    override val key: String get() = modelId
}

object BrainArtifacts {
    const val PLANNER_KEY = "planner"
    const val SCOPE_ALL = "*"
    const val MAX_INSTRUCTIONS_CHARS = 6000
    const val MAX_FEW_SHOTS = 8

    val json: Json = Json {
        classDiscriminator = "kind"
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    fun encode(a: BrainArtifact): String = json.encodeToString(BrainArtifact.serializer(), a)

    fun decode(text: String): BrainArtifact = json.decodeFromString(BrainArtifact.serializer(), text)

    fun decodeOrNull(text: String): BrainArtifact? = runCatching { decode(text) }.getOrNull()

    fun sha256Hex(bytes: ByteArray): String {
        val d = SHA256().digest(bytes)
        val hex = "0123456789abcdef"
        return buildString(d.size * 2) {
            for (b in d) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4]).append(hex[v and 0x0F])
            }
        }
    }

    fun hash(a: BrainArtifact): String = sha256Hex(encode(a).encodeToByteArray())
}

/** One decoded `brain_versions` row. */
data class BrainVersion(
    val id: String,
    val component: BrainComponent,
    val key: String,
    val scope: String,
    val node: String,
    val parent: String?,
    val artifactHash: String,
    val artifact: BrainArtifact?,
    val reason: String,
    val approval: String,
    val stage: VersionStage,
    val stageAt: Long,
    val stageReason: String,
    val evalReport: EvalReport?,
    val createdAt: Long,
    /** HLC text of the stage group: ties between two "active" rows go to the newest stage change. */
    val stageHlc: String,
) {
    /** Short tag recorded in `agent_runs.skill_ver` (`p=<tag>;f=<tag>`). */
    val tag: String get() = id.takeLast(12)

    companion object {
        fun from(row: Brain_versions): BrainVersion? {
            val component = BrainComponent.of(row.component) ?: return null
            val fh = runCatching { BrainArtifacts.json.decodeFromString<Map<String, String>>(row.field_hlc) }.getOrDefault(emptyMap())
            return BrainVersion(
                id = row.id, component = component, key = row.comp_key, scope = row.scope, node = row.node, parent = row.parent,
                artifactHash = row.artifact_hash, artifact = BrainArtifacts.decodeOrNull(row.artifact), reason = row.reason,
                approval = row.approval, stage = VersionStage.of(row.stage), stageAt = row.stage_at, stageReason = row.stage_reason,
                evalReport = row.eval_report.takeIf { it.isNotBlank() }?.let { EvalReport.decodeOrNull(it) },
                createdAt = row.created_at, stageHlc = fh["stage"].orEmpty(),
            )
        }
    }
}

/**
 * Resolves which version serves each component on THIS node: rows scoped `*` or to [node]. If two rows
 * are `active` for the same (component, key) (two devices promoted concurrently), the newer stage change
 * wins deterministically. No active row = the built-in version (`builtin` tag).
 */
class BrainVersionResolver(private val node: String) {
    data class Slot(val active: BrainVersion?, val canary: BrainVersion?, val shadow: BrainVersion?)

    fun applicable(all: List<BrainVersion>): List<BrainVersion> =
        all.filter { it.scope == BrainArtifacts.SCOPE_ALL || it.scope == node }

    fun slot(all: List<BrainVersion>, component: BrainComponent, key: String): Slot {
        val mine = applicable(all).filter { it.component == component && it.key == key }
        fun newest(stage: VersionStage) = mine.filter { it.stage == stage }.maxWithOrNull(compareBy({ it.stageHlc }, { it.id }))
        return Slot(newest(VersionStage.ACTIVE), newest(VersionStage.CANARY), newest(VersionStage.SHADOW))
    }

    /** Prompt set built from the active (or given override) prompt + few-shot versions. */
    fun promptSet(
        all: List<BrainVersion>,
        promptOverride: BrainVersion? = null,
        fewShotOverride: BrainVersion? = null,
    ): PlannerPromptSet {
        val p = promptOverride ?: slot(all, BrainComponent.PLANNER_PROMPT, BrainArtifacts.PLANNER_KEY).active
        val f = fewShotOverride ?: slot(all, BrainComponent.FEW_SHOT, BrainArtifacts.PLANNER_KEY).active
        val pa = p?.artifact as? PromptArtifact
        val fa = f?.artifact as? FewShotArtifact
        return PlannerPromptSet(
            instructions = pa?.instructions ?: PlannerPromptSet.BUILTIN.instructions,
            instructionsTag = if (pa != null) p.tag else PlannerPromptSet.BUILTIN_TAG,
            fewShots = fa?.examples ?: PlannerPromptSet.BUILTIN.fewShots,
            fewShotsTag = if (fa != null) f.tag else PlannerPromptSet.BUILTIN_TAG,
        )
    }

    companion object {
        /** Deterministic canary selection by request hash: FNV-1a(inputHash) % 100 < [percent]. */
        fun inCanary(inputHash: String, percent: Int): Boolean {
            var h = 0x811C9DC5.toInt()
            for (b in inputHash.encodeToByteArray()) {
                h = h xor (b.toInt() and 0xFF)
                h *= 0x01000193
            }
            return (h.toLong() and 0xFFFFFFFFL) % 100L < percent
        }
    }
}
