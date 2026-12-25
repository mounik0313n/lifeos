package com.vaultflow.shared.health

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** Field keys of the single `health_profile` (one row per key; values are JSON). */
object HealthFields {
    const val HEIGHT_CM = "heightCm"
    const val SEX = "sex" // female | male | other
    const val BIRTH_YEAR = "birthYear"
    const val ACTIVITY = "activity" // sedentary | light | moderate | very
    const val BLOOD_GROUP = "bloodGroup"
    const val WAIST_CM = "waistCm"
    const val BMI_STANDARD = "bmiStandard" // who | asian
    const val EMERGENCY_NAME = "emergencyName"
    const val EMERGENCY_RELATION = "emergencyRelation"
    /** Only stored when the owner typed it; never inferred or imported. */
    const val EMERGENCY_PHONE = "emergencyPhone"
    /** ARCHITECTURE §12: health data reaches the Planner context only when this is true. Default false. */
    const val CONSENT_PLANNER = "consent.planner"
    const val TARGET_STEPS = "target.steps"
    const val TARGET_WATER_ML = "target.waterMl"
    const val TARGET_PROTEIN_G = "target.proteinG"
    const val TARGET_SLEEP_H = "target.sleepH"
    const val RANGE_BP_SYS_MAX = "range.bp.sysMax"
    const val RANGE_BP_DIA_MAX = "range.bp.diaMax"
    const val RANGE_SUGAR_FASTING_MAX = "range.sugar.fastingMax"
    const val RANGE_SUGAR_POST_MAX = "range.sugar.postMax"
    const val ROUTINE_PREFIX = "routine."

    val ACTIVITY_LEVELS = listOf("sedentary", "light", "moderate", "very")
    val SEXES = listOf("female", "male", "other")
    val BLOOD_GROUPS = listOf("A+", "A-", "B+", "B-", "AB+", "AB-", "O+", "O-")
}

/** Typed view of the profile fields (all optional: the owner fills only what they want). */
data class HealthProfile(
    val heightCm: Double? = null,
    val sex: String? = null,
    val birthYear: Int? = null,
    val activity: String? = null,
    val bloodGroup: String? = null,
    val waistCm: Double? = null,
    val bmiStandard: BmiStandard = BmiStandard.ASIAN,
    val emergencyName: String? = null,
    val emergencyRelation: String? = null,
    val emergencyPhone: String? = null,
    val plannerConsent: Boolean = false,
    val targetSteps: Int? = null,
    val targetWaterMl: Int? = null,
    val targetProteinG: Int? = null,
    val targetSleepH: Double? = null,
    val bpSysMax: Int? = null,
    val bpDiaMax: Int? = null,
    val sugarFastingMax: Int? = null,
    val sugarPostMax: Int? = null,
    val routines: Set<String> = emptySet(),
) {
    fun ageIn(year: Int): Int? = birthYear?.let { year - it }?.takeIf { it in 1..120 }

    companion object {
        fun from(fields: Map<String, JsonElement?>): HealthProfile {
            fun s(k: String) = (fields[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.ifEmpty { null }
            fun d(k: String) = (fields[k] as? JsonPrimitive)?.doubleOrNull
            fun i(k: String) = (fields[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
            fun b(k: String) = (fields[k] as? JsonPrimitive)?.booleanOrNull ?: false
            return HealthProfile(
                heightCm = d(HealthFields.HEIGHT_CM),
                sex = s(HealthFields.SEX),
                birthYear = i(HealthFields.BIRTH_YEAR),
                activity = s(HealthFields.ACTIVITY),
                bloodGroup = s(HealthFields.BLOOD_GROUP),
                waistCm = d(HealthFields.WAIST_CM),
                bmiStandard = if (s(HealthFields.BMI_STANDARD) == "who") BmiStandard.WHO else BmiStandard.ASIAN,
                emergencyName = s(HealthFields.EMERGENCY_NAME),
                emergencyRelation = s(HealthFields.EMERGENCY_RELATION),
                emergencyPhone = s(HealthFields.EMERGENCY_PHONE),
                plannerConsent = b(HealthFields.CONSENT_PLANNER),
                targetSteps = i(HealthFields.TARGET_STEPS),
                targetWaterMl = i(HealthFields.TARGET_WATER_ML),
                targetProteinG = i(HealthFields.TARGET_PROTEIN_G),
                targetSleepH = d(HealthFields.TARGET_SLEEP_H),
                bpSysMax = i(HealthFields.RANGE_BP_SYS_MAX),
                bpDiaMax = i(HealthFields.RANGE_BP_DIA_MAX),
                sugarFastingMax = i(HealthFields.RANGE_SUGAR_FASTING_MAX),
                sugarPostMax = i(HealthFields.RANGE_SUGAR_POST_MAX),
                routines = fields.filter { (k, v) -> k.startsWith(HealthFields.ROUTINE_PREFIX) && (v as? JsonPrimitive)?.booleanOrNull == true }
                    .keys.map { it.removePrefix(HealthFields.ROUTINE_PREFIX) }.toSet(),
            )
        }
    }
}

/** Common condition presets (free text is always allowed too). Keys are stable; labels are display text. */
object ConditionPresets {
    val ALL: List<Pair<String, String>> = listOf(
        "diabetes" to "Diabetes",
        "prediabetes" to "Prediabetes",
        "hypertension" to "High blood pressure",
        "hypothyroid" to "Hypothyroidism",
        "hyperthyroid" to "Hyperthyroidism",
        "asthma" to "Asthma",
        "pcos" to "PCOS",
        "migraine" to "Migraine",
        "cholesterol" to "High cholesterol",
        "kidney" to "Kidney disease",
        "heart" to "Heart condition",
    )

    fun label(key: String): String? = ALL.firstOrNull { it.first == key }?.second

    /** Conditions where a generic water / protein target is not appropriate: ask the doctor instead. */
    val FLUID_PROTEIN_CAUTION = setOf("kidney", "heart")
}
