package com.vaultflow.shared.life

import com.vaultflow.shared.model.IstTime

/** One parsed food line item; kcal / protein are per-serving ESTIMATES from [NutritionTable] × [qty]. */
data class ParsedFood(val name: String, val qty: Double, val kcal: Int, val proteinG: Double)

sealed interface FoodCaptureIntent {
    data class Meal(val meal: String, val items: List<ParsedFood>) : FoodCaptureIntent
    data class Water(val glasses: Int) : FoodCaptureIntent
}

/**
 * Deterministic, offline meal / water quick-log parser (English + Telugu/Hindi transliteration).
 * "lunch 2 roti dal", "breakfast idli 3", "biryani", "tiffin lo 2 dosa tinnanu", "2 glasses water",
 * "neellu 3 glass". It is a food log only when EVERY non-filler word belongs to a known food: "buy milk",
 * "call about lunch" and questions stay ordinary captures. Never dietary advice.
 */
object FoodCapture {
    const val BREAKFAST = "breakfast"
    const val LUNCH = "lunch"
    const val SNACK = "snack"
    const val DINNER = "dinner"

    private val MEAL_WORDS = mapOf(
        "breakfast" to BREAKFAST, "tiffin" to BREAKFAST, "nashta" to BREAKFAST, "naashta" to BREAKFAST,
        "lunch" to LUNCH, "bhojanam" to LUNCH, "bhojan" to LUNCH, "bojanam" to LUNCH,
        "dinner" to DINNER, "supper" to DINNER, "raatri" to DINNER,
        "snack" to SNACK, "snacks" to SNACK,
    )
    private val FILLERS = setOf(
        "i", "my", "for", "had", "have", "ate", "eaten", "eat", "with", "some", "a", "an", "the", "of", "and", "aur", "mariyu",
        "plate", "plates", "cup", "cups", "bowl", "bowls", "glass", "glasses", "piece", "pieces", "pcs", "pc", "slice", "slices",
        "scoop", "scoops", "small", "big", "large", "medium", "x", "today", "just", "lo", "ki", "ka", "ke", "me", "mein",
        "tinnanu", "tinna", "tinnamu", "thinnanu", "khaya", "khaaya", "khayi", "liya", "li", "chesanu", "chesa", "kiya", "kha",
    )
    private val NUMBER_WORDS = mapOf(
        "half" to 0.5, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0, "five" to 5.0, "six" to 6.0,
        "okati" to 1.0, "rendu" to 2.0, "moodu" to 3.0, "naalugu" to 4.0, "aidu" to 5.0,
        "ek" to 1.0, "teen" to 3.0, "char" to 4.0, "paanch" to 5.0,
    )
    private val EAT_VERBS = setOf("had", "ate", "eaten", "tinnanu", "tinna", "tinnamu", "thinnanu", "khaya", "khaaya", "khayi", "liya", "kha")

    /** Plain groceries: a bare "milk" / "eggs" is more likely a shopping note than a meal, so it needs context. */
    private val GROCERIES = setOf(
        "rice", "brown rice", "bread", "brown bread", "milk", "curd", "paneer", "butter", "ghee", "boiled egg", "egg white", "banana", "apple",
        "orange", "mango", "papaya", "watermelon", "grapes", "guava", "pomegranate", "dates", "almonds", "cashews", "peanuts", "walnuts", "oats",
        "cornflakes", "tofu", "soya chunks", "cheese", "quinoa", "peanut butter", "biscuits", "chips", "chocolate", "soft drink", "beer", "tuna",
        "salmon", "steak", "sweet corn", "sweet potato", "makhana", "coconut water", "fruit juice", "tea", "coffee", "green tea", "black coffee",
        "protein shake", "granola bar", "ice cream", "greek yogurt", "hummus",
    )
    private val WATER_WORDS = setOf("water", "neellu", "neeru", "nillu", "paani", "jal")
    private val QUESTION = Regex("""\?|^(what|how|when|why|should|can|is|are|do|does|did|kya|enti|ela)\b""")
    private val NEG = Regex("""^(buy|order|get|cook|make|call|remind|book|bring|kontanu|konu|lao|khareed)\b""")

    fun parse(raw: String): FoodCaptureIntent? {
        val text = raw.trim().lowercase()
        if (text.isEmpty() || text.length > 120 || QUESTION.containsMatchIn(text) || NEG.containsMatchIn(text)) return null
        val tokens = text.replace(Regex("""[,;:+&/]"""), " ").replace(Regex("""(\d)([a-z])"""), "$1 $2")
            .split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        water(tokens)?.let { return it }

        var meal: String? = null
        val context = tokens.any { it in MEAL_WORDS || it in EAT_VERBS || number(it) != null }
        val items = mutableListOf<ParsedFood>()
        val prefixStyle = number(tokens.firstOrNull { it !in MEAL_WORDS && it !in FILLERS }) != null
        var pendingQty: Double? = null
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            MEAL_WORDS[t]?.let { meal = meal ?: it; i++; continue }
            val n = number(t)
            if (n != null) { pendingQty = n; i++; continue }
            if (t in FILLERS) { i++; continue }
            val (entry, len) = matchFood(tokens, i) ?: return null // an unknown word → not a food log
            i += len
            var qty = pendingQty ?: 1.0
            pendingQty = null
            if (!prefixStyle && i < tokens.size) {
                val after = number(tokens[i])
                if (after != null) { qty = after; i++ }
            }
            items += ParsedFood(entry.n, qty, (entry.k * qty).toInt(), round1(entry.p * qty))
        }
        if (items.isEmpty() || items.any { it.qty <= 0 || it.qty > 20 }) return null
        if (!context && items.all { it.name in GROCERIES }) return null
        return FoodCaptureIntent.Meal(meal ?: "", items)
    }

    /** The meal for an unlabeled log, by IST hour of [atMs]. */
    fun mealAt(atMs: Long): String = when (IstTime.toLocalDateTime(atMs).hour) {
        in 4..10 -> BREAKFAST
        in 11..15 -> LUNCH
        in 16..18 -> SNACK
        else -> DINNER
    }

    private fun water(tokens: List<String>): FoodCaptureIntent.Water? {
        if (tokens.none { it in WATER_WORDS }) return null
        var glasses: Int? = null
        for (t in tokens) {
            val n = number(t)
            when {
                n != null -> glasses = n.toInt()
                t in WATER_WORDS || t in FILLERS || t == "drank" || t == "drink" || t == "taagaanu" || t == "piya" || t == "pi" -> Unit
                else -> return null
            }
        }
        val g = glasses ?: 1
        return if (g in 1..15) FoodCaptureIntent.Water(g) else null
    }

    private fun matchFood(tokens: List<String>, at: Int): Pair<FoodEntry, Int>? {
        for (len in minOf(4, tokens.size - at) downTo 1) {
            val name = tokens.subList(at, at + len).joinToString(" ")
            NutritionTable.BY_NAME[name]?.let { return it to len }
            if (name.endsWith("s")) NutritionTable.BY_NAME[name.dropLast(1)]?.let { return it to len } // "idlis", "rotis"
        }
        return null
    }

    private fun number(t: String?): Double? {
        if (t == null) return null
        t.toDoubleOrNull()?.let { return it }
        return NUMBER_WORDS[t]
    }

    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0
}
