package com.vaultflow.shared.brain.selfupdate

import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.brain.FewShotExample
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanParser
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.VersionedPlanner
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.brain.reflex.HeadMetrics
import com.vaultflow.shared.brain.reflex.ReflexClassifier
import com.vaultflow.shared.brain.reflex.ReflexFeatures
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexLabelMiner
import com.vaultflow.shared.brain.reflex.ReflexTrainReport
import com.vaultflow.shared.brain.reflex.ReflexTrainer
import com.vaultflow.shared.brain.reflex.SoftmaxModel
import com.vaultflow.shared.events.BrainVersionProposedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.night.NightWindow
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SelfUpdateCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** ARCHITECTURE §15 timings and thresholds (injectable for tests; defaults are the spec's). */
data class SelfUpdateConfig(
    val shadowMs: Long = DAY_MS,
    val canaryMs: Long = 2 * DAY_MS,
    val monitorMs: Long = 7 * DAY_MS,
    val keepRetiredMs: Long = 30 * DAY_MS,
    val canaryPercent: Int = 20,
    val minSamples: Int = 5,
    val minShadowSamples: Int = 3,
    /** "worse by > 25% relative" (plus an absolute floor so 1 event in 5 cannot trip it alone). */
    val degradeRelative: Double = 0.25,
    val degradeAbsolute: Double = 0.05,
    val maxShadowInvalid: Double = 0.25,
    val requestRetentionMs: Long = 90 * DAY_MS,
) {
    companion object {
        const val DAY_MS = 86_400_000L
    }
}

/** Composition-root inputs for the self-update pipeline (Desk: in-memory SQLCipher sandbox + nanoTime). */
class SelfUpdateWiring(
    val sandboxFactory: (suspend () -> VaultFlowDatabase)?,
    val latencyClock: () -> Long,
    val config: SelfUpdateConfig = SelfUpdateConfig(),
    /** Desk: advance stages on this period (Night Mind "H" arrives in 9b). Null = only on demand. */
    val autoAdvanceEveryMs: Long? = null,
)

sealed interface ProposeResult {
    data class Proposed(val versionId: String) : ProposeResult
    data class Refused(val code: String) : ProposeResult
}

/** Per-version outcome counts used by canary / monitor comparisons (structural only). */
data class RateSample(val n: Int, val rejected: Int, val undone: Int, val validatorErrors: Int) {
    fun rate(k: Int) = if (n == 0) 0.0 else k.toDouble() / n
    val rejectionRate: Double get() = rate(rejected)
    val undoRate: Double get() = rate(undone)
    val validatorRate: Double get() = rate(validatorErrors)
}

/**
 * Slice 9c self-updating brain (ARCHITECTURE §15): candidate → eval gates → (owner approval for prompt /
 * few-shot) → shadow (1 day, beside active, no effect) → canary (2 days, 20% of eligible requests by
 * request hash) → promote (old kept 30 days) → monitor 7 days → auto-rollback + incident when worse by
 * > 25% relative. Every state change is an event through [EventStore.append]; only this node advances
 * the versions it proposed. Code, tools, gates and policies have no version type, so they cannot change.
 */
class SelfUpdateService(
    private val database: VaultFlowDatabase,
    private val store: EventStore,
    private val node: String,
    private val clockNowMs: () -> Long,
    private val latencyClock: () -> Long,
    private val runner: EvalRunner,
    /** The composition root's real planner (Desk: `LlmPlanner`). Null / not versioned = prompt gates fail closed. */
    private val plannerProvider: () -> Planner?,
    private val contextProvider: () -> List<ContextRow>,
    private val trainer: ReflexTrainer,
    private val classifier: ReflexClassifier,
    val config: SelfUpdateConfig = SelfUpdateConfig(),
) {
    private val sq = database.selfUpdateQueries
    private val resolver = BrainVersionResolver(node)
    private val lock = Mutex()

    init {
        classifier.canaryPercent = config.canaryPercent
        classifier.canarySelector = { xh, pct -> BrainVersionResolver.inCanary(xh, pct) }
        classifier.shadowSink = { vid, xh, agree -> sq.insertShadowLog(vid, xh, if (agree) 1L else 0L, 1L, 0L, clockNowMs()) }
    }

    fun versions(): List<BrainVersion> = sq.selectAllBrainVersions().executeAsList().mapNotNull { BrainVersion.from(it) }

    fun version(id: String): BrainVersion? = sq.selectBrainVersionById(id).executeAsOneOrNull()?.let { BrainVersion.from(it) }

    fun activePromptSet(): PlannerPromptSet = resolver.promptSet(versions())

    // ---------------------------------------------------------------------------------------------
    // Serving (Ask path): canary selection, attribution, shadow
    // ---------------------------------------------------------------------------------------------

    /** Planner + `skill_ver` tag for one request: canary set for 20% of request hashes, else active. */
    fun plannerFor(base: Planner, request: String): Pair<Planner, String> {
        val vp = base as? VersionedPlanner ?: return base to LEGACY_SKILL_VER
        val all = versions()
        val p = resolver.slot(all, BrainComponent.PLANNER_PROMPT, BrainArtifacts.PLANNER_KEY)
        val f = resolver.slot(all, BrainComponent.FEW_SHOT, BrainArtifacts.PLANNER_KEY)
        val canary = (p.canary != null || f.canary != null) && BrainVersionResolver.inCanary(inputHash(request), config.canaryPercent)
        val set = resolver.promptSet(all, if (canary) p.canary else null, if (canary) f.canary else null)
        return vp.withPrompt(set) to set.tag
    }

    /** After a run: keep the owner's request (device-local, USER provenance) and run any shadow version. */
    suspend fun afterRun(base: Planner, request: String, runId: String, runShadow: Boolean = true) {
        val now = clockNowMs()
        val hash = inputHash(request)
        sq.upsertAgentRequest(hash, request, EventCodec.encodeCaps(listOf(CapSource.USER)), now)
        sq.deleteAgentRequestsBefore(now - config.requestRetentionMs)
        if (!runShadow) return
        val vp = base as? VersionedPlanner ?: return
        val all = versions()
        val p = resolver.slot(all, BrainComponent.PLANNER_PROMPT, BrainArtifacts.PLANNER_KEY).shadow
        val f = resolver.slot(all, BrainComponent.FEW_SHOT, BrainArtifacts.PLANNER_KEY).shadow
        val shadows = listOfNotNull(p, f)
        if (shadows.isEmpty()) return
        val mainTools = sq.selectAgentRunById(runId).executeAsOneOrNull()
            ?.let { runCatching { EventCodec.json.decodeFromString(Plan.serializer(), it.plan).steps.map { s -> s.tool } }.getOrNull() }
        val t0 = latencyClock()
        val plan = try {
            vp.withPrompt(resolver.promptSet(all, p, f)).plan(request, contextProvider())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val ms = (latencyClock() - t0).coerceAtLeast(0L)
        val agree = plan != null && mainTools != null && plan.steps.map { it.tool } == mainTools
        for (s in shadows) sq.insertShadowLog(s.id, hash, if (agree) 1L else 0L, if (plan != null) 1L else 0L, ms, clockNowMs())
    }

    // ---------------------------------------------------------------------------------------------
    // Proposals
    // ---------------------------------------------------------------------------------------------

    suspend fun proposePrompt(instructions: String, reason: String, actor: Actor = Actor.USER): ProposeResult {
        val text = instructions.trim()
        if (text.isEmpty()) return ProposeResult.Refused("empty")
        if (text.length > BrainArtifacts.MAX_INSTRUCTIONS_CHARS) return ProposeResult.Refused("too_long")
        // The TOOLS block is always generated from code; a prompt that tries to carry its own is refused.
        if (text.lines().any { it.trim().equals("TOOLS:", ignoreCase = true) }) return ProposeResult.Refused("tools_block_not_allowed")
        if (text == activePromptSet().instructions.trim()) return ProposeResult.Refused("same_as_active")
        return propose(PromptArtifact(text), reason, actor)
    }

    /** Few-shot examples must be USER-provenance only and valid plans (strict parser + static check). */
    suspend fun proposeFewShots(examples: List<FewShotExample>, reason: String, actor: Actor = Actor.USER): ProposeResult {
        if (examples.isEmpty() || examples.size > BrainArtifacts.MAX_FEW_SHOTS) return ProposeResult.Refused("count")
        if (examples.any { !it.isUserOnly }) return ProposeResult.Refused("non_user_provenance")
        if (examples.any { PlanParser.parse(it.assistant) !is PlanParser.Parsed.Ok }) return ProposeResult.Refused("invalid_plan")
        return propose(FewShotArtifact(examples), reason, actor)
    }

    /** A verified model file (ModelInstaller) becomes a candidate; it serves only after its gates pass. */
    suspend fun proposeModelFile(modelId: String, version: String, sha256: String, size: Long, file: String): ProposeResult =
        propose(ModelFileArtifact(modelId, version, sha256, size, file), "model_installed", Actor.SYSTEM)

    /**
     * Night Mind "G": retrain Reflex. Cold start (no heads yet) installs directly, as in 9a. Otherwise every
     * retrained head becomes a CANDIDATE that goes straight to its gates (never skipping them).
     */
    suspend fun retrainReflex(): ReflexTrainReport = lock.withLock {
        val installed = database.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
        if (installed.isEmpty()) {
            val report = trainer.trainAll()
            classifier.reload()
            registerReflexBaselines()
            return@withLock report
        }
        registerReflexBaselines()
        val minVersion = versions().filter { it.component == BrainComponent.REFLEX_HEAD && it.scope == node }
            .mapNotNull { (it.artifact as? ReflexHeadArtifact)?.headVersion }.maxOrNull()?.plus(1) ?: 0L
        val (heads, report) = trainer.train(minVersion)
        for (h in heads) {
            val id = proposeReflexHeadLocked(h, "retrain") ?: continue
            gatesLocked(id)
        }
        report
    }

    /**
     * Proposes one trained head as a candidate (weights into local_brain_blobs) and runs its gates.
     * [explicit] = a deliberate one-off proposal (tests, tools): it may supersede an in-flight candidate.
     * Automatic producers (Judge nudges, retrain) pass false and obey [automaticRefusal].
     */
    suspend fun proposeReflexHead(h: ReflexTrainer.TrainedHead, reason: String, explicit: Boolean = true): String? = lock.withLock {
        registerReflexBaselines()
        val id = proposeReflexHeadLocked(h, reason, automatic = !explicit) ?: return@withLock null
        gatesLocked(id)
        id
    }

    private suspend fun proposeReflexHeadLocked(h: ReflexTrainer.TrainedHead, reason: String, automatic: Boolean = true): String? {
        val bytes = h.weightBytes
        val wHash = BrainArtifacts.sha256Hex(bytes)
        val a = ReflexHeadArtifact(
            h.head, ReflexFeatures.HASH_SPACE, h.version, h.classes, wHash, h.temp, h.tauAuto, h.tauAsk,
            EventCodec.json.encodeToString(HeadMetrics.serializer(), h.metrics),
        )
        if (automatic && automaticRefusal(a) != null) return null
        sq.upsertBrainBlob(wHash, bytes, clockNowMs())
        return (proposeUnlocked(a, reason, Actor.SYSTEM, automatic = automatic) as? ProposeResult.Proposed)?.versionId
    }

    /**
     * §15 churn guard for AUTOMATIC proposals (Night Mind F/G, Settings "Retrain", a new model file). Null = may
     * propose. Otherwise the refusal code:
     * - `same_artifact`: this node already proposed (or runs) the same content for this slot, at any stage. A
     *   Reflex head's content is its weights + calibration (its version number is a counter, not content), so a
     *   retrain over an unchanged log never becomes a "new" candidate;
     * - `in_flight`: a candidate / shadow / canary for this slot is still being evaluated; superseding it
     *   would reset its shadow / canary clock so it could never be promoted;
     * - `already_proposed_tonight`: at most one automatic candidate per slot per night (IST night day).
     * Past `brain_versions` are history and stay; this only stops new ones.
     */
    private fun automaticRefusal(a: BrainArtifact): String? {
        val scope = if (a.component.isShared) BrainArtifacts.SCOPE_ALL else node
        val slot = versions().filter { it.component == a.component && it.key == a.key && it.scope == scope && it.node == node }
        val key = contentKey(a)
        if (slot.any { it.artifact?.let(::contentKey) == key }) return REFUSED_SAME_ARTIFACT
        val now = clockNowMs()
        if (slot.any { inFlightLimitMs(it.stage)?.let { limit -> now - it.stageAt <= limit } == true }) return REFUSED_IN_FLIGHT
        if (a.component != BrainComponent.MODEL_FILE) {
            val tonight = NightWindow.nightDay(now)
            val proposedTonight = slot.any {
                it.reason != REASON_BASELINE && !it.reason.startsWith(REASON_OWNER_PREFIX) && NightWindow.nightDay(it.createdAt) == tonight
            }
            if (proposedTonight) return REFUSED_TONIGHT
        }
        return null
    }

    /**
     * How long an in-flight stage protects its slot from automatic proposals: its planned length plus a day of
     * grace. A version stuck past that (e.g. a Reflex shadow that never got samples) may be superseded by the
     * next night's candidate, so the pipeline cannot wedge forever. Null = not in flight.
     */
    private fun inFlightLimitMs(stage: VersionStage): Long? = when (stage) {
        VersionStage.CANDIDATE -> SelfUpdateConfig.DAY_MS
        VersionStage.SHADOW -> config.shadowMs + SelfUpdateConfig.DAY_MS
        VersionStage.CANARY -> config.canaryMs + SelfUpdateConfig.DAY_MS
        else -> null
    }

    private fun contentKey(a: BrainArtifact): String = when (a) {
        is ReflexHeadArtifact -> "reflex|${a.head}|${a.featureSpace}|${a.classes.joinToString(",")}|${a.weightsHash}|${a.temp}|${a.tauAuto}|${a.tauAsk}"
        else -> BrainArtifacts.hash(a)
    }

    /** Registers the currently installed heads as `active` versions so a promotion has a rollback target. */
    private suspend fun registerReflexBaselines() {
        val all = versions()
        for (r in database.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()) {
            if (resolver.slot(all, BrainComponent.REFLEX_HEAD, r.name).active != null) continue
            val wHash = BrainArtifacts.sha256Hex(r.weights)
            sq.upsertBrainBlob(wHash, r.weights, clockNowMs())
            val classes = EventCodec.json.decodeFromString(ListSerializer(String.serializer()), r.classes)
            val a = ReflexHeadArtifact(r.name, r.feature_space, r.version, classes, wHash, r.temp, r.tau_auto, r.tau_ask, r.metrics)
            proposeUnlocked(a, REASON_BASELINE, Actor.SYSTEM, initialStage = VersionStage.ACTIVE)
        }
    }

    /** Owner proposals (Actor.USER) are deliberate; anything else is automatic and obeys [automaticRefusal]. */
    private suspend fun propose(a: BrainArtifact, reason: String, actor: Actor): ProposeResult =
        lock.withLock { proposeUnlocked(a, reason, actor, automatic = actor != Actor.USER) }

    private suspend fun proposeUnlocked(
        a: BrainArtifact,
        reason: String,
        actor: Actor,
        initialStage: VersionStage = VersionStage.CANDIDATE,
        automatic: Boolean = false,
    ): ProposeResult {
        if (automatic && initialStage == VersionStage.CANDIDATE) automaticRefusal(a)?.let { return ProposeResult.Refused(it) }
        val now = clockNowMs()
        val scope = if (a.component.isShared) BrainArtifacts.SCOPE_ALL else node
        val all = versions()
        val slot = resolver.slot(all, a.component, a.key)
        // A newer candidate supersedes any older one still in the pipeline for the same slot.
        if (initialStage == VersionStage.CANDIDATE) {
            for (old in all) {
                if (old.component != a.component || old.key != a.key || old.scope != scope || old.node != node) continue
                when (old.stage) {
                    VersionStage.CANDIDATE, VersionStage.SHADOW -> changeStage(old, VersionStage.REJECTED, "superseded", null, Actor.SYSTEM)
                    VersionStage.CANARY -> changeStage(old, VersionStage.ROLLED_BACK, "superseded", null, Actor.SYSTEM)
                    else -> Unit
                }
            }
        }
        val id = Id.uuidv7(now)
        val payload = BrainVersionProposedPayload(
            component = a.component.code, key = a.key, scope = scope, parent = slot.active?.id,
            artifactHash = BrainArtifacts.hash(a), artifact = BrainArtifacts.encode(a), reason = reason,
            approval = if (a.component.needsOwnerApproval && initialStage == VersionStage.CANDIDATE) APPROVAL_PENDING else APPROVAL_NOT_REQUIRED,
            stage = initialStage.code,
        )
        store.append(listOf(SelfUpdateCommand.Propose(id, payload)), actor)
        return ProposeResult.Proposed(id.value)
    }

    // ---------------------------------------------------------------------------------------------
    // Owner decisions
    // ---------------------------------------------------------------------------------------------

    /** Owner approval card → approve. A prompt / few-shot enters shadow only once approved AND gates passed. */
    suspend fun approve(id: String): Boolean = lock.withLock {
        val v = version(id) ?: return@withLock false
        if (!v.component.needsOwnerApproval || v.approval != APPROVAL_PENDING || v.stage != VersionStage.CANDIDATE) return@withLock false
        store.append(listOf(SelfUpdateCommand.DecideApproval(Id(id), approved = true)), Actor.USER)
        if (v.evalReport?.pass == true) changeStage(version(id)!!, VersionStage.SHADOW, "owner_approved", null, Actor.USER)
        true
    }

    suspend fun reject(id: String): Boolean = lock.withLock {
        val v = version(id) ?: return@withLock false
        if (v.stage != VersionStage.CANDIDATE) return@withLock false
        if (v.component.needsOwnerApproval && v.approval == APPROVAL_PENDING) {
            store.append(listOf(SelfUpdateCommand.DecideApproval(Id(id), approved = false)), Actor.USER)
        }
        changeStage(v, VersionStage.REJECTED, "owner_rejected", null, Actor.USER)
        true
    }

    /**
     * Manual "Roll back to previous": the active version → rolled_back and its parent (if still kept) →
     * active; no parent = the built-in version serves again. Recorded as Irreversible stage events with a
     * clear reason (`manual_rollback`); re-proposing the version reverts it (through the gates again).
     */
    suspend fun rollbackToPrevious(component: BrainComponent, key: String): Boolean = lock.withLock {
        val active = resolver.slot(versions(), component, key).active ?: return@withLock false
        rollbackActive(active, "manual_rollback", Actor.USER, incident = false)
        true
    }

    // ---------------------------------------------------------------------------------------------
    // Gates
    // ---------------------------------------------------------------------------------------------

    /** Night Mind "H" / Desk "Run eval gates now": runs every suite for [candidateId] and records the report. */
    suspend fun runGates(candidateId: String): EvalReport? = lock.withLock { gatesLocked(candidateId) }

    /** Runs gates for every candidate of this node that has no report yet (or [all] = re-run all). */
    suspend fun runPendingGates(all: Boolean = false): List<Pair<String, EvalReport>> = lock.withLock {
        versions().filter { it.stage == VersionStage.CANDIDATE && it.node == node && (all || it.evalReport == null) }
            .sortedBy { it.createdAt }
            .mapNotNull { v -> gatesLocked(v.id)?.let { v.id to it } }
    }

    private suspend fun gatesLocked(id: String): EvalReport? {
        val v = version(id) ?: return null
        if (v.stage != VersionStage.CANDIDATE || v.node != node) return null
        val now = clockNowMs()
        val report = when (val a = v.artifact) {
            is PromptArtifact, is FewShotArtifact -> {
                val base = plannerProvider() as? VersionedPlanner
                if (base == null) {
                    EvalReport(false, "no_versioned_planner", at = now)
                } else {
                    val all = versions()
                    val candidateSet = if (a is PromptArtifact) resolver.promptSet(all, promptOverride = v) else resolver.promptSet(all, fewShotOverride = v)
                    runner.plannerGates(base, candidateSet, resolver.promptSet(all), contextProvider, now)
                }
            }
            is ReflexHeadArtifact -> {
                val cand = headModel(a)
                if (cand == null) {
                    EvalReport(false, "weights_missing", at = now)
                } else {
                    val activeRow = database.selfUpdateQueries.selectReflexHeadRow(a.head, ReflexFeatures.HASH_SPACE).executeAsOneOrNull()
                    val active = activeRow?.let {
                        val classes = EventCodec.json.decodeFromString(ListSerializer(String.serializer()), it.classes)
                        EvalRunner.HeadModel(model(classes, it.weights, it.temp) ?: return@let null, it.tau_auto, it.tau_ask)
                    }
                    runner.reflexGates(a.head, cand, active, now)
                }
            }
            // Desk has one GPU slot and no second executor for a candidate model file: it stays a candidate
            // (never served) until a node that can run the golden + safety suites on it evaluates it.
            is ModelFileArtifact -> EvalReport(false, "pending_candidate_executor", at = now)
            null -> EvalReport(false, "unknown_artifact", at = now)
        }
        val fresh = version(id) ?: return report
        when {
            report.code == "pending_candidate_executor" ->
                changeStage(fresh, VersionStage.CANDIDATE, report.code, report, Actor.SYSTEM)
            !report.pass -> changeStage(fresh, VersionStage.REJECTED, report.code, report, Actor.SYSTEM)
            fresh.component.needsOwnerApproval && fresh.approval != APPROVAL_APPROVED ->
                changeStage(fresh, VersionStage.CANDIDATE, "gates_pass_awaiting_owner", report, Actor.SYSTEM)
            else -> changeStage(fresh, VersionStage.SHADOW, "gates_pass", report, Actor.SYSTEM)
        }
        applyReflexOverlays()
        return report
    }

    // ---------------------------------------------------------------------------------------------
    // Stage machine
    // ---------------------------------------------------------------------------------------------

    /** Night Mind "H": advances every version this node proposed. Returns `versionId:from>to:reason` lines. */
    suspend fun advanceStages(nowMs: Long): List<String> = lock.withLock {
        val out = mutableListOf<String>()
        for (v in versions().filter { it.node == node }.sortedBy { it.createdAt }) {
            val cur = version(v.id) ?: continue
            val line = advanceOne(cur, nowMs)
            if (line != null) out += "${cur.id}:${cur.stage.code}>$line"
        }
        applyReflexOverlays()
        out
    }

    private suspend fun advanceOne(v: BrainVersion, now: Long): String? {
        val elapsed = now - v.stageAt
        when (v.stage) {
            VersionStage.CANDIDATE -> {
                val approved = !v.component.needsOwnerApproval || v.approval == APPROVAL_APPROVED
                if (v.evalReport?.pass == true && approved) return changeStage(v, VersionStage.SHADOW, "gates_pass", null, Actor.SYSTEM)
            }
            VersionStage.SHADOW -> {
                if (elapsed < config.shadowMs) return null
                val s = sq.selectShadowStats(v.id).executeAsOne()
                if (s.n < config.minShadowSamples) return null
                val invalid = 1.0 - (s.valid ?: 0L).toDouble() / s.n
                if (invalid > config.maxShadowInvalid) {
                    return rollbackCandidate(v, "shadow_invalid")
                }
                return changeStage(v, VersionStage.CANARY, "shadow_ok:agree=${EvalRunner.fmt((s.agreed ?: 0L).toDouble() / s.n)}", null, Actor.SYSTEM)
            }
            VersionStage.CANARY -> {
                val (cand, base) = samples(v, v.stageAt, now + 1)
                degraded(cand, base)?.let { return rollbackCandidate(v, "canary_degraded:$it") }
                if (elapsed >= config.canaryMs && cand.n >= config.minSamples) return promote(v)
            }
            VersionStage.ACTIVE -> {
                if (v.stageReason != REASON_PROMOTED || elapsed >= config.monitorMs) return null
                val (cand, _) = samples(v, v.stageAt, now + 1)
                val parent = v.parent?.let { version(it) }
                val base = baselineOfParent(v, parent)
                degraded(cand, base)?.let { return rollbackActive(v, "monitor_degraded:$it", Actor.SYSTEM, incident = true) }
            }
            VersionStage.RETIRED -> {
                if (elapsed > config.keepRetiredMs) {
                    val a = v.artifact as? ReflexHeadArtifact ?: return null
                    val stillUsed = versions().any { it.id != v.id && it.stage != VersionStage.RETIRED && (it.artifact as? ReflexHeadArtifact)?.weightsHash == a.weightsHash }
                    if (!stillUsed && sq.selectBrainBlob(a.weightsHash).executeAsOneOrNull() != null) sq.deleteBrainBlob(a.weightsHash)
                }
            }
            VersionStage.REJECTED, VersionStage.ROLLED_BACK -> Unit
        }
        return null
    }

    private suspend fun promote(v: BrainVersion): String {
        resolver.slot(versions(), v.component, v.key).active?.let { old ->
            if (old.id != v.id) changeStage(old, VersionStage.RETIRED, "superseded_by:${v.tag}", null, Actor.SYSTEM)
        }
        if (v.artifact is ReflexHeadArtifact) installReflex(v.artifact)
        return changeStage(v, VersionStage.ACTIVE, REASON_PROMOTED, null, Actor.SYSTEM)
    }

    private suspend fun rollbackCandidate(v: BrainVersion, reason: String): String {
        val line = changeStage(v, VersionStage.ROLLED_BACK, reason, null, Actor.SYSTEM)
        recordIncident(v, reason)
        return line
    }

    private suspend fun rollbackActive(v: BrainVersion, reason: String, actor: Actor, incident: Boolean): String {
        val line = changeStage(v, VersionStage.ROLLED_BACK, reason, null, actor)
        val parent = v.parent?.let { version(it) }
        if (parent != null && parent.stage == VersionStage.RETIRED) {
            changeStage(parent, VersionStage.ACTIVE, "restored_after:${v.tag}", null, actor)
            (parent.artifact as? ReflexHeadArtifact)?.let { installReflex(it) }
        }
        if (incident) recordIncident(v, reason)
        return line
    }

    private suspend fun changeStage(v: BrainVersion, to: VersionStage, reason: String, report: EvalReport?, actor: Actor): String {
        store.append(listOf(SelfUpdateCommand.ChangeStage(Id(v.id), v.stage.code, to.code, reason, report?.encode())), actor)
        return "${to.code}:$reason"
    }

    /** Auto-rollback incident: device-local `local_incidents` row + a `local_warnings` card (never synced `cards`). */
    private fun recordIncident(v: BrainVersion, reason: String) {
        val now = clockNowMs()
        val component = "brain:${v.component.code}"
        val fingerprint = BrainArtifacts.sha256Hex("$component|${reason.substringBefore(':')}".encodeToByteArray()).take(16)
        database.transaction {
            sq.insertIncident("inc:${v.id}", fingerprint, component, "warning", 1L, "auto_rollback", "closed", now, now)
            database.vaultFlowQueries.insertWarningIfAbsent(
                id = "brain_rollback:${v.id}", kind = WARNING_KIND, scope = v.id, severity = "warning",
                message_code = "brain_rollback:${v.component.code}:${v.tag}:$reason", created_at = now,
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Metrics (structural: run outcomes, decision counts, undo counts)
    // ---------------------------------------------------------------------------------------------

    /** Candidate vs baseline samples in [from, to). Planner: agent runs by tag. Reflex: auto-filed items by version. */
    fun samples(v: BrainVersion, from: Long, to: Long): Pair<RateSample, RateSample> = when (v.component) {
        BrainComponent.PLANNER_PROMPT, BrainComponent.FEW_SHOT -> {
            val runs = sq.selectAgentRunsBetween(from, to).executeAsList()
            val mine = ArrayList<String>()
            val others = ArrayList<String>()
            for (r in runs) {
                val tags = PlannerPromptSet.parseTag(r.skill_ver) ?: continue
                val t = if (v.component == BrainComponent.PLANNER_PROMPT) tags.first else tags.second
                if (t == v.tag) mine += r.id else others += r.id
            }
            plannerSample(mine) to plannerSample(others)
        }
        BrainComponent.REFLEX_HEAD -> {
            val a = v.artifact as? ReflexHeadArtifact
            val activeVer = resolver.slot(versions(), BrainComponent.REFLEX_HEAD, v.key).active?.let { (it.artifact as? ReflexHeadArtifact)?.headVersion }
            if (a == null) RateSample(0, 0, 0, 0) to RateSample(0, 0, 0, 0) else {
                reflexSample(a.head, a.headVersion, from, to) to
                    (if (activeVer != null && activeVer != a.headVersion) reflexSample(a.head, activeVer, from, to) else RateSample(0, 0, 0, 0))
            }
        }
        BrainComponent.MODEL_FILE -> RateSample(0, 0, 0, 0) to RateSample(0, 0, 0, 0)
    }

    /** Monitor baseline: the parent's (or built-in's) own runs in the [monitorMs] before this promotion. */
    private fun baselineOfParent(v: BrainVersion, parent: BrainVersion?): RateSample = when (v.component) {
        BrainComponent.PLANNER_PROMPT, BrainComponent.FEW_SHOT -> {
            val parentTag = parent?.tag ?: PlannerPromptSet.BUILTIN_TAG
            val runs = sq.selectAgentRunsBetween(v.stageAt - config.monitorMs, v.stageAt).executeAsList().filter { r ->
                val tags = PlannerPromptSet.parseTag(r.skill_ver) ?: return@filter false
                (if (v.component == BrainComponent.PLANNER_PROMPT) tags.first else tags.second) == parentTag
            }
            plannerSample(runs.map { it.id })
        }
        BrainComponent.REFLEX_HEAD -> {
            val pv = (parent?.artifact as? ReflexHeadArtifact)?.headVersion
            val a = v.artifact as? ReflexHeadArtifact
            if (pv == null || a == null) RateSample(0, 0, 0, 0) else reflexSample(a.head, pv, v.stageAt - config.monitorMs, v.stageAt)
        }
        BrainComponent.MODEL_FILE -> RateSample(0, 0, 0, 0)
    }

    private fun plannerSample(runIds: List<String>): RateSample {
        var rej = 0
        var undo = 0
        var invalid = 0
        for (id in runIds) {
            if (sq.countOwnerRejectedActionsForRun(id).executeAsOne() > 0L) rej++
            if (sq.countUndoneEventsOfSaga(id).executeAsOne() > 0L) undo++
            val r = sq.selectAgentRunById(id).executeAsOneOrNull() ?: continue
            if (r.outcome == "planner_failed" || r.outcome == "static_check_failed" || r.trace.contains("\"decision\":\"gate_reject\"")) invalid++
        }
        return RateSample(runIds.size, rej, undo, invalid)
    }

    private fun reflexSample(head: String, version: Long, from: Long, to: Long): RateSample {
        var n = 0
        var undone = 0
        for (r in sq.selectReflexItemCreations().executeAsList()) {
            val at = r.hlc.substringBefore('-').toLongOrNull() ?: continue
            if (at < from || at >= to) continue
            val spec = r.actor.removePrefix(ReflexLabelMiner.REFLEX_ACTOR_PREFIX)
            val heads = spec.substringBefore('@').split('+')
            val ver = spec.substringAfter('@', "").toLongOrNull() ?: continue
            if (head !in heads || ver != version) continue
            n++
            if (r.undos > 0L) undone++
        }
        return RateSample(n, 0, undone, 0)
    }

    /** Null = fine. Otherwise the metric that got worse by > 25% relative (and ≥ the absolute floor). */
    fun degraded(c: RateSample, b: RateSample): String? {
        if (c.n < config.minSamples || b.n < config.minSamples) return null
        val metrics = listOf(
            "rejection_rate" to (c.rejectionRate to b.rejectionRate),
            "undo_rate" to (c.undoRate to b.undoRate),
            "validator_errors" to (c.validatorRate to b.validatorRate),
        )
        for ((name, pair) in metrics) {
            val (cr, br) = pair
            if (cr > br * (1.0 + config.degradeRelative) && cr - br >= config.degradeAbsolute) return name
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Reflex plumbing
    // ---------------------------------------------------------------------------------------------

    private fun model(classes: List<String>, weights: ByteArray, temp: Double): SoftmaxModel? {
        val w = VectorMath.decodeF32Le(weights)
        if (w.size != classes.size * (ReflexFeatures.DIMS + 1)) return null
        return SoftmaxModel(classes, ReflexFeatures.DIMS, DoubleArray(w.size) { w[it].toDouble() }, temp)
    }

    private fun headModel(a: ReflexHeadArtifact): EvalRunner.HeadModel? {
        val bytes = sq.selectBrainBlob(a.weightsHash).executeAsOneOrNull() ?: return null
        val m = model(a.classes, bytes, a.temp) ?: return null
        return EvalRunner.HeadModel(m, a.tauAuto, a.tauAsk)
    }

    private suspend fun installReflex(a: ReflexHeadArtifact) {
        val bytes = sq.selectBrainBlob(a.weightsHash).executeAsOneOrNull() ?: return
        val metrics = runCatching { EventCodec.json.decodeFromString(HeadMetrics.serializer(), a.metricsJson) }.getOrNull()
            ?: HeadMetrics(0, 0, 0, 0, a.temp, 0.0, a.tauAuto, a.tauAsk, null, 0.0, null, 0.0)
        trainer.install(listOf(ReflexTrainer.TrainedHead(a.head, a.classes, VectorMath.decodeF32Le(bytes), a.temp, a.tauAuto, a.tauAsk, metrics, a.headVersion)))
        classifier.reload()
    }

    /** Pushes this node's shadow / canary Reflex versions into the classifier. */
    suspend fun applyReflexOverlays() {
        val list = versions().filter {
            it.component == BrainComponent.REFLEX_HEAD && it.scope == node && (it.stage == VersionStage.SHADOW || it.stage == VersionStage.CANARY)
        }.mapNotNull { v ->
            val a = v.artifact as? ReflexHeadArtifact ?: return@mapNotNull null
            if (a.head !in ReflexHeads.CLASSES) return@mapNotNull null
            val hm = headModel(a) ?: return@mapNotNull null
            ReflexClassifier.Overlay(v.id, a.head, hm.model, a.tauAuto, a.tauAsk, a.headVersion, canary = v.stage == VersionStage.CANARY)
        }
        classifier.setOverlays(list)
    }

    // ---------------------------------------------------------------------------------------------
    // Judge (structural traces only) → few-shot candidates + Reflex threshold nudges
    // ---------------------------------------------------------------------------------------------

    /** Night Mind "F": judge yesterday's runs; materialize at most one few-shot candidate (needs owner approval). */
    suspend fun judgeAndPropose(sinceMs: Long): JudgeOutcome {
        val traces = StructuralTraceExtractor(database).extract(sinceMs)
        val reflexStats = StructuralTraceExtractor(database).reflexStats()
        val active = activePromptSet()
        val verdict = BrainJudge.judge(traces, reflexStats, BrainJudge.coveredPatterns(active.fewShots))
        var fewShot: ProposeResult? = null
        // A few-shot already in the pipeline (awaiting the owner, shadow or canary) is never superseded by the
        // nightly Judge: that would reset its shadow/canary clock every night so it could never be promoted.
        val inFlight = versions().any {
            it.component == BrainComponent.FEW_SHOT && it.node == node &&
                (it.stage == VersionStage.CANDIDATE || it.stage == VersionStage.SHADOW || it.stage == VersionStage.CANARY)
        }
        if (verdict.fewShotRunIds.isNotEmpty() && inFlight) {
            fewShot = ProposeResult.Refused("few_shot_in_flight")
        } else if (verdict.fewShotRunIds.isNotEmpty()) {
            val built = FewShotCandidateBuilder(database).build(verdict.fewShotRunIds)
            if (built.isNotEmpty()) {
                val merged = (active.fewShots + built).takeLast(BrainArtifacts.MAX_FEW_SHOTS)
                fewShot = proposeFewShots(merged, "judge:${verdict.fewShotRunIds.size}_runs", Actor.SYSTEM)
            }
        }
        val nudged = mutableListOf<String>()
        for (n in verdict.reflexNudges) {
            val activeV = resolver.slot(versions(), BrainComponent.REFLEX_HEAD, n.head).active ?: continue
            val a = activeV.artifact as? ReflexHeadArtifact ?: continue
            val bytes = sq.selectBrainBlob(a.weightsHash).executeAsOneOrNull() ?: continue
            val metrics = runCatching { EventCodec.json.decodeFromString(HeadMetrics.serializer(), a.metricsJson) }.getOrNull() ?: continue
            val maxVer = versions().filter { it.component == BrainComponent.REFLEX_HEAD && it.scope == node }
                .mapNotNull { (it.artifact as? ReflexHeadArtifact)?.headVersion }.maxOrNull() ?: a.headVersion
            val tau = (a.tauAuto + n.delta).coerceIn(ReflexCalibrationBounds.MIN_TAU, ReflexCalibrationBounds.MAX_TAU)
            val h = ReflexTrainer.TrainedHead(a.head, a.classes, VectorMath.decodeF32Le(bytes), a.temp, tau, minOf(a.tauAsk, tau), metrics.copy(tauAuto = tau), maxVer + 1)
            proposeReflexHead(h, "judge_nudge:${n.reason}", explicit = false)?.let { nudged += it }
        }
        return JudgeOutcome(verdict, fewShot, nudged)
    }

    data class JudgeOutcome(val verdict: JudgeVerdict, val fewShot: ProposeResult?, val nudgedReflexVersions: List<String>)

    private object ReflexCalibrationBounds {
        const val MIN_TAU = 0.95
        const val MAX_TAU = 1.01
    }

    companion object {
        const val LEGACY_SKILL_VER = "1"
        const val APPROVAL_PENDING = "pending"
        const val APPROVAL_APPROVED = SelfUpdateCommand.APPROVED
        const val APPROVAL_NOT_REQUIRED = "not_required"
        const val REASON_PROMOTED = "promoted"
        const val REASON_BASELINE = "baseline"
        private const val REASON_OWNER_PREFIX = "owner"
        const val REFUSED_SAME_ARTIFACT = "same_artifact"
        const val REFUSED_IN_FLIGHT = "in_flight"
        const val REFUSED_TONIGHT = "already_proposed_tonight"
        const val WARNING_KIND = "brain_rollback"

        fun inputHash(request: String): String = BrainArtifacts.sha256Hex(request.encodeToByteArray())
    }
}
