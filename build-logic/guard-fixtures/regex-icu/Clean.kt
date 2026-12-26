package fixture

object Clean {
    val quantifiers = Regex("""\d{2}:\d{2,}|x{1,3}""")
    val escaped = Regex("\\{\\d+\\}")
    val props = Regex("""\p{L}+\P{N}\x{41}""")
    val template = Regex("${prefix}\\d{4}$suffix")
    val rawDollar = """${'$'}\{x\}""".toRegex()
    val notARegex = "{ not a regex }"
    val options = Regex("""\d{3}""", setOf(RegexOption.IGNORE_CASE)).replace("a", "{b}")
    private const val prefix = "p"
    private const val suffix = "s"
}
