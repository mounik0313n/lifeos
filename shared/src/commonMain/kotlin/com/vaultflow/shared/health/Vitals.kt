package com.vaultflow.shared.health

/** Vital kinds (the `subkind` of a `vital` health record). */
object VitalKind {
    const val BP = "bp" // v1 = systolic, v2 = diastolic, v3 = pulse (optional)
    const val SUGAR_FASTING = "sugar_fasting"
    const val SUGAR_POST = "sugar_post"
    const val SUGAR_RANDOM = "sugar_random"
    const val WEIGHT = "weight" // kg
    const val SPO2 = "spo2" // %
    const val TEMP = "temp" // °C (°F input converted)
    const val PULSE = "pulse" // bpm
    const val MOOD = "mood" // 1–5
    const val ENERGY = "energy" // 1–5

    val ALL = listOf(BP, SUGAR_FASTING, SUGAR_POST, SUGAR_RANDOM, WEIGHT, SPO2, TEMP, PULSE, MOOD, ENERGY)

    fun label(kind: String): String = when (kind) {
        BP -> "Blood pressure"
        SUGAR_FASTING -> "Sugar (fasting)"
        SUGAR_POST -> "Sugar (after meal)"
        SUGAR_RANDOM -> "Sugar"
        WEIGHT -> "Weight"
        SPO2 -> "SpO2"
        TEMP -> "Temperature"
        PULSE -> "Pulse"
        MOOD -> "Mood"
        ENERGY -> "Energy"
        else -> kind
    }
}

/** One parsed / entered vital reading. */
data class VitalReading(val kind: String, val v1: Double, val v2: Double? = null, val v3: Double? = null) {
    fun display(): String = when (kind) {
        VitalKind.BP -> "${v1.toInt()}/${v2?.toInt()}" + (v3?.let { " · pulse ${it.toInt()}" } ?: "")
        VitalKind.SUGAR_FASTING, VitalKind.SUGAR_POST, VitalKind.SUGAR_RANDOM -> "${v1.toInt()} mg/dL"
        VitalKind.WEIGHT -> "${HealthMath.fmt(v1)} kg"
        VitalKind.SPO2 -> "${v1.toInt()}%"
        VitalKind.TEMP -> "${HealthMath.fmt(v1)} °C"
        VitalKind.PULSE -> "${v1.toInt()} bpm"
        VitalKind.MOOD, VitalKind.ENERGY -> "${v1.toInt()}/5"
        else -> HealthMath.fmt(v1)
    }

    /** Plausibility bounds: a reading outside them is a typo, never stored. */
    fun plausible(): Boolean = when (kind) {
        VitalKind.BP -> v1 in 60.0..260.0 && v2 != null && v2 in 30.0..160.0 && v2 < v1 && (v3 == null || v3 in 25.0..250.0)
        VitalKind.SUGAR_FASTING, VitalKind.SUGAR_POST, VitalKind.SUGAR_RANDOM -> v1 in 20.0..600.0
        VitalKind.WEIGHT -> v1 in 20.0..350.0
        VitalKind.SPO2 -> v1 in 50.0..100.0
        VitalKind.TEMP -> v1 in 30.0..45.0
        VitalKind.PULSE -> v1 in 25.0..250.0
        VitalKind.MOOD, VitalKind.ENERGY -> v1 in 1.0..5.0 && v1 == v1.toInt().toDouble()
        else -> false
    }
}

enum class FlagLevel { LOW, HIGH }

/** A gentle out-of-range note for one reading (never a diagnosis, never alarming copy). */
data class VitalFlag(val kind: String, val level: FlagLevel, val message: String)

/**
 * Out-of-range rules. Ranges come from the owner's profile when set, else standard defaults (condition-aware
 * for sugar). Copy is calm and points to the owner's doctor; nothing here diagnoses or doses.
 */
object VitalRanges {
    fun evaluate(r: VitalReading, profile: HealthProfile, conditions: Set<String>): VitalFlag? {
        val diabetic = "diabetes" in conditions
        return when (r.kind) {
            VitalKind.BP -> {
                val sysMax = profile.bpSysMax ?: 140
                val diaMax = profile.bpDiaMax ?: 90
                val dia = r.v2 ?: return null
                when {
                    r.v1 >= 180 || dia >= 120 -> VitalFlag(r.kind, FlagLevel.HIGH, "BP ${r.display()} logged — well above your range. If you feel unwell, seek care now; otherwise please contact your doctor today.")
                    r.v1 >= sysMax || dia >= diaMax -> VitalFlag(r.kind, FlagLevel.HIGH, "BP ${bp(r)} logged — above your range (under $sysMax/$diaMax). Consider contacting your doctor.")
                    r.v1 < 90 || dia < 60 -> VitalFlag(r.kind, FlagLevel.LOW, "BP ${bp(r)} logged — below 90/60. If you feel dizzy, sit down and consider contacting your doctor.")
                    else -> null
                }
            }
            VitalKind.SUGAR_FASTING, VitalKind.SUGAR_POST, VitalKind.SUGAR_RANDOM -> {
                val max = when (r.kind) {
                    VitalKind.SUGAR_FASTING -> profile.sugarFastingMax ?: if (diabetic) 130 else 99
                    VitalKind.SUGAR_POST -> profile.sugarPostMax ?: if (diabetic) 180 else 140
                    else -> 200
                }
                val what = VitalKind.label(r.kind).lowercase()
                when {
                    r.v1 < 70 -> VitalFlag(r.kind, FlagLevel.LOW, "${cap(what)} ${r.v1.toInt()} logged — below 70. If you feel shaky or unwell, follow your doctor's low-sugar plan.")
                    r.v1 > max -> VitalFlag(r.kind, FlagLevel.HIGH, "${cap(what)} ${r.v1.toInt()} logged — above your range (up to $max). Consider mentioning it to your doctor.")
                    else -> null
                }
            }
            VitalKind.SPO2 -> if (r.v1 < 95) {
                VitalFlag(r.kind, FlagLevel.LOW, "SpO2 ${r.v1.toInt()}% logged — below 95%. Re-check at rest; if it stays low or you're breathless, contact your doctor.")
            } else null
            VitalKind.TEMP -> when {
                r.v1 >= 37.8 -> VitalFlag(r.kind, FlagLevel.HIGH, "Temperature ${r.display()} logged — that's a fever range. Rest, drink fluids, and contact your doctor if it persists.")
                r.v1 < 35.0 -> VitalFlag(r.kind, FlagLevel.LOW, "Temperature ${r.display()} logged — lower than usual. Re-check, and contact your doctor if it stays low.")
                else -> null
            }
            VitalKind.PULSE -> when {
                r.v1 > 100 -> VitalFlag(r.kind, FlagLevel.HIGH, "Pulse ${r.v1.toInt()} logged — above 100 at rest. Re-check after resting; consider contacting your doctor if it stays high.")
                r.v1 < 50 -> VitalFlag(r.kind, FlagLevel.LOW, "Pulse ${r.v1.toInt()} logged — below 50. Fine for some fit people; contact your doctor if you feel faint.")
                else -> null
            }
            else -> null
        }
    }

    private fun bp(r: VitalReading) = "${r.v1.toInt()}/${r.v2?.toInt()}"
    private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }
}
