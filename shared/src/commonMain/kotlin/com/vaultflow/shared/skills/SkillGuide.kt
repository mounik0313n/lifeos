package com.vaultflow.shared.skills

import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmMessage
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.LlmRole
import kotlinx.coroutines.CancellationException

/** What the LLM may see: USER-provenance skill names + numbers. No repo names, goal titles, notes or signals. */
data class SkillGuideFacts(
    val profile: String?,
    val readinessPct: Int,
    val gaps: List<Triple<String, Int, Int>>, // (skill, current, target), USER-provenance names only
    val minutesLast4Weeks: Int,
    val actions: List<String>,
)

/**
 * Coach phrasing for the Skills screen. The deterministic [SkillEngine.nextActions] text is always available;
 * the local model may only re-phrase it into a short encouraging paragraph, from [facts] built here (USER-only).
 * A failure / timeout / empty answer falls back to the code text.
 */
object SkillGuide {
    fun facts(view: SkillsView): SkillGuideFacts {
        val byId = view.skills.associateBy { it.id }
        // A gap name may reach the model only when its source is USER: the skill row (all USER events) or, for a
        // target skill not in the map yet, the owner's own target profile.
        val okGaps = view.gaps.filter { g ->
            g.gap > 0 && (g.skillId?.let { byId[it]?.userOnly == true } ?: view.targetUserOnly)
        }.take(5)
        return SkillGuideFacts(
            profile = view.target?.name?.takeIf { view.targetUserOnly },
            readinessPct = view.readinessPct,
            gaps = okGaps.map { Triple(it.skill, it.current, it.target) },
            minutesLast4Weeks = view.weekly.takeLast(4).sumOf { it.minutes },
            actions = okGaps.take(3).map { "practice ${it.skill} for ${SkillEngine.BLOCK_MIN} min: ${SkillEngine.actionFor(it.skill, it.current)}" },
        )
    }

    fun codeText(f: SkillGuideFacts): String = buildString {
        if (f.profile != null) append("You are ${f.readinessPct}% of the way to ${f.profile}. ")
        if (f.minutesLast4Weeks > 0) append("${f.minutesLast4Weeks} min of practice in the last 4 weeks. ")
        if (f.actions.isNotEmpty()) append("Next: " + f.actions.joinToString("; ") + ".")
    }.trim()

    fun prompt(f: SkillGuideFacts): String = buildString {
        appendLine("Rewrite these facts as a short, warm coaching note (max 3 sentences). Do not add new facts or numbers.")
        f.profile?.let { appendLine("Target profile: $it") }
        appendLine("Readiness: ${f.readinessPct}%")
        appendLine("Practice last 4 weeks: ${f.minutesLast4Weeks} min")
        for ((s, c, t) in f.gaps) appendLine("Gap: $s level $c of $t")
        for (a in f.actions) appendLine("Action: $a")
    }

    suspend fun phrase(executor: LlmExecutor?, f: SkillGuideFacts): String {
        val fallback = codeText(f)
        if (executor == null) return fallback
        return try {
            val r = executor.generate(
                LlmRequest(
                    messages = listOf(LlmMessage(LlmRole.USER, prompt(f))),
                    maxTokens = 160,
                    timeoutMs = 8_000,
                    requestId = "skills-guide",
                ),
            )
            (r as? LlmResult.Success)?.text?.trim()?.take(600)?.takeIf { it.isNotEmpty() } ?: fallback
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fallback
        }
    }
}
