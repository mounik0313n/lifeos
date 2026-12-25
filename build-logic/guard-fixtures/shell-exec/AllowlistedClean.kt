package fixture

class AllowlistedClean(private val exePath: String, private val model: String) {
    fun command(): List<String> = listOf(exePath, "-m", model, "--host", "127.0.0.1")

    fun start(): Process = ProcessBuilder(command())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .start()
}