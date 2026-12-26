package fixture

object Bad {
    val bareClose = Regex("""\d+}""")
    val bareOpen = Regex("a{b")
    val jsonish = "\\{\"k\":\\d+}".toRegex()
    val withOptions = Regex("""x{,3}""", RegexOption.IGNORE_CASE)
    val compiled = java.util.regex.Pattern.compile("[}]")
}
