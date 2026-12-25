package com.vaultflow.shared.money

/**
 * Deterministic payee → category guess (no model, no network). The counterparty text is NOTIF provenance;
 * it is only matched against fixed keyword lists here, and the result is always one of [ALL] (a fixed
 * vocabulary), so no untrusted text survives into a category.
 */
object PayeeCategorizer {
    const val FOOD = "Food"
    const val GROCERIES = "Groceries"
    const val TRANSPORT = "Transport"
    const val SHOPPING = "Shopping"
    const val BILLS = "Bills"
    const val HEALTH = "Health"
    const val ENTERTAINMENT = "Entertainment"
    const val RENT = "Rent"
    const val EDUCATION = "Education"
    const val TRANSFERS = "Transfers"
    const val INCOME = "Income"
    const val OTHER = "Other"

    /** Every category the user can pick (fixed order for the picker and the chart legend). */
    val ALL: List<String> = listOf(FOOD, GROCERIES, TRANSPORT, SHOPPING, BILLS, HEALTH, ENTERTAINMENT, RENT, EDUCATION, TRANSFERS, INCOME, OTHER)

    private val RULES: List<Pair<String, List<String>>> = listOf(
        FOOD to listOf("swiggy", "zomato", "restaurant", "cafe", "dhaba", "biryani", "dominos", "pizza", "bakery", "chai", "kfc", "mcdonald", "burger", "eatsure", "sweets", "tiffin", "canteen", "food"),
        GROCERIES to listOf("bigbasket", "blinkit", "zepto", "instamart", "dmart", "jiomart", "grocery", "grocer", "kirana", "supermarket", "ratnadeep", "more retail", "vegetable", "milk", "dairy", "fresh"),
        TRANSPORT to listOf("uber", "ola", "rapido", "metro", "irctc", "railway", "redbus", "petrol", "fuel", "indianoil", "indian oil", "hpcl", "bpcl", "shell", "fastag", "parking", "toll", "auto", "cab"),
        SHOPPING to listOf("amazon", "flipkart", "myntra", "ajio", "meesho", "nykaa", "croma", "reliance digital", "decathlon", "ikea", "electronics", "store", "mall", "fashion"),
        BILLS to listOf("airtel", "jio", "vodafone", "bsnl", "electricity", "power", "bescom", "tneb", "tsspdcl", "apspdcl", "msedcl", "broadband", "fibernet", "recharge", "gas", "water", "tata play", "dth", "insurance", "lic", "bill"),
        HEALTH to listOf("apollo", "pharmacy", "medplus", "1mg", "pharmeasy", "netmeds", "hospital", "clinic", "diagnostic", "lab", "dental", "medical", "chemist", "gym", "cult"),
        ENTERTAINMENT to listOf("netflix", "hotstar", "spotify", "bookmyshow", "pvr", "inox", "prime video", "youtube", "zee5", "sonyliv", "gaming", "steam"),
        RENT to listOf("rent", "landlord", "housing", "society", "maintenance", "pg ", "hostel", "nobroker"),
        EDUCATION to listOf("school", "college", "university", "udemy", "coursera", "byju", "unacademy", "tuition", "academy", "books", "exam", "fees"),
    )

    /** Guess for one ledger entry. Credits are [INCOME]; an unmatched debit is [OTHER]. */
    fun guess(counterparty: String, direction: String): String {
        if (direction == "credit") return INCOME
        val n = " " + normalize(counterparty) + " "
        for ((category, words) in RULES) {
            // Keyword must start a word ("ola" matches "Ola Cabs" / "olacabs", never "Coca Cola").
            if (words.any { w -> n.contains(" " + w.trim()) }) return category
        }
        return OTHER
    }

    /** Lower-case, alphanumerics and single spaces only, ≤ 60 chars: the payee key for rules. */
    fun normalize(counterparty: String): String =
        counterparty.lowercase()
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .take(60)

    /** A stored category is used only if it is one of [ALL] (sync may carry anything). */
    fun known(category: String?): String? = category?.takeIf { it in ALL }
}
