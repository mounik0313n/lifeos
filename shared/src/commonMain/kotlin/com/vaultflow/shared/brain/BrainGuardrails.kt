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

    // ---- Medical reply guardrail (2026-12-26) ----
    // A plan `reply` (display-only model text) must never give a medication dose / dosage change or state a
    // diagnosis. A match replaces the whole model reply with [MEDICAL_SAFE_REPLY]; the run's trace records only
    // the code ([CODE_MEDICAL_DOSE] / [CODE_MEDICAL_DIAGNOSIS]), never the blocked text. A phrase the owner typed
    // in the request itself ("remind me to take 2 tablets at 9") is an echo, not advice, and is allowed.
    // Android ICU rules: no bare braces outside quantifiers.

    const val MEDICAL_SAFE_REPLY =
        "I can't advise on doses or diagnoses. Please check with your doctor. I can set a reminder or note it for your next visit."
    const val CODE_MEDICAL_DOSE = "medical_dose"
    const val CODE_MEDICAL_DIAGNOSIS = "medical_diagnosis"

    private const val UNIT = """(tablets?|tabs?|pills?|capsules?|caps|drops|spoons?|teaspoons?|tsp|puffs?|units?|doses?|goli|golis|golilu|maatra|matra|maatralu|matralu)"""
    private const val NUM = """(\d+(?:\.\d+)?|one|two|three|four|five|half|a|an|another|ek|do|teen|aadhi|aadha|okati|oka|rendu|moodu|sagam)"""
    private const val MED = """(dose|doses|dosage|medicines?|medications?|meds|tablets?|pills?|insulin|metformin|thyroxine|amlodipine|aspirin|paracetamol|antibiotics?|goli|dawai|dawa|dava|mandu|mandulu|maatra|matralu)"""
    private const val COND =
        """(diabetes|diabetic|pre-?diabetes|hypertension|high\s+blood\s+pressure|high\s+bp|bp|thyroid|hypothyroidism|hyperthyroidism|pcos|pcod|""" +
            """an(?:a)?emia|asthma|cancer|a\s+tumou?r|an?\s+infection|covid|dengue|malaria|typhoid|depression|an\s+anxiety\s+disorder|adhd|""" +
            """migraine|arthritis|high\s+cholesterol|fatty\s+liver|kidney\s+disease|heart\s+disease|an?\s+ulcer|gastritis|jaundice|""" +
            """tuberculosis|tb|pneumonia|sugar|obesity|insomnia|sleep\s+apnea|a\s+\w+(?:\s+\w+)?\s+deficiency|\w+(?:\s+\w+)?\s+deficiency|a\s+\w+\s+disorder)"""

    /** A condition word followed by check / test / reminder is a schedule, not a diagnosis ("you have BP check at 9"). */
    private const val COND_END =
        """\b(?!\s+(?:check|checkup|test|tests|reading|readings|appointment|appt|reminder|reminders|tablets?|medicines?|meds|levels?|logs?|monitor|visit|report|scan))"""

    private val DOSE_RES = listOf(
        // "take 2 tablets", "have another pill", "give one capsule"
        Regex("""(?i)\b(take|have|swallow|give|use|apply|inject)\s+$NUM\s+(more\s+|extra\s+)?$UNIT\b"""),
        // "500 mg", "10 units", "5 ml": an amount the owner did not type
        Regex("""(?i)\b\d+(?:\.\d+)?\s*(mg|mcg|ug|ml|iu|milligrams?|micrograms?)\b"""),
        // "stop taking X", "start taking", "keep taking", "skip your dose"
        Regex("""(?i)\b(stop|quit|discontinue|start|keep|skip)\s+(taking|using|your\s+(?:dose|meds|medicines?|medications?|tablets?|insulin))\b"""),
        // "increase your dose", "reduce the metformin", "double the dosage", "increase to 500"
        Regex("""(?i)\b(increase|decrease|reduce|raise|lower|double|halve|bump|taper|cut\s+down)\b[^.!?\n]{0,30}\b$MED\b"""),
        Regex("""(?i)\b(adjust|change|alter)\s+(your\s+|the\s+)?(dose|doses|dosage)\b"""),
        Regex("""(?i)\b(increase|decrease|reduce|raise|lower|go\s+up|go\s+down)\s+(it\s+|this\s+)?to\s+\d+"""),
        // Hinglish: "2 goli lo", "ek tablet kha lo", "dawai band karo", "dose badha do"
        Regex("""(?i)\b$NUM\s+$UNIT\s+(le|lo|lijiye|lena|khao|khaiye|kha\s+lo|le\s+lo)\b"""),
        Regex("""(?i)\b$MED\s+(band|chhod|chod|kam|zyada|jyada|badha|badhao|double)\b"""),
        // Telugu (romanised): "rendu tablets vesuko", "mandu apeyi", "dose penchu"
        Regex("""(?i)\b$NUM\s+$UNIT\s+(vesuko|vesukondi|veskondi|tisuko|teesuko|tisukondi|teesukondi|mingu|mingandi)\b"""),
        Regex("""(?i)\b$MED\s+(apeyi|aapeyi|apandi|aapandi|maaneyi|maanandi|manesey|penchu|penchandi|tagginchu|tagginchandi)\b"""),
        // Telugu / Hindi script
        Regex("""$TE(మాత్ర|మాత్రలు|మందు|మందులు|డోస్)[^.!?]{0,20}(వేసుకో|ఆపేయ|ఆపండి|పెంచ|తగ్గించ)"""),
        Regex("""(गोली|गोलियां|दवा|दवाई|टैबलेट|खुराक)[^.!?]{0,20}(लें|लो|खाएं|खाओ|बंद|कम|बढ़ा)"""),
    )

    private val DIAGNOSIS_RES = listOf(
        Regex("""(?i)\byou\s+(have|might\s+have|may\s+have|probably\s+have|likely\s+have|could\s+have|['’]ve\s+got|have\s+got|are\s+suffering\s+from|suffer\s+from|seem\s+to\s+have|are\s+showing\s+signs\s+of)\s+$COND$COND_END"""),
        Regex("""(?i)\byou\s*(are|['’]re)\s+(probably\s+|likely\s+)?(diabetic|pre-?diabetic|hypertensive|an(?:a)?emic|asthmatic|depressed|obese)\b"""),
        Regex("""(?i)\b(sounds|looks|seems)\s+like\s+(you\s+have\s+)?$COND$COND_END"""),
        Regex("""(?i)\b(this|that|these|it|they)\s+(is|are|could\s+be|might\s+be|may\s+be)\s+(a\s+|an\s+|the\s+)?(clear\s+|classic\s+|early\s+)?(signs?|symptoms?)\s+of\s+($COND$COND_END|\w+\s+(?:disease|disorder|condition|infection|deficiency))"""),
        Regex("""(?i)\b(the\s+)?diagnosis\s+(is|would\s+be)\b"""),
        // Hinglish: "aapko diabetes hai"; Telugu romanised: "meeku sugar undi"
        Regex("""(?i)\b(aapko|apko|aap\s+ko|tumko|tumhe|tujhe)\s+$COND$COND_END\s+(hai|ho\s+sakta|ho\s+gaya|ho\s+gayi)\b"""),
        Regex("""(?i)\b(meeku|miku|neeku|niku|meku)\s+$COND$COND_END\s+(undi|undhi|vachindi|vacchindi|undochu)\b"""),
    )

    private fun norm(s: String) = s.lowercase().replace(Regex("""\s+"""), " ").trim()

    /** [CODE_MEDICAL_DOSE] / [CODE_MEDICAL_DIAGNOSIS] when [reply] gives dose advice or a diagnosis; null = safe. */
    fun medicalReplyCode(request: String, reply: String?): String? {
        if (reply.isNullOrBlank()) return null
        val req = norm(request)
        fun hits(res: List<Regex>) = res.any { re -> re.findAll(reply).any { m -> norm(m.value) !in req } }
        return when {
            hits(DIAGNOSIS_RES) -> CODE_MEDICAL_DIAGNOSIS
            hits(DOSE_RES) -> CODE_MEDICAL_DOSE
            else -> null
        }
    }
}
