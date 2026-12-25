package com.vaultflow.shared.health

import kotlin.math.roundToInt

enum class BmiStandard { WHO, ASIAN }

enum class BmiCategory(val label: String) {
    UNDERWEIGHT("Underweight"),
    HEALTHY("Healthy range"),
    OVERWEIGHT("Overweight"),
    OBESE("Obesity range"),
}

data class BmiResult(
    val bmi: Double,
    val category: BmiCategory,
    val standard: BmiStandard,
    /** Upper bound of the healthy band for [standard] (gauge marks). */
    val healthyMin: Double,
    val healthyMax: Double,
    val overweightMax: Double,
)

/** One suggested daily target. The owner accepts it (it becomes a profile field) or ignores it. */
data class TargetSuggestion(
    val key: String,
    val value: Double?,
    val unit: String,
    val formula: String,
    /** Set when no number is suggested on purpose (e.g. kidney / heart condition): ask the doctor. */
    val caution: String? = null,
)

/**
 * Deterministic health math. No diagnosis, no dosing: BMI is a screening number and targets are
 * suggestions the owner accepts. Every UI that shows these also shows [DISCLAIMER].
 */
object HealthMath {
    const val DISCLAIMER = "Not medical advice — confirm with your doctor."

    // WHO (adults): 18.5 / 25 / 30. Asian cut-offs (WHO expert consultation 2004; Indian consensus 2009): 18.5 / 23 / 25.
    private const val UNDER = 18.5
    private const val WHO_OVER = 25.0
    private const val WHO_OBESE = 30.0
    private const val ASIAN_OVER = 23.0
    private const val ASIAN_OBESE = 25.0

    fun bmi(weightKg: Double, heightCm: Double): Double? {
        if (weightKg !in 20.0..350.0 || heightCm !in 90.0..250.0) return null
        val m = heightCm / 100.0
        return round1(weightKg / (m * m))
    }

    fun category(bmi: Double, standard: BmiStandard): BmiCategory {
        val (over, obese) = cutoffs(standard)
        return when {
            bmi < UNDER -> BmiCategory.UNDERWEIGHT
            bmi < over -> BmiCategory.HEALTHY
            bmi < obese -> BmiCategory.OVERWEIGHT
            else -> BmiCategory.OBESE
        }
    }

    fun bmiResult(weightKg: Double?, heightCm: Double?, standard: BmiStandard): BmiResult? {
        if (weightKg == null || heightCm == null) return null
        val b = bmi(weightKg, heightCm) ?: return null
        val (over, obese) = cutoffs(standard)
        return BmiResult(b, category(b, standard), standard, UNDER, over, obese)
    }

    private fun cutoffs(standard: BmiStandard): Pair<Double, Double> =
        if (standard == BmiStandard.ASIAN) ASIAN_OVER to ASIAN_OBESE else WHO_OVER to WHO_OBESE

    /** Healthy weight band (kg) for a height under the chosen standard. */
    fun healthyWeightKg(heightCm: Double, standard: BmiStandard): Pair<Double, Double> {
        val m2 = (heightCm / 100.0) * (heightCm / 100.0)
        return round1(UNDER * m2) to round1((cutoffs(standard).first - 0.1) * m2)
    }

    /**
     * Waist-circumference note (risk marker, not a diagnosis). Thresholds: WHO men > 94 / women > 80 cm;
     * South Asian (IDF) men ≥ 90 / women ≥ 80 cm. Null when sex or waist is unknown or below the threshold.
     */
    fun waistNote(waistCm: Double?, sex: String?, standard: BmiStandard): String? {
        if (waistCm == null) return null
        val limit = when (sex) {
            "male" -> if (standard == BmiStandard.ASIAN) 90.0 else 94.0
            "female" -> 80.0
            else -> return null
        }
        return if (waistCm >= limit) "Waist ${fmt(waistCm)} cm is at or above the ${fmt(limit)} cm guide for your profile." else null
    }

