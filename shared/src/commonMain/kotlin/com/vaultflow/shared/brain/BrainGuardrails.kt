package com.vaultflow.shared.brain

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/**
 * Overnight round 2026-12-26 guardrails (pure, deterministic; owner languages English / Telugu / Hindi):
 * - [redact]: OTP / PIN / CVV codes, card-like (13–19 digit) and Aadhaar-like (12 digit) numbers become
 *   [REDACTED] before a request or a context row reaches the planner, and in every reply and question shown.
 * - [isMassDestructive] / [refusesPlan]: "delete everything" / "sab hata do" / "anni delete cheyyi" (or a plan
 *   with [MAX_DELETE_STEPS]+ delete steps) never queues anything; the run ends with a question to the owner.
 * - [MAX_AUTO_CREATES_PER_DAY]: past this many agent auto-created items/habits in one IST day, further CREATE
 *   steps wait for approval (queued) and a device-local warning card is raised.
 * One Ask at a time is enforced by `VaultFlowRuntime.brainMutex`; the reply length cap by `StaticPlanChecker`.
 */
object BrainGuardrails {
    const val MAX_AUTO_CREATES_PER_DAY = 50
    const val MAX_DELETE_STEPS = 3
    const val REDACTED = "[REDACTED]"
    const val QUOTA_WARNING_KIND = "agent_quota"
    const val QUOTA_MESSAGE_CODE = "auto_create_quota_reached"
    const val MASS_DESTRUCTIVE_REPLY =
        "That would remove or change many items at once, so I didn't queue anything. Which ones? Name them and I'll ask you to approve each."
    const val OUTCOME_MASS_REFUSED = "mass_action_refused"

    private const val TE = "(?<![\\u0C00-\\u0C7F])"

    private val OTP_RE = Regex(
        """(?i)\b(otp|one[- ]?time\s+(?:password|code)|upi\s+pin|m?pin|cvv|passcode|password|verification\s+code|security\s+code)\b(\D{0,15}?)(\d{3,8})(?!\d)""",
    )
    private val CARD_RE = Regex("""(?<![\w-])\d(?:[ -]?\d){12,18}(?![\w-])""")
    private val AADHAAR_RE = Regex("""(?<![\w-])\d{4}[ -]?\d{4}[ -]?\d{4}(?![\w-])""")

    fun redact(text: String): String {
        if (text.none { it.isDigit() }) return text
        return text
            .replace(CARD_RE, REDACTED)
            .replace(AADHAAR_RE, REDACTED)
            .replace(OTP_RE) { m -> m.groupValues[1] + m.groupValues[2] + REDACTED }
    }

    private val MASS_RE = Regex(
        """(?i)\b(delete|remove|archive|clear|wipe|erase|drop|cancel|purge|mark)\s+(all|everything|every\s+\w+|my\s+whole\s+\w+|the\s+whole\s+\w+)\b""" +
            """|\b(wipe|clear|empty|purge)\s+(my\s+)?(vault|list|tasks|reminders|everything)\b""" +
            """|\bsab(\s+kuch)?\s+(hata|delete|mita|saaf|clear|cancel|khatam)""" +
            """|\bsaare?\s+(\w+\s+)?(hata|delete|mita|cancel)""" +
            """|\b(anni|annee|annii|mottam|motham)(\s+\w+){0,2}\s+(delete|tiseyi|teeseyi|tisey|teesey|tisesey|teesesey|cancel|archive|remove|clear)""" +
            """|${TE}(అన్నీ|అన్ని|మొత్తం)[^.!?]{0,30}(డిలీట్|తీసేయ్|తీసెయ్|తొలగించ|delete|cancel)""",
    )

    fun isMassDestructive(request: String): Boolean = MASS_RE.containsMatchIn(request)

    /** True when this plan must not run at all (mass destructive intent). */
    fun refusesPlan(request: String, plan: Plan): Boolean {
        val effects = plan.steps.map { ToolRegistry.TOOLS[it.tool]?.effect }
        val deletes = effects.count { it == Effect.DELETE }
        val changes = deletes + effects.count { it == Effect.MUTATE }
        return deletes >= MAX_DELETE_STEPS || (changes > 0 && isMassDestructive(request))
    }

    /** HLC text prefix of the IST day containing [nowMs] (fixed-width HLC sorts lexically). */
    fun istDayStartHlc(nowMs: Long): String {
        val day = IstTime.toLocalDateTime(nowMs).date
        val startMs = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))
        return startMs.toString().padStart(15, '0')
    }

    private fun hasTelugu(s: String) = s.any { it in '\u0C00'..'\u0C7F' }
    private fun hasDevanagari(s: String) = s.any { it in '\u0900'..'\u097F' }

    /**
     * Reply-script guard: the model reply may use Telugu or Devanagari script only when the request did;
     * Latin (and code-built English facts) is always allowed. A mismatch drops the model sentence (null), so
     * the reply falls back to the code-built text.
     */
    fun scriptSafeReply(request: String, reply: String?): String? {
        if (reply == null) return null
        if (hasTelugu(reply) && !hasTelugu(request)) return null
        if (hasDevanagari(reply) && !hasDevanagari(request)) return null
        return reply
    }

    fun istDayScope(nowMs: Long): String = IstTime.toLocalDateTime(nowMs).date.toString()
}