    /** Suggested daily targets from the profile + latest weight. [avgSteps7d] from Health Connect if known. */
    fun suggestTargets(
        profile: HealthProfile,
        weightKg: Double?,
        conditions: Set<String>,
        currentYear: Int,
        avgSteps7d: Int? = null,
    ): List<TargetSuggestion> {
        val age = profile.ageIn(currentYear)
        val caution = conditions.any { it in ConditionPresets.FLUID_PROTEIN_CAUTION }
        val out = mutableListOf<TargetSuggestion>()

        // Steps: 8,000/day under 60, 7,000 from 60 (step-count meta-analyses); start lower if today's average is far below.
        val base = if (age != null && age >= 60) 7_000 else 8_000
        val steps = if (avgSteps7d != null && avgSteps7d + 1_000 < base) roundTo(avgSteps7d + 1_000, 500) else base
        out += TargetSuggestion(
            HealthFields.TARGET_STEPS, steps.toDouble(), "steps",
            if (steps != base) "Your 7-day average ${avgSteps7d} + 1,000, rounded (build up towards ${fmtInt(base)})"
            else "${fmtInt(base)} steps/day for adults ${if (base == 7_000) "60+" else "under 60"}",
        )

        // Water: 35 ml per kg body weight (+500 ml if moderately/very active), rounded to 250 ml, 1.5–4 L.
        if (caution) {
            out += TargetSuggestion(HealthFields.TARGET_WATER_ML, null, "ml", "35 ml × body weight", caution = "With a kidney or heart condition, ask your doctor for a fluid target.")
        } else if (weightKg != null) {
            val active = profile.activity == "moderate" || profile.activity == "very"
            val raw = 35.0 * weightKg + if (active) 500.0 else 0.0
            val ml = roundTo(raw.roundToInt(), 250).coerceIn(1_500, 4_000)
            out += TargetSuggestion(HealthFields.TARGET_WATER_ML, ml.toDouble(), "ml", "35 ml × ${fmt(weightKg)} kg" + (if (active) " + 500 ml (active)" else "") + ", rounded")
        }

        // Protein: g per kg by activity (0.8 sedentary RDA … 1.4 very active), rounded to 5 g.
        if (caution) {
            out += TargetSuggestion(HealthFields.TARGET_PROTEIN_G, null, "g", "g/kg × body weight", caution = "With a kidney or heart condition, ask your doctor about protein.")
        } else if (weightKg != null) {
            val perKg = when (profile.activity) {
                "light" -> 1.0
                "moderate" -> 1.2
                "very" -> 1.4
                else -> 0.8
            }
            val g = roundTo((perKg * weightKg).roundToInt(), 5)
            out += TargetSuggestion(HealthFields.TARGET_PROTEIN_G, g.toDouble(), "g", "${fmt(perKg)} g/kg (${profile.activity ?: "sedentary"}) × ${fmt(weightKg)} kg, rounded")
        }

        // Sleep: teens 9 h, adults 8 h (7–9 h guidance), 65+ 7.5 h (7–8 h guidance).
        val sleep = when {
            age != null && age < 18 -> 9.0
            age != null && age >= 65 -> 7.5
            else -> 8.0
        }
        out += TargetSuggestion(
            HealthFields.TARGET_SLEEP_H, sleep, "h",
            when (sleep) {
                9.0 -> "Teens: 8–10 h guidance, middle"
                7.5 -> "65+: 7–8 h guidance, middle"
                else -> "Adults: 7–9 h guidance, middle"
            },
        )
        return out
    }

    fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0

    private fun roundTo(v: Int, step: Int): Int = ((v + step / 2) / step) * step

    fun fmt(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else round1(v).toString()

    fun fmtInt(v: Int): String {
        val s = v.toString()
        return if (s.length <= 3) s else s.dropLast(3) + "," + s.takeLast(3)
    }
}
